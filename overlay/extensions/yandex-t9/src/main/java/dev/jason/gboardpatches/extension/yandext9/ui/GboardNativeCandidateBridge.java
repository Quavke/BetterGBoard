package dev.jason.gboardpatches.extension.yandext9.ui;

import android.content.Context;
import android.content.res.Resources;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.widget.ImageView;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

import dev.jason.gboardpatches.extension.yandext9.diagnostics.YandexT9Diagnostics;
import dev.jason.gboardpatches.extension.yandext9.engine.YandexT9ProtoModels;

/**
 * Injects Yandex T9 predictions directly into Gboard's real original candidate card {@link TextView}s
 * inside {@code keyboard_header_view_holder}, eliminating any opaque overlay strip so native
 * Frosted Glass, dividers, ripples, fonts, and haptics remain 100% intact.
 *
 * <p>Also handles:
 * <ul>
 *   <li>Anti-flicker {@link ViewTreeObserver.OnPreDrawListener} re-application (attached only while
 *       Yandex candidates are active; detached immediately on clear/hide for zero idle cost).</li>
 *   <li>Capture of Gboard's original stock Delight5 center candidate text before overwriting so the
 *       controller can decide whether native Space pass-through is safe.</li>
 *   <li>Native card tap hit-testing via {@link #handleHeaderTouch} preserving ripples, haptics,
 *       swipe-dismiss, and header tool buttons ({@code [⊞]} / {@code [🎙]}).</li>
 *   <li>Transparent middle-toolbar alpha suppression for rare Setup/Neurocorrect banners.</li>
 * </ul>
 */
public final class GboardNativeCandidateBridge {
    private static final String TAG = "YandexT9NativeCards";
    static final String HEADER_HOLDER_RES_NAME = "keyboard_header_view_holder";

    private static final int NO_ID = -1;
    private static final int MAX_HEADER_WALK_DEPTH = 14;
    private static final int EDGE_ICON_THRESHOLD_DP = 60;
    private static final int MAX_EDGE_ICON_WIDTH_DP = 68;
    private static final int BOUND_TOLERANCE_DP = 4;
    private static final long EMPTY_REDISCOVERY_THROTTLE_MS = 32L;

    private static final ThreadLocal<Boolean> DISPATCHING_HEADER_CANCEL = new ThreadLocal<>();

    private static volatile int cachedHeaderHolderId = NO_ID;
    private static volatile int cachedNonHeaderHolderId = NO_ID;
    private static volatile String capturedStockCenterText;

    // UI-thread-only state for active native candidate binding.
    private static boolean active;
    private static boolean mutatingViews;
    private static List<YandexT9ProtoModels.SuggestionItem> desiredSuggestions =
            Collections.emptyList();
    private static String desiredVerbatim = "";
    private static String liveComposingVerbatim = "";
    private static boolean desiredWillAutocorrect;

    private static WeakReference<View> observedHeaderRef = new WeakReference<>(null);
    private static WeakReference<ViewTreeObserver> observedVtoRef = new WeakReference<>(null);
    private static WeakReference<View> lastHeaderHolderRef = new WeakReference<>(null);
    private static WeakReference<ViewGroup> slotsContainerRef = new WeakReference<>(null);
    private static int cachedContainerVisibleSig;
    private static String activeDiscoveryTier = "none";
    private static final List<NativeSlot> activeSlots = new ArrayList<>(4);
    private static long lastEmptyDiscoveryUptimeMs;
    private static int lastEmptyHeaderChildSig;
    private static boolean hasEmptyHeaderChildSig;
    private static WeakReference<View> pendingRediscoveryHostRef = new WeakReference<>(null);
    private static Runnable pendingRediscoveryRunnable;
    private static String lastRecordedDiagKey = "";

    private static final Map<TextView, Typeface> ORIGINAL_TYPEFACES = new WeakHashMap<>();
    private static final Set<TextView> MODIFIED_TYPEFACE_VIEWS =
            Collections.newSetFromMap(new WeakHashMap<TextView, Boolean>());

    // UI-thread-only state for native card tap tracking.
    private static int downSlotPos = -1;
    private static int downSuggestionIndex = -1;
    private static String downText;
    private static boolean downSlotEmpty;
    private static int downPointerId = -1;
    private static float downX;
    private static float downY;
    private static long downTimeMs;
    private static WeakReference<View> downCardViewRef = new WeakReference<>(null);

    // UI-thread-only state for transparent Setup/Neurocorrect middle-toolbar suppression.
    private static WeakReference<View> suppressedHeaderRef = new WeakReference<>(null);
    private static final List<SuppressedViewState> suppressedMiddleViews = new ArrayList<>();

    private static ViewTreeObserver.OnPreDrawListener preDrawListener;

    private GboardNativeCandidateBridge() {
    }

    /**
     * Callback invoked by {@link #handleHeaderTouch} when the user taps an injected native
     * candidate card or a native header tool button ({@code [⊞]} / {@code [🎙]}).
     */
    public interface CardTapCallback {
        void onCandidateClicked(int index, String text);

        void onHeaderToolButtonTapped();
    }

    /**
     * Immutable pure-Java result of mapping Yandex T9 suggestions onto {@code cardCount} native
     * Gboard candidate slots.
     */
    public static final class SlotAssignment {
        private static final SlotAssignment EMPTY =
                new SlotAssignment(new String[0], new int[0], new boolean[0], false);

        public final String[] texts;
        public final int[] suggestionIndices;
        public final boolean[] boldFlags;
        public final boolean hasContent;

        SlotAssignment(
                String[] texts,
                int[] suggestionIndices,
                boolean[] boldFlags,
                boolean hasContent) {
            this.texts = texts;
            this.suggestionIndices = suggestionIndices;
            this.boldFlags = boldFlags;
            this.hasContent = hasContent;
        }

        public int size() {
            return texts.length;
        }

        public static SlotAssignment empty() {
            return EMPTY;
        }
    }

    // -------------------------------------------------------------------------
    // Pure-Java Testable Planners & Classifiers
    // -------------------------------------------------------------------------

    /**
     * Maps Yandex T9 suggestions onto {@code cardCount} native candidate cards in Gboard's native
     * visual order (deduplicating suggestions while preserving order).
     */
    public static SlotAssignment planSlots(
            List<YandexT9ProtoModels.SuggestionItem> suggestions,
            String verbatimTyped,
            boolean willAutocorrect,
            int cardCount) {
        if (cardCount <= 0) {
            return SlotAssignment.empty();
        }
        String[] texts = new String[cardCount];
        int[] indices = new int[cardCount];
        boolean[] bolds = new boolean[cardCount];
        for (int i = 0; i < cardCount; i++) {
            texts[i] = "";
            indices[i] = -1;
            bolds[i] = false;
        }

        List<DistinctSuggestion> distinct = collectDistinctSuggestions(suggestions);
        if (distinct.isEmpty()) {
            return new SlotAssignment(texts, indices, bolds, false);
        }

        String verbatim = verbatimTyped == null ? "" : verbatimTyped;
        DistinctSuggestion top0 = distinct.get(0);
        boolean hasVerbatim = !verbatim.isEmpty();
        boolean verbatimDiffersFromTop0 = hasVerbatim && !verbatim.equals(top0.text);

        if (cardCount >= 3) {
            if (verbatimDiffersFromTop0) {
                texts[0] = verbatim;
                indices[0] = -1;
                bolds[0] = false;

                texts[1] = top0.text;
                indices[1] = top0.index;
                bolds[1] = willAutocorrect;

                DistinctSuggestion nextDistinct = findNextDistinct(distinct, verbatim, top0.text);
                if (nextDistinct != null) {
                    texts[2] = nextDistinct.text;
                    indices[2] = nextDistinct.index;
                    bolds[2] = false;
                }
            } else {
                // Either verbatim equals top0, or next-word mode (verbatim empty).
                if (distinct.size() >= 2) {
                    DistinctSuggestion top1 = distinct.get(1);
                    texts[0] = top1.text;
                    indices[0] = top1.index;
                    bolds[0] = false;
                }

                texts[1] = top0.text;
                indices[1] = top0.index;
                bolds[1] = false;

                if (distinct.size() >= 3) {
                    DistinctSuggestion top2 = distinct.get(2);
                    texts[2] = top2.text;
                    indices[2] = top2.index;
                    bolds[2] = false;
                }
            }
            // Slots 3..cardCount-1 intentionally stay "" so no stale Delight5 suggestions remain.
        } else if (cardCount == 2) {
            texts[0] = top0.text;
            indices[0] = top0.index;
            bolds[0] = willAutocorrect;

            if (willAutocorrect && verbatimDiffersFromTop0) {
                texts[1] = verbatim;
                indices[1] = -1;
                bolds[1] = false;
            } else if (distinct.size() >= 2) {
                DistinctSuggestion top1 = distinct.get(1);
                texts[1] = top1.text;
                indices[1] = top1.index;
                bolds[1] = false;
            }
        } else {
            // cardCount == 1
            texts[0] = top0.text;
            indices[0] = top0.index;
            bolds[0] = willAutocorrect;
        }

        return new SlotAssignment(texts, indices, bolds, true);
    }

    /**
     * Exact CSS-like Gboard theme selector token check (e.g. {@code ".for-candidate-key"} matches
     * {@code ".keytop.for-candidate-key.with-popup"} but NOT {@code ".keytop.for-candidate-keyboard"}).
     */
    static boolean hasSelectorToken(String tagLower, String tokenLower) {
        if (tagLower == null || tagLower.isEmpty() || tokenLower == null || tokenLower.isEmpty()) {
            return false;
        }
        int tokenLen = tokenLower.length();
        int searchFrom = 0;
        while (searchFrom <= tagLower.length() - tokenLen) {
            int idx = tagLower.indexOf(tokenLower, searchFrom);
            if (idx < 0) {
                return false;
            }
            int end = idx + tokenLen;
            boolean endOk = end == tagLower.length()
                    || tagLower.charAt(end) == '.'
                    || Character.isWhitespace(tagLower.charAt(end));
            if (endOk) {
                return true;
            }
            searchFrom = idx + 1;
        }
        return false;
    }

    static boolean isExcludedHeaderIconTag(String tagLower) {
        if (tagLower == null || tagLower.isEmpty()) {
            return false;
        }
        return hasSelectorToken(tagLower, ".icon")
                || hasSelectorToken(tagLower, ".for-access-point-icon")
                || hasSelectorToken(tagLower, ".for-mic")
                || hasSelectorToken(tagLower, ".entry")
                || hasSelectorToken(tagLower, ".access-point-menu-icon")
                || hasSelectorToken(tagLower, ".nav_back_key")
                || hasSelectorToken(tagLower, ".access-point-item-background");
    }

    static boolean isCandidatesAreaTagOrName(String tagLower, String resNameLower) {
        if (tagLower != null && hasSelectorToken(tagLower, ".candidates-area")) {
            return true;
        }
        if (resNameLower != null && !resNameLower.isEmpty()) {
            return resNameLower.contains("candidates")
                    || resNameLower.contains("suggestion_strip")
                    || resNameLower.contains("candidate_strip");
        }
        return false;
    }

    static boolean shouldCaptureStockCenterText(
            String observedText,
            String lastInjectedText,
            boolean hasInjected,
            boolean currentlyMutatingViews) {
        if (currentlyMutatingViews || observedText == null) {
            return false;
        }
        if (!hasInjected) {
            return true;
        }
        return lastInjectedText == null || !observedText.equals(lastInjectedText);
    }

    static boolean shouldCaptureStockCenterText(
            String observedText,
            String lastInjectedText,
            boolean hasInjected,
            boolean currentlyMutatingViews,
            String currentComposingVerbatim) {
        return shouldCaptureStockCenterText(
                observedText,
                lastInjectedText,
                false,
                hasInjected,
                currentlyMutatingViews,
                currentComposingVerbatim);
    }

    static boolean shouldCaptureStockCenterText(
            String observedText,
            String lastInjectedText,
            boolean textReferenceChanged,
            boolean hasInjected,
            boolean currentlyMutatingViews,
            String currentComposingVerbatim) {
        if (currentComposingVerbatim == null || currentComposingVerbatim.isEmpty()) {
            // Next-word prediction mode: stock center holds a next-word suggestion, NOT a
            // composing autocorrection; capturing it would pollute the next typed word.
            return false;
        }
        if (currentlyMutatingViews || observedText == null) {
            return false;
        }
        if (!hasInjected || textReferenceChanged) {
            return true;
        }
        return lastInjectedText == null || !observedText.equals(lastInjectedText);
    }

    static boolean shouldResetCapturedStockCenter(String previousVerbatim, String nextVerbatim) {
        String prev = previousVerbatim == null ? "" : previousVerbatim;
        String next = nextVerbatim == null ? "" : nextVerbatim;
        return next.isEmpty() || !next.equals(prev);
    }

    static boolean shouldSyncLiveComposingFromBind(String liveVerbatim, String bindVerbatim) {
        if (bindVerbatim == null || bindVerbatim.isEmpty()) {
            return false;
        }
        if (liveVerbatim == null || liveVerbatim.isEmpty()) {
            return true;
        }
        return bindVerbatim.length() > liveVerbatim.length()
                && bindVerbatim.regionMatches(
                        true,
                        bindVerbatim.length() - liveVerbatim.length(),
                        liveVerbatim,
                        0,
                        liveVerbatim.length());
    }

    /**
     * Synchronously notifies the bridge on the Main UI thread when the active composing word
     * changes (BEFORE returning {@code false} to Gboard on letter/Backspace {@code ACTION_UP}).
     * Clearing {@code capturedStockCenterText} and updating {@code liveComposingVerbatim} here
     * prevents a 120Hz VSYNC race where {@code onPreDraw} captures Gboard's fresh candidate and
     * overwrites the {@link TextView} before async {@link #bindCandidates} runs.
     */
    public static void onComposingWordUpdated(String composingWord) {
        String next = composingWord == null ? "" : composingWord;
        if (shouldResetCapturedStockCenter(liveComposingVerbatim, next)) {
            capturedStockCenterText = null;
        }
        liveComposingVerbatim = next;
    }

    static boolean isWithinTouchSlop(float dx, float dy, float touchSlopPx) {
        float slop = Math.max(1f, touchSlopPx);
        return Math.hypot(dx, dy) <= slop;
    }

    static boolean shouldThrottleEmptyRediscovery(
            long elapsedMs, boolean headerSignatureChanged, long throttleMs) {
        return !headerSignatureChanged && elapsedMs >= 0L && elapsedMs < throttleMs;
    }

    static boolean isEligibleForMiddleSuppression(
            int viewLeft,
            int viewRight,
            int minCandidateScreenX,
            int maxCandidateScreenX,
            int headerWidth) {
        if (headerWidth <= 0 || viewRight <= viewLeft) {
            return false;
        }
        int viewWidth = viewRight - viewLeft;
        // Never suppress a full-width / near-full-width view (>= 85% of headerWidth) as a single
        // node: untagged full-width leaf blur/surface/divider views stay untouched, while full-width
        // ViewGroups recurse into their middle children.
        if ((long) viewWidth * 100L >= (long) headerWidth * 85L) {
            return false;
        }
        return viewLeft >= minCandidateScreenX && viewRight <= maxCandidateScreenX;
    }

    static String formatSlotSummary(SlotAssignment assignment) {
        if (assignment == null || assignment.texts.length == 0 || !assignment.hasContent) {
            return "";
        }
        StringBuilder sb = new StringBuilder(64);
        int limit = Math.min(assignment.texts.length, 4);
        for (int i = 0; i < limit; i++) {
            if (i > 0) {
                sb.append(" | ");
            }
            String text = assignment.texts[i];
            if (text == null || text.isEmpty()) {
                sb.append("_");
            } else {
                sb.append(text);
                if (assignment.boldFlags[i]) {
                    sb.append('*');
                }
            }
        }
        return sb.toString();
    }

    // -------------------------------------------------------------------------
    // Public Runtime API (Android Main Thread, except getCapturedStockCenterText)
    // -------------------------------------------------------------------------

    /**
     * Returns Gboard's most recently observed stock (Delight5) center candidate text before Yandex
     * T9 overwrote it, or {@code null} if unknown. Lock-free and safe from any thread.
     */
    public static String getCapturedStockCenterText() {
        return capturedStockCenterText;
    }

    /**
     * Returns {@code true} iff {@code holder} is Gboard's {@code keyboard_header_view_holder}
     * (fast O(1) resource-id comparison after first resolution).
     */
    public static boolean isHeaderHolder(View holder) {
        if (holder == null) {
            return false;
        }
        int id = holder.getId();
        if (id == NO_ID) {
            return false;
        }
        int cachedId = cachedHeaderHolderId;
        if (cachedId != NO_ID) {
            return id == cachedId;
        }
        if (id == cachedNonHeaderHolderId) {
            return false;
        }
        if (HEADER_HOLDER_RES_NAME.equals(safeResourceEntryName(holder))) {
            cachedHeaderHolderId = id;
            return true;
        }
        cachedNonHeaderHolderId = id;
        return false;
    }

    /**
     * Binds Yandex T9 predictions directly into Gboard's native candidate cards inside
     * {@code keyboard_header_view_holder}. Must be called on the Main UI thread.
     */
    public static void bindCandidates(
            View inputView,
            List<YandexT9ProtoModels.SuggestionItem> suggestions,
            String verbatimTyped,
            boolean willAutocorrect) {
        bindCandidatesAndReportBound(inputView, suggestions, verbatimTyped, willAutocorrect);
    }

    /**
     * Binds Yandex T9 predictions into Gboard's native candidate cards and returns {@code true}
     * iff at least one visible native candidate slot is currently bound (as opposed to Gboard's
     * header currently showing toolbar icons with zero candidate slots).
     */
    public static boolean bindCandidatesAndReportBound(
            View inputView,
            List<YandexT9ProtoModels.SuggestionItem> suggestions,
            String verbatimTyped,
            boolean willAutocorrect) {
        try {
            List<DistinctSuggestion> checkDistinct = collectDistinctSuggestions(suggestions);
            if (checkDistinct.isEmpty()) {
                clear();
                return false;
            }

            // Ensure any previous transparent banner's alpha suppression is restored before showing
            // native Gboard candidate cards.
            restoreMiddleToolbarViews();

            String nextVerbatim = verbatimTyped == null ? "" : verbatimTyped;
            if (nextVerbatim.isEmpty()) {
                // Entering next-word bar mode: discard any prior word's stock center candidate.
                capturedStockCenterText = null;
                liveComposingVerbatim = "";
            } else if (shouldSyncLiveComposingFromBind(liveComposingVerbatim, nextVerbatim)) {
                // Sync when callers skipped synchronous UI-thread updates (e.g. swipe commit) or
                // when async prefix reconciliation expanded liveComposingVerbatim (e.g. "ление"
                // -> "посление"), without wiping freshly captured stock text from VSYNC.
                liveComposingVerbatim = nextVerbatim;
            }
            desiredSuggestions = new ArrayList<>(suggestions);
            desiredVerbatim = nextVerbatim;
            desiredWillAutocorrect = willAutocorrect;
            active = true;
            lastEmptyDiscoveryUptimeMs = 0L;
            lastEmptyHeaderChildSig = 0;
            hasEmptyHeaderChildSig = false;
            cancelPendingRediscovery();

            View headerHolder = resolveHeaderHolder(inputView);
            if (headerHolder == null) {
                activeSlots.clear();
                slotsContainerRef.clear();
                activeDiscoveryTier = "none:no-header";
                recordDiagnosticsIfChanged(0, activeDiscoveryTier, "");
                return false;
            }

            attachPreDrawListener(headerHolder);
            boolean forceRediscover = activeSlots.size() < 3 || !areCachedSlotsValid(headerHolder);
            applyToHeader(headerHolder, forceRediscover, true);
            return active && !activeSlots.isEmpty();
        } catch (Throwable t) {
            logAndRecordError("bindCandidates", t);
            return false;
        }
    }

    /**
     * Stops native candidate injection, immediately detaches the pre-draw listener (0.000ms idle
     * cost), clears captured stock center text, and restores any modified {@link Typeface}s.
     */
    public static void clear() {
        try {
            active = false;
            desiredSuggestions = Collections.emptyList();
            desiredVerbatim = "";
            liveComposingVerbatim = "";
            desiredWillAutocorrect = false;
            capturedStockCenterText = null;
            lastEmptyDiscoveryUptimeMs = 0L;
            lastEmptyHeaderChildSig = 0;
            hasEmptyHeaderChildSig = false;
            activeDiscoveryTier = "none";
            lastRecordedDiagKey = "";
            clearTapTracking();
            detachPreDrawListener();
            restoreModifiedTypefaces();
            activeSlots.clear();
            slotsContainerRef.clear();
            cachedContainerVisibleSig = 0;
        } catch (Throwable t) {
            logAndRecordError("clear", t);
        }
    }

    /**
     * Intercepts taps on Gboard's {@code keyboard_header_view_holder} to commit injected Yandex T9
     * candidates while keeping native ripples, haptics, swipe-dismiss, and {@code [⊞]}/{@code [🎙]}
     * tool buttons intact.
     *
     * @return {@code true} only when consuming {@code ACTION_UP} on an active injected card;
     *         {@code false} for all other events so Gboard handles them natively.
     */
    public static boolean handleHeaderTouch(
            View headerHolder, MotionEvent event, CardTapCallback callback) {
        if (headerHolder == null || event == null) {
            return false;
        }
        if (Boolean.TRUE.equals(DISPATCHING_HEADER_CANCEL.get())) {
            return false;
        }
        if (!isHeaderHolder(headerHolder)) {
            return false;
        }

        if (lastHeaderHolderRef.get() != headerHolder) {
            lastHeaderHolderRef = new WeakReference<>(headerHolder);
        }

        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_CANCEL) {
            clearTapTracking();
            return false;
        }
        if (action == MotionEvent.ACTION_POINTER_DOWN) {
            clearTapTracking();
            return false;
        }

        if (action == MotionEvent.ACTION_DOWN) {
            clearTapTracking();
            int[] headerLoc = new int[2];
            headerHolder.getLocationOnScreen(headerLoc);
            float screenX = headerLoc[0] + event.getX();
            float screenY = headerLoc[1] + event.getY();

            if (active && !activeSlots.isEmpty()) {
                int hitIndex = findHitSlotIndex(screenX, screenY);
                if (hitIndex >= 0) {
                    NativeSlot slot = activeSlots.get(hitIndex);
                    View cardView = slot.cardViewRef.get();
                    if (cardView != null) {
                        downSlotPos = hitIndex;
                        downSuggestionIndex = slot.suggestionIndex;
                        downText = slot.lastInjectedText;
                        downSlotEmpty = (downText == null || downText.isEmpty());
                        downPointerId = event.getPointerId(0);
                        downX = event.getX();
                        downY = event.getY();
                        downTimeMs = event.getDownTime();
                        downCardViewRef = new WeakReference<>(cardView);
                        // Return false so Gboard plays native pressed ripple & haptics.
                        return false;
                    }
                }
            }

            if (callback != null && isHeaderToolButtonHit(headerHolder, headerLoc[0], screenX, screenY)) {
                callback.onHeaderToolButtonTapped();
            }
            return false;
        }

        if (action == MotionEvent.ACTION_MOVE) {
            if (downSlotPos >= 0) {
                int pIdx = event.findPointerIndex(downPointerId);
                if (event.getPointerCount() != 1 || pIdx < 0) {
                    clearTapTracking();
                    return false;
                }
                float dx = event.getX(pIdx) - downX;
                float dy = event.getY(pIdx) - downY;
                float touchSlop = resolveTouchSlopPx(headerHolder.getContext());
                if (!isWithinTouchSlop(dx, dy, touchSlop)) {
                    // User is dragging (e.g. swipe-down dismiss or horizontal scroll).
                    clearTapTracking();
                }
            }
            return false;
        }

        if (action == MotionEvent.ACTION_UP) {
            if (downSlotPos < 0) {
                return false;
            }
            int capturedSlotPos = downSlotPos;
            int capturedSuggestionIdx = downSuggestionIndex;
            String capturedText = downText;
            boolean capturedEmpty = downSlotEmpty;
            View capturedCardView = downCardViewRef.get();
            long capturedDownTime = downTimeMs;
            clearTapTracking();

            int[] headerLoc = new int[2];
            headerHolder.getLocationOnScreen(headerLoc);
            float screenX = headerLoc[0] + event.getX();
            float screenY = headerLoc[1] + event.getY();

            boolean stillHitsCard = false;
            if (capturedCardView != null && capturedCardView.isAttachedToWindow()
                    && capturedCardView.getVisibility() == View.VISIBLE) {
                stillHitsCard = isPointInsideView(capturedCardView, screenX, screenY);
            } else if (capturedSlotPos >= 0 && capturedSlotPos < activeSlots.size()) {
                View fallbackCard = activeSlots.get(capturedSlotPos).cardViewRef.get();
                if (fallbackCard != null && fallbackCard.isAttachedToWindow()
                        && fallbackCard.getVisibility() == View.VISIBLE) {
                    stillHitsCard = isPointInsideView(fallbackCard, screenX, screenY);
                }
            }

            if (!stillHitsCard) {
                return false;
            }

            dispatchSyntheticHeaderCancel(headerHolder, event, capturedDownTime);
            if (!capturedEmpty && capturedText != null && !capturedText.isEmpty() && callback != null) {
                callback.onCandidateClicked(capturedSuggestionIdx, capturedText);
            }
            return true;
        }

        return false;
    }

    /**
     * Temporarily suppresses ({@code alpha = 0f}) ONLY middle children inside {@code headerHolder}
     * strictly between {@code [⊞]} and {@code [🎙]} so transparent Setup and Neurocorrect banners
     * float cleanly over Frosted Glass with zero underlying icon bleed-through.
     *
     * <p>Never hides {@code [⊞]}, {@code [🎙]}, any ancestor of {@code [⊞]}/{@code [🎙]}, or any
     * {@code .keyboard-header-area} background carrier.
     */
    public static void suppressMiddleToolbarViews(View headerHolder) {
        try {
            if (headerHolder == null || !headerHolder.isAttachedToWindow()
                    || headerHolder.getWidth() <= 0 || headerHolder.getHeight() <= 0) {
                return;
            }
            View prevHeader = suppressedHeaderRef.get();
            if (prevHeader != null && prevHeader != headerHolder) {
                restoreMiddleToolbarViews();
            }
            suppressedHeaderRef = new WeakReference<>(headerHolder);

            Context context = headerHolder.getContext();
            int[] headerLoc = new int[2];
            headerHolder.getLocationOnScreen(headerLoc);
            int headerLeft = headerLoc[0];
            int headerWidth = headerHolder.getWidth();

            EdgeBounds bounds = measureProtectedEdgeViews(
                    context, headerHolder, headerLeft, headerWidth);

            Map<View, Boolean> protectedAncestors = new IdentityHashMap<>();
            protectedAncestors.put(headerHolder, Boolean.TRUE);
            for (View edgeView : bounds.protectedEdgeViews.keySet()) {
                markAncestorsUpTo(edgeView, headerHolder, protectedAncestors);
            }

            Map<View, Boolean> alreadySuppressed = new IdentityHashMap<>();
            for (int i = 0; i < suppressedMiddleViews.size(); i++) {
                View v = suppressedMiddleViews.get(i).viewRef.get();
                if (v != null) {
                    alreadySuppressed.put(v, Boolean.TRUE);
                }
            }

            int[] locScratch = new int[2];
            suppressMiddleRecursive(
                    headerHolder,
                    headerHolder,
                    bounds,
                    protectedAncestors,
                    alreadySuppressed,
                    locScratch,
                    0);
        } catch (Throwable t) {
            logAndRecordError("suppressMiddleToolbarViews", t);
        }
    }

    /**
     * Immediately restores the original alpha of every middle header view hidden by
     * {@link #suppressMiddleToolbarViews(View)}.
     */
    public static void restoreMiddleToolbarViews() {
        try {
            if (suppressedMiddleViews.isEmpty()) {
                suppressedHeaderRef.clear();
                return;
            }
            for (int i = 0; i < suppressedMiddleViews.size(); i++) {
                SuppressedViewState state = suppressedMiddleViews.get(i);
                View v = state.viewRef.get();
                if (v != null) {
                    v.setAlpha(state.originalAlpha);
                }
            }
            suppressedMiddleViews.clear();
            suppressedHeaderRef.clear();
        } catch (Throwable t) {
            logAndRecordError("restoreMiddleToolbarViews", t);
        }
    }

    /**
     * Locates Gboard's {@code keyboard_header_view_holder} from {@code inputView} (or falls back to
     * the most recently touched header holder if still attached and visible).
     */
    static View resolveHeaderHolder(View inputView) {
        if (inputView != null) {
            int cachedId = cachedHeaderHolderId;
            if (cachedId != NO_ID) {
                View fast = inputView.findViewById(cachedId);
                if (isVisibleAttachedHeaderHolder(fast)) {
                    lastHeaderHolderRef = new WeakReference<>(fast);
                    return fast;
                }
            }
            View found = findHeaderHolderRecursive(inputView, 0);
            if (found != null) {
                lastHeaderHolderRef = new WeakReference<>(found);
                return found;
            }
            View rootView = inputView.getRootView();
            if (rootView != null && rootView != inputView) {
                View inputArea = rootView.findViewById(android.R.id.inputArea);
                if (inputArea != null && inputArea != inputView) {
                    if (cachedId != NO_ID) {
                        View fastArea = inputArea.findViewById(cachedId);
                        if (isVisibleAttachedHeaderHolder(fastArea)) {
                            lastHeaderHolderRef = new WeakReference<>(fastArea);
                            return fastArea;
                        }
                    }
                    View areaFound = findHeaderHolderRecursive(inputArea, 0);
                    if (areaFound != null) {
                        lastHeaderHolderRef = new WeakReference<>(areaFound);
                        return areaFound;
                    }
                }
            }
        }
        View last = lastHeaderHolderRef.get();
        if (isVisibleAttachedHeaderHolder(last)) {
            return last;
        }
        return null;
    }

    // -------------------------------------------------------------------------
    // Pre-Draw Anti-Flicker Loop & Slot Application
    // -------------------------------------------------------------------------

    private static void handlePreDraw() {
        if (!active) {
            detachPreDrawListener();
            return;
        }
        View headerHolder = observedHeaderRef.get();
        if (headerHolder == null || !headerHolder.isAttachedToWindow()) {
            detachPreDrawListener();
            activeSlots.clear();
            slotsContainerRef.clear();
            return;
        }
        if (headerHolder.getVisibility() != View.VISIBLE
                || headerHolder.getWidth() <= 0 || headerHolder.getHeight() <= 0) {
            return;
        }

        if (areCachedSlotsValid(headerHolder)) {
            // Ultra-fast O(1..3) path (~0.003ms): capture fresh Delight5 text & re-enforce Yandex.
            enforceInjectedSlots(false);
            return;
        }

        long now = SystemClock.uptimeMillis();
        if (activeSlots.isEmpty() && lastEmptyDiscoveryUptimeMs > 0L) {
            int currentHeaderSig = computeHeaderSubtreeShallowSig(headerHolder);
            boolean headerChanged = !hasEmptyHeaderChildSig
                    || currentHeaderSig != lastEmptyHeaderChildSig;
            long elapsed = now - lastEmptyDiscoveryUptimeMs;
            if (shouldThrottleEmptyRediscovery(
                    elapsed, headerChanged, EMPTY_REDISCOVERY_THROTTLE_MS)) {
                schedulePendingRediscovery(
                        headerHolder, Math.max(1L, EMPTY_REDISCOVERY_THROTTLE_MS - elapsed));
                return;
            }
        }
        cancelPendingRediscovery();
        applyToHeader(headerHolder, true, false);
    }

    private static void applyToHeader(
            View headerHolder, boolean rediscover, boolean fromBindCall) {
        if (rediscover || activeSlots.isEmpty()) {
            DiscoveryResult discovered = discoverCandidateSlots(headerHolder);
            updateActiveSlotsPreservingInjectionState(discovered);
            if (activeSlots.isEmpty()) {
                lastEmptyDiscoveryUptimeMs = SystemClock.uptimeMillis();
                lastEmptyHeaderChildSig = computeHeaderSubtreeShallowSig(headerHolder);
                hasEmptyHeaderChildSig = true;
                if (fromBindCall) {
                    recordDiagnosticsIfChanged(0, activeDiscoveryTier, "");
                }
                return;
            }
            lastEmptyDiscoveryUptimeMs = 0L;
            lastEmptyHeaderChildSig = 0;
            hasEmptyHeaderChildSig = false;
            cancelPendingRediscovery();
        }

        SlotAssignment assignment = planSlots(
                desiredSuggestions, desiredVerbatim, desiredWillAutocorrect, activeSlots.size());
        if (!assignment.hasContent) {
            return;
        }

        int centerSlotIdx = activeSlots.size() >= 3 ? 1 : 0;
        for (int i = 0; i < activeSlots.size(); i++) {
            NativeSlot slot = activeSlots.get(i);
            slot.desiredText = assignment.texts[i];
            slot.suggestionIndex = assignment.suggestionIndices[i];
            slot.wantBold = assignment.boldFlags[i];
            slot.isCenterSlot = (i == centerSlotIdx);
        }

        enforceInjectedSlots(true);
        recordDiagnosticsIfChanged(
                activeSlots.size(), activeDiscoveryTier, formatSlotSummary(assignment));
    }

    private static void enforceInjectedSlots(boolean allowEmptyUpdate) {
        if (activeSlots.isEmpty() || mutatingViews) {
            return;
        }
        // Step 1: Observe stock Delight5 center candidate text BEFORE any mutation.
        String effectiveComposingVerbatim = !liveComposingVerbatim.isEmpty()
                ? liveComposingVerbatim
                : desiredVerbatim;
        for (int i = 0; i < activeSlots.size(); i++) {
            NativeSlot slot = activeSlots.get(i);
            if (!slot.isCenterSlot) {
                continue;
            }
            TextView tv = slot.textViewRef.get();
            if (tv == null) {
                continue;
            }
            CharSequence rawCs = tv.getText();
            String currentText = rawCs == null ? "" : rawCs.toString();
            CharSequence lastInjectedRef = slot.lastInjectedCharSeqRef.get();
            boolean refChanged = slot.hasInjected && rawCs != null && lastInjectedRef != null
                    && rawCs != lastInjectedRef;
            if (shouldCaptureStockCenterText(
                    currentText,
                    slot.lastInjectedText,
                    refChanged,
                    slot.hasInjected,
                    mutatingViews,
                    effectiveComposingVerbatim)) {
                capturedStockCenterText = currentText;
            }
        }

        // Step 2: Mutate only changed texts / typefaces under the re-entrancy guard.
        mutatingViews = true;
        try {
            for (int i = 0; i < activeSlots.size(); i++) {
                NativeSlot slot = activeSlots.get(i);
                TextView tv = slot.textViewRef.get();
                if (tv == null) {
                    continue;
                }
                String currentText = safeReadText(tv);
                String desired = slot.desiredText != null ? slot.desiredText : "";
                if ((allowEmptyUpdate || slot.hasInjected) && !desired.equals(currentText)) {
                    // Use a distinct String instance so Gboard's later setText(sameChars) creates
                    // a distinguishable CharSequence reference on TextView.getText().
                    tv.setText(new String(desired));
                }
                applySlotTypeface(tv, slot.wantBold);
                slot.lastInjectedText = desired;
                slot.lastInjectedCharSeqRef = new WeakReference<>(tv.getText());
                slot.hasInjected = true;
            }
        } finally {
            mutatingViews = false;
        }
    }

    private static void applySlotTypeface(TextView tv, boolean wantBold) {
        if (!ORIGINAL_TYPEFACES.containsKey(tv)) {
            ORIGINAL_TYPEFACES.put(tv, tv.getTypeface());
        }
        Typeface current = tv.getTypeface();
        boolean isBoldNow = current != null && current.isBold();
        if (wantBold) {
            if (!isBoldNow) {
                Typeface orig = ORIGINAL_TYPEFACES.get(tv);
                tv.setTypeface(Typeface.create(orig, Typeface.BOLD));
                MODIFIED_TYPEFACE_VIEWS.add(tv);
            }
        } else {
            if (isBoldNow) {
                Typeface orig = ORIGINAL_TYPEFACES.get(tv);
                Typeface nonBold = (orig != null && !orig.isBold())
                        ? orig
                        : Typeface.create(orig, Typeface.NORMAL);
                tv.setTypeface(nonBold);
                MODIFIED_TYPEFACE_VIEWS.add(tv);
            }
        }
    }

    private static void restoreModifiedTypefaces() {
        if (MODIFIED_TYPEFACE_VIEWS.isEmpty()) {
            return;
        }
        mutatingViews = true;
        try {
            for (TextView tv : MODIFIED_TYPEFACE_VIEWS) {
                if (tv == null) {
                    continue;
                }
                if (ORIGINAL_TYPEFACES.containsKey(tv)) {
                    Typeface orig = ORIGINAL_TYPEFACES.get(tv);
                    if (tv.getTypeface() != orig) {
                        tv.setTypeface(orig);
                    }
                }
            }
            MODIFIED_TYPEFACE_VIEWS.clear();
        } finally {
            mutatingViews = false;
        }
    }

    private static ViewTreeObserver.OnPreDrawListener getOrCreatePreDrawListener() {
        if (preDrawListener == null) {
            preDrawListener = new ViewTreeObserver.OnPreDrawListener() {
                @Override
                public boolean onPreDraw() {
                    try {
                        handlePreDraw();
                    } catch (Throwable t) {
                        logAndRecordError("nativeCards.preDraw", t);
                    }
                    return true;
                }
            };
        }
        return preDrawListener;
    }

    private static void schedulePendingRediscovery(final View headerHolder, long delayMs) {
        if (headerHolder == null) {
            return;
        }
        if (pendingRediscoveryRunnable != null && pendingRediscoveryHostRef.get() == headerHolder) {
            return;
        }
        cancelPendingRediscovery();
        Runnable task = new Runnable() {
            @Override
            public void run() {
                try {
                    pendingRediscoveryHostRef.clear();
                    pendingRediscoveryRunnable = null;
                    if (!active || !activeSlots.isEmpty()) {
                        return;
                    }
                    if (observedHeaderRef.get() != headerHolder
                            || !headerHolder.isAttachedToWindow()
                            || headerHolder.getVisibility() != View.VISIBLE) {
                        return;
                    }
                    lastEmptyDiscoveryUptimeMs = 0L;
                    applyToHeader(headerHolder, true, false);
                } catch (Throwable t) {
                    logAndRecordError("nativeCards.delayedRediscovery", t);
                }
            }
        };
        pendingRediscoveryHostRef = new WeakReference<>(headerHolder);
        pendingRediscoveryRunnable = task;
        headerHolder.postDelayed(task, delayMs);
    }

    private static void cancelPendingRediscovery() {
        View host = pendingRediscoveryHostRef.get();
        Runnable task = pendingRediscoveryRunnable;
        if (host != null && task != null) {
            host.removeCallbacks(task);
        }
        pendingRediscoveryHostRef.clear();
        pendingRediscoveryRunnable = null;
    }

    private static int computeHeaderSubtreeShallowSig(View headerHolder) {
        if (!(headerHolder instanceof ViewGroup)) {
            return 0;
        }
        ViewGroup root = (ViewGroup) headerHolder;
        int count = root.getChildCount();
        int hash = count;
        for (int i = 0; i < count; i++) {
            View child = root.getChildAt(i);
            int vis = child != null && child.getVisibility() == View.VISIBLE ? 1 : 0;
            hash = 31 * hash + (System.identityHashCode(child) ^ vis);
            if (child instanceof ViewGroup && vis == 1) {
                ViewGroup sub = (ViewGroup) child;
                int subCount = sub.getChildCount();
                hash = 31 * hash + subCount;
                for (int j = 0; j < subCount; j++) {
                    View grand = sub.getChildAt(j);
                    int gVis = grand != null && grand.getVisibility() == View.VISIBLE ? 1 : 0;
                    hash = 31 * hash + (System.identityHashCode(grand) ^ gVis);
                }
            }
        }
        return hash;
    }

    private static void attachPreDrawListener(View headerHolder) {
        View current = observedHeaderRef.get();
        ViewTreeObserver currentVto = observedVtoRef.get();
        ViewTreeObserver liveVto = headerHolder.getViewTreeObserver();
        if (current == headerHolder
                && currentVto != null
                && currentVto == liveVto
                && currentVto.isAlive()) {
            return;
        }
        detachPreDrawListener();
        if (liveVto != null && liveVto.isAlive()) {
            liveVto.addOnPreDrawListener(getOrCreatePreDrawListener());
            observedHeaderRef = new WeakReference<>(headerHolder);
            observedVtoRef = new WeakReference<>(liveVto);
        }
    }

    private static void detachPreDrawListener() {
        cancelPendingRediscovery();
        ViewTreeObserver.OnPreDrawListener listener = preDrawListener;
        if (listener != null) {
            ViewTreeObserver savedVto = observedVtoRef.get();
            if (savedVto != null && savedVto.isAlive()) {
                savedVto.removeOnPreDrawListener(listener);
            } else {
                View current = observedHeaderRef.get();
                if (current != null) {
                    ViewTreeObserver currentVto = current.getViewTreeObserver();
                    if (currentVto != null && currentVto.isAlive()) {
                        currentVto.removeOnPreDrawListener(listener);
                    }
                }
            }
        }
        observedHeaderRef.clear();
        observedVtoRef.clear();
    }

    private static boolean areCachedSlotsValid(View headerHolder) {
        if (activeSlots.isEmpty()) {
            return false;
        }
        ViewGroup container = slotsContainerRef.get();
        if (container != null) {
            if (!container.isAttachedToWindow() || container.getVisibility() != View.VISIBLE) {
                return false;
            }
            if (computeVisibleChildSignature(container) != cachedContainerVisibleSig) {
                return false;
            }
        }
        for (int i = 0; i < activeSlots.size(); i++) {
            NativeSlot slot = activeSlots.get(i);
            View cardView = slot.cardViewRef.get();
            TextView textView = slot.textViewRef.get();
            if (cardView == null || textView == null
                    || !cardView.isAttachedToWindow() || !textView.isAttachedToWindow()
                    || cardView.getWidth() <= 0 || cardView.getHeight() <= 0
                    || textView.getVisibility() != View.VISIBLE
                    || !isEffectivelyVisibleUpTo(cardView, headerHolder)) {
                return false;
            }
        }
        return true;
    }

    private static void updateActiveSlotsPreservingInjectionState(DiscoveryResult discovered) {
        Map<TextView, NativeSlot> prevByTextView = new IdentityHashMap<>();
        for (int i = 0; i < activeSlots.size(); i++) {
            NativeSlot old = activeSlots.get(i);
            TextView tv = old.textViewRef.get();
            if (tv != null) {
                prevByTextView.put(tv, old);
            }
        }

        activeSlots.clear();
        activeDiscoveryTier = discovered.tier;
        if (discovered.slots.isEmpty()) {
            slotsContainerRef.clear();
            cachedContainerVisibleSig = 0;
            return;
        }

        for (int i = 0; i < discovered.slots.size(); i++) {
            NativeSlot fresh = discovered.slots.get(i);
            TextView tv = fresh.textViewRef.get();
            NativeSlot prev = tv != null ? prevByTextView.get(tv) : null;
            if (prev != null) {
                fresh.hasInjected = prev.hasInjected;
                fresh.lastInjectedText = prev.lastInjectedText;
                fresh.lastInjectedCharSeqRef = prev.lastInjectedCharSeqRef;
            }
            activeSlots.add(fresh);
        }

        View firstCard = activeSlots.get(0).cardViewRef.get();
        ViewParent parent = firstCard != null ? firstCard.getParent() : null;
        if (parent instanceof ViewGroup) {
            ViewGroup container = (ViewGroup) parent;
            slotsContainerRef = new WeakReference<>(container);
            cachedContainerVisibleSig = computeVisibleChildSignature(container);
        } else {
            slotsContainerRef.clear();
            cachedContainerVisibleSig = 0;
        }
    }

    // -------------------------------------------------------------------------
    // 3-Tier Native Candidate Card Discovery inside keyboard_header_view_holder
    // -------------------------------------------------------------------------

    private static DiscoveryResult discoverCandidateSlots(View headerHolder) {
        if (headerHolder == null || !headerHolder.isAttachedToWindow()
                || headerHolder.getVisibility() != View.VISIBLE
                || headerHolder.getWidth() <= 0 || headerHolder.getHeight() <= 0) {
            return new DiscoveryResult("none:hidden", Collections.<NativeSlot>emptyList());
        }

        Context context = headerHolder.getContext();
        int[] headerLoc = new int[2];
        headerHolder.getLocationOnScreen(headerLoc);
        int headerLeft = headerLoc[0];
        int headerWidth = headerHolder.getWidth();
        EdgeBounds bounds = measureProtectedEdgeViews(context, headerHolder, headerLeft, headerWidth);
        int[] locScratch = new int[2];

        // Tier 1: visible views whose tag (or child tag) contains .for-candidate-key + visible TextView.
        List<NativeSlot> tier1 = new ArrayList<>(4);
        collectTier1Slots(
                headerHolder, headerHolder, bounds, false, locScratch, tier1, 0);
        List<NativeSlot> deduped = deduplicateAndSortSlots(tier1);
        if (!deduped.isEmpty()) {
            return new DiscoveryResult("tier1:for-candidate-key", deduped);
        }

        // Tier 2: visible direct SoftKeyView / clickable slots inside .candidates-area or
        // resource name containing candidates / suggestion_strip.
        List<NativeSlot> tier2 = new ArrayList<>(4);
        collectTier2Slots(
                headerHolder, headerHolder, bounds, false, locScratch, tier2, 0);
        deduped = deduplicateAndSortSlots(tier2);
        if (!deduped.isEmpty()) {
            return new DiscoveryResult("tier2:candidates-area", deduped);
        }

        // Tier 3: visible SoftKeyViews strictly between [⊞] and [🎙] without excluded icon/mic/entry
        // tags that contain a visible single-line TextView.
        List<NativeSlot> tier3 = new ArrayList<>(4);
        collectTier3Slots(headerHolder, headerHolder, bounds, locScratch, tier3, 0);
        deduped = deduplicateAndSortSlots(tier3);
        if (!deduped.isEmpty()) {
            return new DiscoveryResult("tier3:header-softkeys", deduped);
        }

        return new DiscoveryResult("none:toolbar-or-empty", Collections.<NativeSlot>emptyList());
    }

    private static void collectTier1Slots(
            View current,
            View headerHolder,
            EdgeBounds bounds,
            boolean ancestorHasCandidateTag,
            int[] locScratch,
            List<NativeSlot> out,
            int depth) {
        if (!isTraversableVisible(current, depth)) {
            return;
        }
        String tag = viewTagLower(current);
        boolean hasCandidateTag = ancestorHasCandidateTag
                || hasSelectorToken(tag, ".for-candidate-key");

        if (isSoftKeyView(current)) {
            if (hasCandidateTag || subtreeHasCandidateKeyTag(current, 0)) {
                TextView primaryTv = findPrimaryCandidateTextView(current, false);
                if (primaryTv != null) {
                    maybeAddSlot(current, primaryTv, bounds, locScratch, out);
                    return;
                }
            }
        }

        if (current instanceof TextView && hasCandidateTag) {
            View cardView = resolveCardContainer((TextView) current, headerHolder);
            if (cardView != null) {
                maybeAddSlot(cardView, (TextView) current, bounds, locScratch, out);
                return;
            }
        }

        if (current instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) current;
            for (int i = 0; i < group.getChildCount(); i++) {
                collectTier1Slots(
                        group.getChildAt(i),
                        headerHolder,
                        bounds,
                        hasCandidateTag,
                        locScratch,
                        out,
                        depth + 1);
            }
        }
    }

    private static void collectTier2Slots(
            View current,
            View headerHolder,
            EdgeBounds bounds,
            boolean insideCandidatesArea,
            int[] locScratch,
            List<NativeSlot> out,
            int depth) {
        if (!isTraversableVisible(current, depth)) {
            return;
        }
        String tag = viewTagLower(current);
        String resName = safeResourceEntryName(current);
        boolean inArea = insideCandidatesArea || isCandidatesAreaTagOrName(tag, resName);

        if (inArea && current != headerHolder) {
            boolean isSlotCandidate = isSoftKeyView(current)
                    || (current.isClickable() && !(current instanceof TextView)
                            && countVisibleTextViews(current, 0) == 1)
                    || (current instanceof TextView && current.isClickable());
            if (isSlotCandidate && !subtreeHasExcludedIconTag(current, 0)) {
                TextView primaryTv = current instanceof TextView
                        ? (TextView) current
                        : findPrimaryCandidateTextView(current, false);
                if (primaryTv != null) {
                    maybeAddSlot(current, primaryTv, bounds, locScratch, out);
                    return;
                }
            }
        }

        if (current instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) current;
            for (int i = 0; i < group.getChildCount(); i++) {
                collectTier2Slots(
                        group.getChildAt(i),
                        headerHolder,
                        bounds,
                        inArea,
                        locScratch,
                        out,
                        depth + 1);
            }
        }
    }

    private static void collectTier3Slots(
            View current,
            View headerHolder,
            EdgeBounds bounds,
            int[] locScratch,
            List<NativeSlot> out,
            int depth) {
        if (!isTraversableVisible(current, depth)) {
            return;
        }
        if (current != headerHolder && isSoftKeyView(current)) {
            if (!subtreeHasExcludedIconTag(current, 0)) {
                TextView primaryTv = findPrimaryCandidateTextView(current, true);
                if (primaryTv != null) {
                    maybeAddSlot(current, primaryTv, bounds, locScratch, out);
                    return;
                }
            }
            return;
        }

        if (current instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) current;
            for (int i = 0; i < group.getChildCount(); i++) {
                collectTier3Slots(
                        group.getChildAt(i), headerHolder, bounds, locScratch, out, depth + 1);
            }
        }
    }

    private static void maybeAddSlot(
            View cardView,
            TextView textView,
            EdgeBounds bounds,
            int[] locScratch,
            List<NativeSlot> out) {
        if (cardView == null || textView == null) {
            return;
        }
        if (cardView.getVisibility() != View.VISIBLE
                || cardView.getWidth() <= 0 || cardView.getHeight() <= 0) {
            return;
        }
        if (textView.getVisibility() != View.VISIBLE) {
            return;
        }
        if (bounds.protectedEdgeViews.containsKey(cardView)
                || bounds.protectedEdgeViews.containsKey(textView)) {
            return;
        }
        cardView.getLocationOnScreen(locScratch);
        int screenLeft = locScratch[0];
        int screenCenter = screenLeft + (cardView.getWidth() / 2);
        if (screenCenter < bounds.minCandidateScreenX || screenCenter > bounds.maxCandidateScreenX) {
            return;
        }
        out.add(new NativeSlot(cardView, textView, screenLeft, screenCenter));
    }

    private static List<NativeSlot> deduplicateAndSortSlots(List<NativeSlot> raw) {
        if (raw.isEmpty()) {
            return Collections.emptyList();
        }
        Map<View, Boolean> seenCards = new IdentityHashMap<>();
        Map<TextView, Boolean> seenTextViews = new IdentityHashMap<>();
        List<NativeSlot> unique = new ArrayList<>(raw.size());
        for (int i = 0; i < raw.size(); i++) {
            NativeSlot slot = raw.get(i);
            View card = slot.cardViewRef.get();
            TextView tv = slot.textViewRef.get();
            if (card == null || tv == null) {
                continue;
            }
            if (seenCards.containsKey(card) || seenTextViews.containsKey(tv)) {
                continue;
            }
            seenCards.put(card, Boolean.TRUE);
            seenTextViews.put(tv, Boolean.TRUE);
            unique.add(slot);
        }
        Collections.sort(unique, new Comparator<NativeSlot>() {
            @Override
            public int compare(NativeSlot a, NativeSlot b) {
                int cmp = Integer.compare(a.screenLeft, b.screenLeft);
                if (cmp != 0) {
                    return cmp;
                }
                return Integer.compare(a.screenCenter, b.screenCenter);
            }
        });
        return unique;
    }

    private static View resolveCardContainer(TextView textView, View headerHolder) {
        View candidate = textView;
        View current = textView;
        int hops = 0;
        while (current != null && current != headerHolder && hops < 6) {
            if (isSoftKeyView(current)) {
                return current;
            }
            if (current != textView) {
                String tag = viewTagLower(current);
                if ((hasSelectorToken(tag, ".for-candidate-key") || current.isClickable())
                        && countVisibleTextViews(current, 0) == 1) {
                    candidate = current;
                }
            }
            ViewParent parent = current.getParent();
            current = parent instanceof View ? (View) parent : null;
            hops++;
        }
        return candidate;
    }

    private static TextView findPrimaryCandidateTextView(View root, boolean requireSingleLine) {
        List<TextView> found = new ArrayList<>(2);
        collectVisibleTextViews(root, found, 0);
        if (found.isEmpty()) {
            return null;
        }
        TextView best = null;
        int bestScore = Integer.MIN_VALUE;
        for (int i = 0; i < found.size(); i++) {
            TextView tv = found.get(i);
            if (requireSingleLine && !isSingleLineCandidateTextView(tv)) {
                continue;
            }
            String tag = viewTagLower(tv);
            if (tag.contains(".label-sub") || tag.contains(".label-sup")
                    || tag.contains(".label-secondary")) {
                continue;
            }
            int score = 0;
            if (hasSelectorToken(tag, ".for-candidate-key")) {
                score += 40;
            }
            if (tag.contains(".label")) {
                score += 20;
            }
            CharSequence cs = tv.getText();
            if (cs != null && cs.length() > 0) {
                score += 10;
            }
            score += Math.round(tv.getTextSize());
            if (score > bestScore) {
                bestScore = score;
                best = tv;
            }
        }
        return best;
    }

    private static void collectVisibleTextViews(View current, List<TextView> out, int depth) {
        if (current == null || depth > 6 || current.getVisibility() != View.VISIBLE) {
            return;
        }
        if (current instanceof TextView) {
            out.add((TextView) current);
            return;
        }
        if (current instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) current;
            for (int i = 0; i < group.getChildCount(); i++) {
                collectVisibleTextViews(group.getChildAt(i), out, depth + 1);
            }
        }
    }

    private static int countVisibleTextViews(View current, int depth) {
        if (current == null || depth > 6 || current.getVisibility() != View.VISIBLE) {
            return 0;
        }
        if (current instanceof TextView) {
            return 1;
        }
        if (current instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) current;
            int count = 0;
            for (int i = 0; i < group.getChildCount(); i++) {
                count += countVisibleTextViews(group.getChildAt(i), depth + 1);
                if (count > 2) {
                    return count;
                }
            }
            return count;
        }
        return 0;
    }

    private static boolean isSingleLineCandidateTextView(TextView tv) {
        if (tv == null) {
            return false;
        }
        int maxLines = tv.getMaxLines();
        if (maxLines == 1) {
            return true;
        }
        int lineCount = tv.getLineCount();
        return lineCount <= 1;
    }

    private static boolean subtreeHasCandidateKeyTag(View current, int depth) {
        if (current == null || depth > 5 || current.getVisibility() != View.VISIBLE) {
            return false;
        }
        if (hasSelectorToken(viewTagLower(current), ".for-candidate-key")) {
            return true;
        }
        if (current instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) current;
            for (int i = 0; i < group.getChildCount(); i++) {
                if (subtreeHasCandidateKeyTag(group.getChildAt(i), depth + 1)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean subtreeHasExcludedIconTag(View current, int depth) {
        if (current == null || depth > 5 || current.getVisibility() != View.VISIBLE) {
            return false;
        }
        if (isExcludedHeaderIconTag(viewTagLower(current))) {
            return true;
        }
        if (current instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) current;
            for (int i = 0; i < group.getChildCount(); i++) {
                if (subtreeHasExcludedIconTag(group.getChildAt(i), depth + 1)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isSoftKeyView(View view) {
        if (view == null) {
            return false;
        }
        String simple = view.getClass().getSimpleName();
        return "SoftKeyView".equals(simple) || simple.endsWith("SoftKeyView");
    }

    private static boolean isTraversableVisible(View view, int depth) {
        if (view == null || depth > MAX_HEADER_WALK_DEPTH) {
            return false;
        }
        Object rawTag = view.getTag();
        if (YandexT9CandidateBarView.BAR_TAG.equals(rawTag)
                || YandexT9CandidateBarView.SWIPE_TRAIL_TAG.equals(rawTag)) {
            return false;
        }
        return view.getVisibility() == View.VISIBLE && view.getAlpha() > 0.05f;
    }

    // -------------------------------------------------------------------------
    // Protected Header Edge Buttons ([⊞] / [🎙]) & Middle Suppression Helpers
    // -------------------------------------------------------------------------

    private static EdgeBounds measureProtectedEdgeViews(
            Context context, View headerHolder, int headerScreenLeft, int headerWidth) {
        int edgeThreshold = dp(context, EDGE_ICON_THRESHOLD_DP);
        int maxIconWidth = dp(context, MAX_EDGE_ICON_WIDTH_DP);
        int tolerance = dp(context, BOUND_TOLERANCE_DP);
        int[] locScratch = new int[2];

        Map<View, Boolean> protectedEdgeViews = new IdentityHashMap<>();
        int[] edgeLimits = new int[] { headerScreenLeft, headerScreenLeft + headerWidth };

        collectProtectedEdgeViewsRecursive(
                headerHolder,
                headerHolder,
                headerScreenLeft,
                headerWidth,
                edgeThreshold,
                maxIconWidth,
                locScratch,
                protectedEdgeViews,
                edgeLimits,
                0);

        int minCandidateX = Math.max(headerScreenLeft, edgeLimits[0] - tolerance);
        int maxCandidateX = Math.min(headerScreenLeft + headerWidth, edgeLimits[1] + tolerance);
        if (minCandidateX >= maxCandidateX) {
            minCandidateX = headerScreenLeft;
            maxCandidateX = headerScreenLeft + headerWidth;
        }
        return new EdgeBounds(
                headerScreenLeft,
                headerScreenLeft + headerWidth,
                minCandidateX,
                maxCandidateX,
                protectedEdgeViews);
    }

    private static void collectProtectedEdgeViewsRecursive(
            View current,
            View headerHolder,
            int headerScreenLeft,
            int headerWidth,
            int edgeThreshold,
            int maxIconWidth,
            int[] locScratch,
            Map<View, Boolean> protectedEdgeViews,
            int[] edgeLimits,
            int depth) {
        if (current == null || depth > MAX_HEADER_WALK_DEPTH
                || current.getVisibility() != View.VISIBLE
                || current.getWidth() <= 0 || current.getHeight() <= 0) {
            return;
        }
        if (current != headerHolder) {
            String tag = viewTagLower(current);
            boolean isLeftExplicit = hasSelectorToken(tag, ".entry")
                    || hasSelectorToken(tag, ".access-point-menu-icon")
                    || hasSelectorToken(tag, ".nav_back_key");
            boolean isRightMic = hasSelectorToken(tag, ".for-mic");
            boolean isGenericIcon = hasSelectorToken(tag, ".icon")
                    || hasSelectorToken(tag, ".for-access-point-icon");

            if ((isLeftExplicit || isRightMic || isGenericIcon)
                    && current.getWidth() <= maxIconWidth) {
                current.getLocationOnScreen(locScratch);
                int screenLeft = locScratch[0];
                int screenRight = screenLeft + current.getWidth();
                int relCenter = ((screenLeft + screenRight) / 2) - headerScreenLeft;

                boolean protectLeft = (isLeftExplicit && relCenter <= headerWidth / 3)
                        || (isGenericIcon && relCenter <= edgeThreshold);
                boolean protectRight = (isRightMic && relCenter >= (headerWidth * 2) / 3)
                        || (isGenericIcon && relCenter >= headerWidth - edgeThreshold);

                if (protectLeft || protectRight) {
                    View edgeRoot = enclosingEdgeButton(current, headerHolder, maxIconWidth);
                    protectedEdgeViews.put(current, Boolean.TRUE);
                    if (edgeRoot != null && edgeRoot != headerHolder) {
                        protectedEdgeViews.put(edgeRoot, Boolean.TRUE);
                        edgeRoot.getLocationOnScreen(locScratch);
                        screenLeft = locScratch[0];
                        screenRight = screenLeft + edgeRoot.getWidth();
                    }
                    if (protectLeft && screenRight > edgeLimits[0]) {
                        edgeLimits[0] = screenRight;
                    }
                    if (protectRight && screenLeft < edgeLimits[1]) {
                        edgeLimits[1] = screenLeft;
                    }
                    return;
                }
            }
        }

        if (current instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) current;
            for (int i = 0; i < group.getChildCount(); i++) {
                collectProtectedEdgeViewsRecursive(
                        group.getChildAt(i),
                        headerHolder,
                        headerScreenLeft,
                        headerWidth,
                        edgeThreshold,
                        maxIconWidth,
                        locScratch,
                        protectedEdgeViews,
                        edgeLimits,
                        depth + 1);
            }
        }
    }

    private static View enclosingEdgeButton(View view, View headerHolder, int maxButtonWidth) {
        View best = view;
        View current = view;
        int hops = 0;
        while (current != null && current != headerHolder && hops < 4) {
            if (current.getWidth() > 0 && current.getWidth() <= maxButtonWidth
                    && (isSoftKeyView(current) || current.isClickable())) {
                best = current;
            }
            ViewParent parent = current.getParent();
            current = parent instanceof View ? (View) parent : null;
            hops++;
        }
        return best;
    }

    private static void markAncestorsUpTo(
            View view, View stopAt, Map<View, Boolean> outAncestors) {
        View current = view;
        int hops = 0;
        while (current != null && hops < MAX_HEADER_WALK_DEPTH) {
            outAncestors.put(current, Boolean.TRUE);
            if (current == stopAt) {
                break;
            }
            ViewParent parent = current.getParent();
            current = parent instanceof View ? (View) parent : null;
            hops++;
        }
    }

    private static void suppressMiddleRecursive(
            View current,
            View headerHolder,
            EdgeBounds bounds,
            Map<View, Boolean> protectedAncestors,
            Map<View, Boolean> alreadySuppressed,
            int[] locScratch,
            int depth) {
        if (current == null || depth > MAX_HEADER_WALK_DEPTH
                || current.getVisibility() != View.VISIBLE
                || current.getWidth() <= 0 || current.getHeight() <= 0) {
            return;
        }
        if (bounds.protectedEdgeViews.containsKey(current)) {
            return;
        }

        String tag = viewTagLower(current);
        boolean isBgCarrier = hasSelectorToken(tag, ".keyboard-header-area")
                || hasSelectorToken(tag, ".keyboard-base-area")
                || tag.contains("header-area");
        boolean mustRecurse = (current == headerHolder)
                || protectedAncestors.containsKey(current)
                || isBgCarrier;

        if (!mustRecurse) {
            current.getLocationOnScreen(locScratch);
            int viewLeft = locScratch[0];
            int viewRight = viewLeft + current.getWidth();
            int headerWidth = bounds.headerScreenRight - bounds.headerScreenLeft;
            boolean eligibleMiddle = isEligibleForMiddleSuppression(
                    viewLeft,
                    viewRight,
                    bounds.minCandidateScreenX,
                    bounds.maxCandidateScreenX,
                    headerWidth);

            if (eligibleMiddle) {
                // Never suppress a ViewGroup that carries a theme background drawable — descend
                // into its children instead so Frosted Glass / header surface stays intact.
                boolean groupWithBackground = (current instanceof ViewGroup)
                        && current.getBackground() != null;
                if (!groupWithBackground) {
                    if (!alreadySuppressed.containsKey(current)) {
                        suppressedMiddleViews.add(
                                new SuppressedViewState(current, current.getAlpha()));
                        alreadySuppressed.put(current, Boolean.TRUE);
                    }
                    if (current.getAlpha() != 0f) {
                        current.setAlpha(0f);
                    }
                    return;
                }
            }
        }

        if (current instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) current;
            for (int i = 0; i < group.getChildCount(); i++) {
                suppressMiddleRecursive(
                        group.getChildAt(i),
                        headerHolder,
                        bounds,
                        protectedAncestors,
                        alreadySuppressed,
                        locScratch,
                        depth + 1);
            }
        }
    }

    // -------------------------------------------------------------------------
    // Header Touch Hit-Testing & Synthetic Cancel
    // -------------------------------------------------------------------------

    private static int findHitSlotIndex(float screenX, float screenY) {
        for (int i = 0; i < activeSlots.size(); i++) {
            View cardView = activeSlots.get(i).cardViewRef.get();
            if (cardView != null && cardView.isAttachedToWindow()
                    && cardView.getVisibility() == View.VISIBLE
                    && isPointInsideView(cardView, screenX, screenY)) {
                return i;
            }
        }
        return -1;
    }

    private static boolean isHeaderToolButtonHit(
            View headerHolder, int headerScreenLeft, float screenX, float screenY) {
        int headerWidth = headerHolder.getWidth();
        if (headerWidth <= 0) {
            return false;
        }
        EdgeBounds bounds = measureProtectedEdgeViews(
                headerHolder.getContext(), headerHolder, headerScreenLeft, headerWidth);
        for (View edgeView : bounds.protectedEdgeViews.keySet()) {
            if (edgeView != null && edgeView.isAttachedToWindow()
                    && edgeView.getVisibility() == View.VISIBLE
                    && isPointInsideView(edgeView, screenX, screenY)) {
                return true;
            }
        }
        if (screenX < bounds.minCandidateScreenX || screenX > bounds.maxCandidateScreenX) {
            return true;
        }
        // Also detect toolbar icon buttons in the middle whenever Gboard is still showing its
        // toolbar strip (either inactive OR active before candidate slots have mounted).
        return (!active || activeSlots.isEmpty())
                && hasVisibleToolbarIconAt(headerHolder, screenX, screenY, 0);
    }

    private static boolean hasVisibleToolbarIconAt(
            View current, float screenX, float screenY, int depth) {
        if (current == null || depth > 10 || current.getVisibility() != View.VISIBLE
                || current.getAlpha() <= 0.05f || current.getWidth() <= 0
                || current.getHeight() <= 0) {
            return false;
        }
        if (current instanceof ImageView && isExcludedHeaderIconTag(viewTagLower(current))
                && isPointInsideView(current, screenX, screenY)) {
            return true;
        }
        if (current instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) current;
            for (int i = 0; i < group.getChildCount(); i++) {
                if (hasVisibleToolbarIconAt(group.getChildAt(i), screenX, screenY, depth + 1)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isPointInsideView(View view, float screenX, float screenY) {
        int[] loc = new int[2];
        view.getLocationOnScreen(loc);
        return screenX >= loc[0] && screenX <= loc[0] + view.getWidth()
                && screenY >= loc[1] && screenY <= loc[1] + view.getHeight();
    }

    private static void dispatchSyntheticHeaderCancel(
            View headerHolder, MotionEvent sourceEvent, long capturedDownTime) {
        MotionEvent cancel = MotionEvent.obtain(sourceEvent);
        if (cancel == null) {
            cancel = MotionEvent.obtain(
                    capturedDownTime,
                    sourceEvent.getEventTime(),
                    MotionEvent.ACTION_CANCEL,
                    sourceEvent.getX(),
                    sourceEvent.getY(),
                    0);
        } else {
            cancel.setAction(MotionEvent.ACTION_CANCEL);
        }
        if (cancel == null) {
            return;
        }
        DISPATCHING_HEADER_CANCEL.set(Boolean.TRUE);
        try {
            headerHolder.dispatchTouchEvent(cancel);
        } finally {
            DISPATCHING_HEADER_CANCEL.remove();
            cancel.recycle();
        }
    }

    private static void clearTapTracking() {
        downSlotPos = -1;
        downSuggestionIndex = -1;
        downText = null;
        downSlotEmpty = false;
        downPointerId = -1;
        downX = 0f;
        downY = 0f;
        downTimeMs = 0L;
        downCardViewRef.clear();
    }

    // -------------------------------------------------------------------------
    // Utility Helpers
    // -------------------------------------------------------------------------

    private static List<DistinctSuggestion> collectDistinctSuggestions(
            List<YandexT9ProtoModels.SuggestionItem> suggestions) {
        if (suggestions == null || suggestions.isEmpty()) {
            return Collections.emptyList();
        }
        List<DistinctSuggestion> out = new ArrayList<>(Math.min(suggestions.size(), 6));
        for (int i = 0; i < suggestions.size(); i++) {
            YandexT9ProtoModels.SuggestionItem item = suggestions.get(i);
            if (item == null || item.text == null || item.text.isEmpty()) {
                continue;
            }
            boolean dup = false;
            for (int j = 0; j < out.size(); j++) {
                if (out.get(j).text.equals(item.text)) {
                    dup = true;
                    break;
                }
            }
            if (!dup) {
                out.add(new DistinctSuggestion(i, item.text));
                if (out.size() >= 6) {
                    break;
                }
            }
        }
        return out;
    }

    private static DistinctSuggestion findNextDistinct(
            List<DistinctSuggestion> distinct, String exclude1, String exclude2) {
        for (int i = 1; i < distinct.size(); i++) {
            DistinctSuggestion cand = distinct.get(i);
            if (!cand.text.equals(exclude1) && !cand.text.equals(exclude2)) {
                return cand;
            }
        }
        return null;
    }

    private static View findHeaderHolderRecursive(View current, int depth) {
        if (current == null || depth > 16 || current.getVisibility() != View.VISIBLE
                || !current.isAttachedToWindow()) {
            return null;
        }
        Object tag = current.getTag();
        if (YandexT9CandidateBarView.BAR_TAG.equals(tag)
                || YandexT9CandidateBarView.SWIPE_TRAIL_TAG.equals(tag)) {
            return null;
        }
        if (isVisibleAttachedHeaderHolder(current)) {
            return current;
        }
        if (current instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) current;
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = findHeaderHolderRecursive(group.getChildAt(i), depth + 1);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static boolean isVisibleAttachedHeaderHolder(View view) {
        if (view == null || !view.isAttachedToWindow() || view.getVisibility() != View.VISIBLE
                || view.getWidth() <= 0 || view.getHeight() <= 0) {
            return false;
        }
        return isHeaderHolder(view);
    }

    private static boolean isEffectivelyVisibleUpTo(View view, View stopAt) {
        View current = view;
        int hops = 0;
        while (current != null && hops < MAX_HEADER_WALK_DEPTH) {
            if (current.getVisibility() != View.VISIBLE || current.getAlpha() <= 0.05f) {
                return false;
            }
            if (current == stopAt) {
                return true;
            }
            ViewParent parent = current.getParent();
            current = parent instanceof View ? (View) parent : null;
            hops++;
        }
        return false;
    }

    static int computeChildStateFlags(boolean visible, int width, int height) {
        int flags = visible ? 1 : 0;
        if (width > 0 && height > 0) {
            flags |= 2;
        }
        return flags;
    }

    private static int computeVisibleChildSignature(ViewGroup group) {
        int count = group.getChildCount();
        int hash = count;
        for (int i = 0; i < count; i++) {
            View child = group.getChildAt(i);
            int stateFlags = child == null
                    ? 0
                    : computeChildStateFlags(
                            child.getVisibility() == View.VISIBLE,
                            child.getWidth(),
                            child.getHeight());
            hash = 31 * hash + (System.identityHashCode(child) ^ stateFlags);
        }
        return hash;
    }

    private static String safeReadText(TextView tv) {
        CharSequence cs = tv.getText();
        return cs == null ? "" : cs.toString();
    }

    private static String viewTagLower(View view) {
        if (view == null) {
            return "";
        }
        Object tag = view.getTag();
        if (tag instanceof CharSequence) {
            return tag.toString().toLowerCase(Locale.ROOT);
        }
        return "";
    }

    private static String safeResourceEntryName(View view) {
        int id = view.getId();
        if (id == NO_ID) {
            return "";
        }
        try {
            Resources res = view.getResources();
            if (res == null) {
                return "";
            }
            String name = res.getResourceEntryName(id);
            return name == null ? "" : name.toLowerCase(Locale.ROOT);
        } catch (Resources.NotFoundException notFound) {
            return "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static float resolveTouchSlopPx(Context context) {
        if (context == null) {
            return 24f;
        }
        try {
            return ViewConfiguration.get(context).getScaledTouchSlop();
        } catch (Throwable ignored) {
            return 24f;
        }
    }

    private static int dp(Context context, int value) {
        float density = context != null
                ? context.getResources().getDisplayMetrics().density : 1f;
        return Math.max(1, Math.round(value * density));
    }

    private static void recordDiagnosticsIfChanged(int cardCount, String tier, String summary) {
        String key = cardCount + "|" + tier + "|" + summary;
        if (key.equals(lastRecordedDiagKey)) {
            return;
        }
        lastRecordedDiagKey = key;
        YandexT9Diagnostics.recordNativeCards(cardCount, tier, summary);
    }

    private static void logAndRecordError(String stage, Throwable error) {
        try {
            Log.w(TAG, stage + " failed", error);
        } catch (Throwable ignored) {
            // Pure-JVM fallback.
        }
        YandexT9Diagnostics.recordError(stage, error);
    }

    // -------------------------------------------------------------------------
    // Internal Value Objects
    // -------------------------------------------------------------------------

    private static final class DistinctSuggestion {
        final int index;
        final String text;

        DistinctSuggestion(int index, String text) {
            this.index = index;
            this.text = text;
        }
    }

    private static final class NativeSlot {
        final WeakReference<View> cardViewRef;
        final WeakReference<TextView> textViewRef;
        final int screenLeft;
        final int screenCenter;

        String desiredText = "";
        int suggestionIndex = -1;
        boolean wantBold;
        boolean isCenterSlot;
        boolean hasInjected;
        String lastInjectedText;
        WeakReference<CharSequence> lastInjectedCharSeqRef = new WeakReference<>(null);

        NativeSlot(View cardView, TextView textView, int screenLeft, int screenCenter) {
            this.cardViewRef = new WeakReference<>(cardView);
            this.textViewRef = new WeakReference<>(textView);
            this.screenLeft = screenLeft;
            this.screenCenter = screenCenter;
        }
    }

    private static final class DiscoveryResult {
        final String tier;
        final List<NativeSlot> slots;

        DiscoveryResult(String tier, List<NativeSlot> slots) {
            this.tier = tier;
            this.slots = slots;
        }
    }

    private static final class EdgeBounds {
        final int headerScreenLeft;
        final int headerScreenRight;
        final int minCandidateScreenX;
        final int maxCandidateScreenX;
        final Map<View, Boolean> protectedEdgeViews;

        EdgeBounds(
                int headerScreenLeft,
                int headerScreenRight,
                int minCandidateScreenX,
                int maxCandidateScreenX,
                Map<View, Boolean> protectedEdgeViews) {
            this.headerScreenLeft = headerScreenLeft;
            this.headerScreenRight = headerScreenRight;
            this.minCandidateScreenX = minCandidateScreenX;
            this.maxCandidateScreenX = maxCandidateScreenX;
            this.protectedEdgeViews = protectedEdgeViews;
        }
    }

    private static final class SuppressedViewState {
        final WeakReference<View> viewRef;
        final float originalAlpha;

        SuppressedViewState(View view, float originalAlpha) {
            this.viewRef = new WeakReference<>(view);
            this.originalAlpha = originalAlpha;
        }
    }
}
