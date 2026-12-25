package dev.jason.gboardpatches.extension.yandext9.input;

import android.content.Context;
import android.view.MotionEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import dev.jason.gboardpatches.extension.yandext9.assets.YandexNativeLibraryLoader;
import dev.jason.gboardpatches.extension.yandext9.assets.YandexT9AssetManager;
import dev.jason.gboardpatches.extension.yandext9.diagnostics.YandexT9Diagnostics;
import dev.jason.gboardpatches.extension.yandext9.engine.YandexNeurocorrectEngine;
import dev.jason.gboardpatches.extension.yandext9.engine.YandexT9Engine;
import dev.jason.gboardpatches.extension.yandext9.engine.YandexT9ProtoModels;
import dev.jason.gboardpatches.extension.yandext9.settings.YandexT9Settings;

/**
 * Pure, unit-testable state machine and Android {@link InputConnection}/{@link MotionEvent}
 * controller for Yandex T9 tap typing, swipe typing, autocorrect undo, candidate selection,
 * and asynchronous punctuation neurocorrection.
 */
public final class YandexT9InputController {
    // Standard Android MotionEvent masked action constants (kept pure-Java for JVM tests).
    public static final int ACTION_DOWN = 0;
    public static final int ACTION_UP = 1;
    public static final int ACTION_MOVE = 2;
    public static final int ACTION_CANCEL = 3;
    public static final int ACTION_POINTER_DOWN = 5;
    public static final int ACTION_POINTER_UP = 6;

    // Standard Android InputType bitmasks (kept pure-Java for JVM tests).
    public static final int TYPE_MASK_CLASS = 0x0000000f;
    public static final int TYPE_CLASS_TEXT = 0x00000001;
    public static final int TYPE_CLASS_NUMBER = 0x00000002;
    public static final int TYPE_MASK_VARIATION = 0x00000ff0;
    public static final int TYPE_TEXT_VARIATION_URI = 0x00000010;
    public static final int TYPE_TEXT_VARIATION_EMAIL_ADDRESS = 0x00000020;
    public static final int TYPE_TEXT_VARIATION_PASSWORD = 0x00000080;
    public static final int TYPE_TEXT_VARIATION_VISIBLE_PASSWORD = 0x00000090;
    public static final int TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS = 0x000000d0;
    public static final int TYPE_TEXT_VARIATION_WEB_PASSWORD = 0x000000e0;
    public static final int TYPE_TEXT_FLAG_CAP_CHARACTERS = 0x00001000;
    public static final int TYPE_TEXT_FLAG_CAP_WORDS = 0x00002000;
    public static final int TYPE_TEXT_FLAG_CAP_SENTENCES = 0x00004000;
    public static final int TYPE_TEXT_FLAG_NO_SUGGESTIONS = 0x00080000;

    public static final int CAP_MODE_LOWER = 0;
    public static final int CAP_MODE_FIRST_UPPER = 1;
    public static final int CAP_MODE_ALL_CAPS = 2;

    private static final int CONTEXT_LOOKBACK_CHARS = 256;
    private static final int MAX_SWIPE_POINTS = 256;
    private static final float SWIPE_DISTANCE_KEY_WIDTH_FACTOR = 0.85f;
    private static final int MIN_NEURO_WORDS = 3;
    private static final int MIN_NEURO_CHARS = 14;
    private static final int MAX_NEURO_CHARS = 240;
    private static final long COMPOSING_SELECTION_GRACE_MS = 250L;
    private static final long STALE_PREFIX_GRACE_MS = 1000L;
    private static final long DOUBLE_TAP_SHIFT_MS = 300L;

    interface MonotonicClock {
        long nowMs();
    }

    private static final MonotonicClock DEFAULT_MONOTONIC_CLOCK = new MonotonicClock() {
        @Override
        public long nowMs() {
            return System.nanoTime() / 1_000_000L;
        }
    };

    public interface EnginePort {
        boolean ensureLoadedForLocale(String locale);

        default boolean isNativeLoaded() {
            return true;
        }

        void updateKeyboardLayout(String locale, String layoutId, int width, int height,
                int mostCommonKeyWidth, int mostCommonKeyHeight,
                List<YandexT9ProtoModels.KeyRect> keys);

        YandexT9ProtoModels.SuggestionsResult querySuggestions(String locale, String typedInput,
                List<YandexT9ProtoModels.TouchPoint> points, List<String> prevWords,
                boolean startOfSentence, String fullContext, String packageName, boolean isSwipe,
                int capitalizationMode, boolean autocorrectEnabled);

        void recordAcceptedWord(String locale, String typedWord, String acceptedWord,
                String prevWord, boolean isSwipe);

        void savePersonalDictionariesAsync();
    }

    public interface NeurocorrectPort {
        boolean isAvailable();

        void requestCorrectionAsync(String sentence, YandexNeurocorrectEngine.Callback callback);
    }

    public interface TextEditorPort {
        CharSequence getTextBeforeCursor(int n);

        boolean setComposingText(CharSequence text, int newCursorPosition);

        boolean commitText(CharSequence text, int newCursorPosition);

        boolean finishComposingText();

        boolean deleteSurroundingText(int beforeLength, int afterLength);

        void beginBatchEdit();

        void endBatchEdit();
    }

    public interface SettingsPort {
        boolean isEnabled();

        boolean isAutocorrectEnabled();

        boolean isSwipeEnabled();

        boolean isMultiAutoccEnabled();

        boolean isNeurocorrectEnabled();

        boolean isCoreEngineReady();

        default boolean isLanguageDownloaded(String locale) {
            return true;
        }

        boolean isSetupBannerDismissed();

        void dismissSetupBanner();
    }

    public interface UiPort {
        void showCandidates(List<YandexT9ProtoModels.SuggestionItem> suggestions,
                boolean willAutocorrect, String neuroOriginal, String neuroCorrected);

        void showSetupBanner();

        void hideBar();

        void updateSwipeTrail(List<YandexT9ProtoModels.TouchPoint> points);

        void clearSwipeTrail();

        void openSetupActivity();

        void dispatchSyntheticCancel(long gestureDownTimeMs);
    }

    public static final class EditorFieldInfo {
        public final int inputType;
        public final String packageName;

        public EditorFieldInfo(int inputType, String packageName) {
            this.inputType = inputType;
            this.packageName = packageName == null ? "" : packageName;
        }

        public static EditorFieldInfo from(EditorInfo editorInfo) {
            if (editorInfo == null) {
                return null;
            }
            return new EditorFieldInfo(editorInfo.inputType, editorInfo.packageName);
        }

        public boolean isEligibleForT9() {
            int inputClass = inputType & TYPE_MASK_CLASS;
            if (inputClass != TYPE_CLASS_TEXT) {
                return false;
            }
            // Respect explicit opt-out (e.g. OTP/code/custom sensitive fields that omit password variation).
            if ((inputType & TYPE_TEXT_FLAG_NO_SUGGESTIONS) != 0) {
                return false;
            }
            int variation = inputType & TYPE_MASK_VARIATION;
            return variation != TYPE_TEXT_VARIATION_PASSWORD
                    && variation != TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                    && variation != TYPE_TEXT_VARIATION_WEB_PASSWORD
                    && variation != TYPE_TEXT_VARIATION_URI
                    && variation != TYPE_TEXT_VARIATION_EMAIL_ADDRESS
                    && variation != TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS;
        }

        public boolean isCapCharacters() {
            return (inputType & TYPE_TEXT_FLAG_CAP_CHARACTERS) != 0;
        }

        public boolean isCapWords() {
            return (inputType & TYPE_TEXT_FLAG_CAP_WORDS) != 0;
        }

        public boolean isCapSentences() {
            return (inputType & TYPE_TEXT_FLAG_CAP_SENTENCES) != 0;
        }
    }

    private static final class AutocorrectionUndo {
        final String rawWord;
        final String committedWord;
        final int deleteLength;

        AutocorrectionUndo(String rawWord, String committedWord, int deleteLength) {
            this.rawWord = rawWord;
            this.committedWord = committedWord;
            this.deleteLength = deleteLength;
        }
    }

    private static final class ContextWindow {
        final String fullContext;
        final List<String> prevWords;
        final boolean startOfSentence;

        ContextWindow(String fullContext, List<String> prevWords, boolean startOfSentence) {
            this.fullContext = fullContext;
            this.prevWords = prevWords;
            this.startOfSentence = startOfSentence;
        }

        String lastPrevWord() {
            return prevWords.isEmpty() ? "" : prevWords.get(prevWords.size() - 1);
        }
    }

    private final EnginePort engine;
    private final NeurocorrectPort neurocorrect;
    private final SettingsPort settings;
    private final UiPort ui;
    private final long longPressTimeoutMs;
    private final float touchSlopPx;
    private volatile MonotonicClock monotonicClock = DEFAULT_MONOTONIC_CLOCK;

    private final Object stateLock = new Object();

    // Session state
    private long sessionGeneration;
    private EditorFieldInfo activeEditorField;
    private String activeLocale = "en";
    private int lastSyncedLayoutHash;
    private String lastSyncedLayoutId = "";

    // Composing & suggestion state
    private final StringBuilder composingWord = new StringBuilder();
    private final List<YandexT9ProtoModels.TouchPoint> composingTapPoints = new ArrayList<>();
    private long composingStartTimeMs;
    private long lastComposingEditMonotonicMs;
    private boolean composingWasSwipe;
    private boolean suppressAutocorrectForCurrentWord;
    private YandexT9ProtoModels.SuggestionsResult lastResult =
            YandexT9ProtoModels.SuggestionsResult.empty();
    private AutocorrectionUndo lastAutocorrection;
    private String lastPrevWord = "";
    private String lastNeuroRequestedSentence = "";
    private String pendingNeuroOriginal;
    private String pendingNeuroCorrected;

    // Shift / Auto-Shift tracking (compensates for ACTION_CANCEL keeping Gboard Shift visually ON)
    private boolean userSingleShift;
    private boolean userCapsLock;
    private boolean shiftConsumedWhileLayoutShifted;
    private long lastShiftTapTimeMs;

    // Active touch gesture state
    private boolean dispatchingSyntheticCancel;
    private GboardKeyLayoutInspector.LayoutSnapshot cachedGestureLayout;
    private int cachedLayoutViewIdHash;
    private int cachedLayoutWidth;
    private int cachedLayoutHeight;
    private boolean gestureActive;
    private int activePointerId = -1;
    private float downX;
    private float downY;
    private float lastTouchX;
    private float lastTouchY;
    private long gestureDownTimeMs;
    private long pointerDownTimeMs;
    private long lastEventTimeMs;
    private GboardKeyLayoutInspector.KeyInfo downKey;
    private boolean gestureDelegatedToStock;
    private boolean gestureConsumed;
    private boolean swiping;
    private boolean swipeStartedShifted;
    private final List<YandexT9ProtoModels.TouchPoint> swipePoints = new ArrayList<>();
    private final Set<GboardKeyLayoutInspector.KeyInfo> visitedLetterKeys = new LinkedHashSet<>();

    public YandexT9InputController(
            EnginePort engine,
            NeurocorrectPort neurocorrect,
            SettingsPort settings,
            UiPort ui,
            long longPressTimeoutMs,
            float touchSlopPx) {
        this.engine = engine;
        this.neurocorrect = neurocorrect;
        this.settings = settings;
        this.ui = ui;
        this.longPressTimeoutMs = Math.max(150L, longPressTimeoutMs);
        this.touchSlopPx = Math.max(4f, touchSlopPx);
    }

    public boolean isDispatchingSyntheticCancel() {
        return dispatchingSyntheticCancel;
    }

    public void runWithSyntheticCancelGuard(Runnable action) {
        if (action == null) {
            return;
        }
        dispatchingSyntheticCancel = true;
        try {
            action.run();
        } finally {
            dispatchingSyntheticCancel = false;
        }
    }

    public long getLastDownTimeMs() {
        return gestureDownTimeMs;
    }

    public long getLastEventTimeMs() {
        return lastEventTimeMs;
    }

    public float getLastTouchX() {
        return lastTouchX;
    }

    public float getLastTouchY() {
        return lastTouchY;
    }

    public String getComposingWord() {
        synchronized (stateLock) {
            return composingWord.toString();
        }
    }

    void setMonotonicClockForTest(MonotonicClock clock) {
        this.monotonicClock = clock != null ? clock : DEFAULT_MONOTONIC_CLOCK;
    }

    GboardKeyLayoutInspector.LayoutSnapshot getCachedGestureLayout() {
        synchronized (stateLock) {
            return cachedGestureLayout;
        }
    }

    void setCachedGestureLayoutForTest(GboardKeyLayoutInspector.LayoutSnapshot layout) {
        synchronized (stateLock) {
            this.cachedGestureLayout = layout;
        }
    }

    public void onInputViewStarted(EditorFieldInfo editorFieldInfo, boolean restarting) {
        synchronized (stateLock) {
            sessionGeneration++;
            activeEditorField = editorFieldInfo;
            lastSyncedLayoutHash = 0;
            lastSyncedLayoutId = "";
            resetComposingStateLocked();
            resetGestureStateLocked(true);
            resetShiftStateLocked();
            lastNeuroRequestedSentence = "";
        }
        ui.clearSwipeTrail();
        if (!settings.isEnabled()) {
            YandexT9Diagnostics.recordBypass(YandexT9Diagnostics.BYPASS_DISABLED, "pref_disabled");
            ui.hideBar();
            return;
        }
        if (editorFieldInfo == null || !editorFieldInfo.isEligibleForT9()) {
            YandexT9Diagnostics.recordBypass(
                    YandexT9Diagnostics.BYPASS_INELIGIBLE_FIELD,
                    describeEditorField(editorFieldInfo));
            ui.hideBar();
            return;
        }
        if (!settings.isCoreEngineReady()) {
            YandexT9Diagnostics.recordBypass(
                    YandexT9Diagnostics.BYPASS_SETUP_INCOMPLETE, "core_not_ready");
            if (!settings.isSetupBannerDismissed()) {
                ui.showSetupBanner();
            } else {
                ui.hideBar();
            }
            return;
        }
        if (!restarting) {
            ui.hideBar();
        }
    }

    public void onSelectionUpdated(int selectionStart, int selectionEnd, TextEditorPort editor) {
        boolean showBanner = false;
        boolean hideBar = false;
        synchronized (stateLock) {
            if (activeEditorField == null || !activeEditorField.isEligibleForT9()
                    || !settings.isEnabled()) {
                resetComposingStateLocked();
                hideBar = true;
            } else if (!settings.isCoreEngineReady()) {
                resetComposingStateLocked();
                if (!settings.isSetupBannerDismissed()) {
                    showBanner = true;
                } else {
                    hideBar = true;
                }
            } else if (selectionStart < 0 || selectionStart != selectionEnd) {
                resetComposingStateLocked();
                hideBar = true;
            } else if (editor != null) {
                String currentComposing = composingWord.toString();
                if (!currentComposing.isEmpty()) {
                    CharSequence before = safeTextBeforeCursor(
                            editor, currentComposing.length() + 4);
                    String beforeStr = before != null ? before.toString() : "";
                    boolean exactMatch = beforeStr.endsWith(currentComposing);
                    long nowMs = monotonicClock.nowMs();
                    long elapsedSinceEdit = lastComposingEditMonotonicMs > 0L
                            ? (nowMs - lastComposingEditMonotonicMs) : Long.MAX_VALUE;
                    boolean withinGrace = elapsedSinceEdit >= 0L
                            && elapsedSinceEdit < COMPOSING_SELECTION_GRACE_MS;
                    boolean withinStalePrefixWindow = elapsedSinceEdit >= 0L
                            && elapsedSinceEdit < STALE_PREFIX_GRACE_MS;
                    boolean stalePrefix = withinStalePrefixWindow
                            && isStaleComposingPrefix(beforeStr, currentComposing);
                    if (!exactMatch && !withinGrace && !stalePrefix) {
                        resetComposingStateLocked();
                        hideBar = true;
                    }
                } else if (lastAutocorrection != null) {
                    String expected = lastAutocorrection.committedWord + " ";
                    CharSequence before = safeTextBeforeCursor(editor, expected.length() + 4);
                    if (before == null || !before.toString().endsWith(expected)) {
                        lastAutocorrection = null;
                    }
                }
            }
        }
        if (showBanner) {
            ui.showSetupBanner();
        } else if (hideBar) {
            ui.hideBar();
        }
    }

    public void onSessionEnded() {
        synchronized (stateLock) {
            sessionGeneration++;
            lastSyncedLayoutHash = 0;
            lastSyncedLayoutId = "";
            resetComposingStateLocked();
            resetGestureStateLocked(true);
            resetShiftStateLocked();
            activeEditorField = null;
        }
        ui.clearSwipeTrail();
        ui.hideBar();
        if (engine != null) {
            engine.savePersonalDictionariesAsync();
        }
    }

    public void onSetupBannerDismissed() {
        settings.dismissSetupBanner();
        ui.hideBar();
    }

    public void onSetupDownloadClicked() {
        ui.openSetupActivity();
    }

    public void onSettingsClicked() {
        ui.openSetupActivity();
    }

    /**
     * Processes a touch event on Gboard's {@code SoftKeyboardView}.
     *
     * @return {@code true} to consume the touch event (preventing stock Gboard from handling it),
     *         or {@code false} to pass through to stock Gboard.
     */
    public boolean onTouchEvent(
            GboardKeyLayoutInspector.LayoutSnapshot layout,
            TextEditorPort editor,
            int actionMasked,
            int pointerId,
            float x,
            float y,
            long eventTimeMs) {
        long downTime = actionMasked == ACTION_DOWN ? eventTimeMs : gestureDownTimeMs;
        return onTouchEventInternal(layout, editor, actionMasked, pointerId, x, y,
                downTime, eventTimeMs);
    }

    private boolean onTouchEventInternal(
            GboardKeyLayoutInspector.LayoutSnapshot layout,
            TextEditorPort editor,
            int actionMasked,
            int pointerId,
            float x,
            float y,
            long rawDownTimeMs,
            long eventTimeMs) {
        if (dispatchingSyntheticCancel) {
            return false;
        }

        lastTouchX = x;
        lastTouchY = y;
        lastEventTimeMs = eventTimeMs;

        // Pre-flight eligibility checks: pass through transparently to stock Gboard when inactive.
        if (!settings.isEnabled()) {
            if (actionMasked == ACTION_DOWN) {
                YandexT9Diagnostics.recordBypass(
                        YandexT9Diagnostics.BYPASS_DISABLED, "pref_disabled");
            }
            if (actionMasked == ACTION_DOWN || actionMasked == ACTION_CANCEL) {
                resetGestureAndTrail(true);
            }
            return false;
        }
        if (activeEditorField == null || !activeEditorField.isEligibleForT9() || editor == null) {
            if (actionMasked == ACTION_DOWN) {
                String detail = editor == null
                        ? "null_ic"
                        : describeEditorField(activeEditorField);
                YandexT9Diagnostics.recordBypass(
                        YandexT9Diagnostics.BYPASS_INELIGIBLE_FIELD, detail);
            }
            if (actionMasked == ACTION_DOWN || actionMasked == ACTION_CANCEL) {
                resetGestureAndTrail(true);
            }
            return false;
        }
        if (layout == null) {
            if (actionMasked == ACTION_DOWN) {
                YandexT9Diagnostics.recordBypass(
                        YandexT9Diagnostics.BYPASS_NO_LAYOUT, "null_layout");
            }
            if (actionMasked == ACTION_DOWN || actionMasked == ACTION_CANCEL) {
                resetGestureAndTrail(true);
            }
            return false;
        }
        if (!layout.isAlphabeticKeyboard()) {
            if (actionMasked == ACTION_DOWN) {
                YandexT9Diagnostics.recordBypass(
                        YandexT9Diagnostics.BYPASS_TOO_FEW_LETTERS,
                        "letters=" + layout.letterKeyCount + "/"
                                + GboardKeyLayoutInspector.MIN_ALPHABETIC_LETTER_KEYS
                                + " keys=" + layout.keys.size()
                                + " locale=" + layout.locale);
            }
            if (actionMasked == ACTION_DOWN || actionMasked == ACTION_CANCEL) {
                resetGestureAndTrail(true);
            }
            return false;
        }

        if (engine == null || !engine.ensureLoadedForLocale(layout.locale)) {
            if (actionMasked == ACTION_DOWN) {
                resetGestureAndTrail(true);
                if (!settings.isCoreEngineReady()) {
                    YandexT9Diagnostics.recordBypass(
                            YandexT9Diagnostics.BYPASS_SETUP_INCOMPLETE,
                            "core_not_ready locale=" + layout.locale);
                    if (!settings.isSetupBannerDismissed()) {
                        ui.showSetupBanner();
                    } else {
                        ui.hideBar();
                    }
                } else if (!settings.isLanguageDownloaded(layout.locale)) {
                    YandexT9Diagnostics.recordBypass(
                            YandexT9Diagnostics.BYPASS_LOCALE_NOT_DOWNLOADED,
                            "locale=" + layout.locale);
                    ui.hideBar();
                } else if (engine != null && !engine.isNativeLoaded()) {
                    YandexT9Diagnostics.recordBypass(
                            YandexT9Diagnostics.BYPASS_NATIVE_LOAD_FAILED,
                            "locale=" + layout.locale);
                    ui.hideBar();
                } else {
                    YandexT9Diagnostics.recordBypass(
                            YandexT9Diagnostics.BYPASS_DICT_OPEN_FAILED,
                            "locale=" + layout.locale);
                    ui.hideBar();
                }
            }
            return false;
        }

        if (actionMasked == ACTION_DOWN) {
            YandexT9Diagnostics.recordBypass(
                    YandexT9Diagnostics.BYPASS_NONE, "locale=" + layout.locale);
        }

        syncLayoutIfNeeded(layout);

        boolean consumed;
        switch (actionMasked) {
            case ACTION_DOWN:
                consumed = handleActionDown(layout, editor, pointerId, x, y,
                        rawDownTimeMs, eventTimeMs);
                break;
            case ACTION_POINTER_DOWN:
                consumed = handleActionPointerDown(layout, editor, pointerId, x, y, eventTimeMs);
                break;
            case ACTION_MOVE:
                consumed = handleActionMove(layout, pointerId, x, y, eventTimeMs);
                break;
            case ACTION_UP:
                consumed = handleActionUp(layout, editor, x, y, eventTimeMs, true);
                break;
            case ACTION_POINTER_UP:
                if (pointerId != activePointerId) {
                    consumed = gestureConsumed;
                } else {
                    consumed = handleActionUp(layout, editor, x, y, eventTimeMs, false);
                }
                break;
            case ACTION_CANCEL:
                resetGestureAndTrail(true);
                consumed = false;
                break;
            default:
                consumed = gestureConsumed;
                break;
        }
        if (consumed) {
            YandexT9Diagnostics.recordTouchConsumed();
        }
        return consumed;
    }

    public void onCandidateClicked(int index, String candidateText, TextEditorPort editor) {
        if (candidateText == null || candidateText.isEmpty() || editor == null) {
            return;
        }
        String rawWord;
        boolean wasSwipe;
        String prevWord;
        String locale;
        String pkgName;
        synchronized (stateLock) {
            if (activeEditorField == null || !activeEditorField.isEligibleForT9()) {
                return;
            }
            rawWord = composingWord.toString();
            wasSwipe = composingWasSwipe;
            prevWord = lastPrevWord;
            locale = activeLocale;
            pkgName = activeEditorField.packageName;
        }

        if (!rawWord.isEmpty()) {
            editor.commitText(candidateText + " ", 1);
        } else {
            CharSequence before = safeTextBeforeCursor(editor, 8);
            boolean needsLeadingSpace = needsLeadingSpaceBeforeWord(before);
            editor.commitText((needsLeadingSpace ? " " : "") + candidateText + " ", 1);
        }

        if (engine != null) {
            engine.recordAcceptedWord(locale, rawWord, candidateText, prevWord, wasSwipe);
        }

        synchronized (stateLock) {
            resetComposingStateLocked();
            lastAutocorrection = null;
        }

        refreshNextWordPredictions(locale, pkgName, editor);
        maybeRequestNeurocorrect(editor);
    }

    public void onNeurocorrectClicked(String originalSentence, String correctedSentence,
            TextEditorPort editor) {
        if (originalSentence == null || originalSentence.isEmpty()
                || correctedSentence == null || correctedSentence.isEmpty()
                || editor == null) {
            return;
        }
        CharSequence beforeSeq = safeTextBeforeCursor(
                editor, Math.max(CONTEXT_LOOKBACK_CHARS, originalSentence.length() + 16));
        if (beforeSeq == null) {
            return;
        }
        String before = beforeSeq.toString();
        boolean trailingSpace = false;
        int deleteLen = 0;
        if (before.endsWith(originalSentence + " ")) {
            trailingSpace = true;
            deleteLen = originalSentence.length() + 1;
        } else if (before.endsWith(originalSentence)) {
            deleteLen = originalSentence.length();
        } else {
            clearPendingNeuro();
            return;
        }

        String replacement = trailingSpace ? (correctedSentence + " ") : correctedSentence;
        editor.beginBatchEdit();
        try {
            editor.finishComposingText();
            if (editor.deleteSurroundingText(deleteLen, 0)) {
                editor.commitText(replacement, 1);
            }
        } finally {
            editor.endBatchEdit();
        }

        synchronized (stateLock) {
            resetComposingStateLocked();
            pendingNeuroOriginal = null;
            pendingNeuroCorrected = null;
            lastNeuroRequestedSentence = correctedSentence;
        }
        ui.hideBar();
    }

    private boolean handleActionDown(GboardKeyLayoutInspector.LayoutSnapshot layout,
            TextEditorPort editor, int pointerId, float x, float y,
            long rawDownTimeMs, long eventTimeMs) {
        // Keep cachedGestureLayout valid for the entire gesture (ACTION_DOWN -> MOVE -> UP).
        resetGestureAndTrail(false);
        gestureActive = true;
        activePointerId = pointerId;
        downX = x;
        downY = y;
        gestureDownTimeMs = rawDownTimeMs > 0L ? rawDownTimeMs : eventTimeMs;
        pointerDownTimeMs = eventTimeMs;
        downKey = layout.findKeyAt(x, y);
        swipeStartedShifted = layout.shifted;

        if (!layout.shifted && (downKey == null || downKey.kind != GboardKeyLayoutInspector.KeyKind.SHIFT)) {
            synchronized (stateLock) {
                userSingleShift = false;
                userCapsLock = false;
                shiftConsumedWhileLayoutShifted = false;
            }
        }

        if (downKey == null) {
            gestureDelegatedToStock = true;
            return false;
        }

        switch (downKey.kind) {
            case LETTER:
                synchronized (stateLock) {
                    lastShiftTapTimeMs = 0L;
                }
                visitedLetterKeys.add(downKey);
                swipePoints.add(new YandexT9ProtoModels.TouchPoint(
                        Math.round(x), Math.round(y), 0, pointerId));
                // Always pass ACTION_DOWN through so Gboard displays native popup/highlight/haptics.
                return false;

            case SPACE:
                synchronized (stateLock) {
                    lastShiftTapTimeMs = 0L;
                }
                if (getComposingWord().isEmpty()) {
                    gestureDelegatedToStock = true;
                }
                return false;

            case BACKSPACE:
                synchronized (stateLock) {
                    lastShiftTapTimeMs = 0L;
                }
                if (getComposingWord().isEmpty() && !canUndoLastAutocorrection(editor)) {
                    synchronized (stateLock) {
                        lastAutocorrection = null;
                    }
                    gestureDelegatedToStock = true;
                }
                return false;

            case SHIFT:
                // Track single-shot Shift vs double-tap Caps Lock; let stock handle Shift visuals.
                synchronized (stateLock) {
                    if (userCapsLock) {
                        userCapsLock = false;
                        userSingleShift = false;
                        shiftConsumedWhileLayoutShifted = false;
                        lastShiftTapTimeMs = 0L;
                    } else if (lastShiftTapTimeMs > 0L
                            && (eventTimeMs - lastShiftTapTimeMs) >= 0L
                            && (eventTimeMs - lastShiftTapTimeMs) <= DOUBLE_TAP_SHIFT_MS) {
                        userCapsLock = true;
                        userSingleShift = false;
                        shiftConsumedWhileLayoutShifted = false;
                        lastShiftTapTimeMs = 0L;
                    } else {
                        userSingleShift = true;
                        shiftConsumedWhileLayoutShifted = false;
                        lastShiftTapTimeMs = eventTimeMs;
                    }
                }
                gestureDelegatedToStock = true;
                return false;

            case ENTER:
            case OTHER:
            default:
                synchronized (stateLock) {
                    lastShiftTapTimeMs = 0L;
                }
                finalizeComposingBeforeStockControlKey(editor);
                gestureDelegatedToStock = true;
                return false;
        }
    }

    private boolean handleActionPointerDown(GboardKeyLayoutInspector.LayoutSnapshot layout,
            TextEditorPort editor, int newPointerId, float newX, float newY, long eventTimeMs) {
        if (!gestureActive || gestureDelegatedToStock) {
            return false;
        }
        if (swiping) {
            return true;
        }
        long elapsed = Math.max(0L, eventTimeMs - pointerDownTimeMs);
        if (downKey != null && downKey.kind == GboardKeyLayoutInspector.KeyKind.LETTER
                && elapsed < longPressTimeoutMs) {
            // Fast two-thumb typing: complete first finger's tap and begin tracking second pointer.
            if (!gestureConsumed) {
                ui.dispatchSyntheticCancel(gestureDownTimeMs);
                gestureConsumed = true;
            }
            handleLetterTap(downKey, downX, downY, eventTimeMs, layout, editor);
            armSecondaryPointer(layout, editor, newPointerId, newX, newY, eventTimeMs);
            return true;
        }
        if (gestureConsumed && downKey == null) {
            // Subsequent tap while an earlier pointer stays down after Gboard was cancelled.
            armSecondaryPointer(layout, editor, newPointerId, newX, newY, eventTimeMs);
            return true;
        }
        return gestureConsumed;
    }

    private void armSecondaryPointer(GboardKeyLayoutInspector.LayoutSnapshot layout,
            TextEditorPort editor, int newPointerId, float newX, float newY, long eventTimeMs) {
        GboardKeyLayoutInspector.KeyInfo secondKey = layout.findKeyAt(newX, newY);
        activePointerId = newPointerId;
        downX = newX;
        downY = newY;
        // Preserve gestureDownTimeMs for synthetic ACTION_CANCEL; only update pointerDownTimeMs.
        pointerDownTimeMs = eventTimeMs;
        downKey = secondKey;
        swiping = false;
        swipeStartedShifted = layout.shifted;
        visitedLetterKeys.clear();
        swipePoints.clear();
        if (secondKey == null) {
            return;
        }
        if (secondKey.kind == GboardKeyLayoutInspector.KeyKind.LETTER) {
            visitedLetterKeys.add(secondKey);
            swipePoints.add(new YandexT9ProtoModels.TouchPoint(
                    Math.round(newX), Math.round(newY), 0, newPointerId));
        } else if (secondKey.kind == GboardKeyLayoutInspector.KeyKind.ENTER
                || secondKey.kind == GboardKeyLayoutInspector.KeyKind.OTHER) {
            finalizeComposingBeforeStockControlKey(editor);
        }
    }

    private boolean handleActionMove(GboardKeyLayoutInspector.LayoutSnapshot layout,
            int pointerId, float x, float y, long eventTimeMs) {
        if (!gestureActive || gestureDelegatedToStock) {
            return false;
        }
        if (downKey == null || pointerId != activePointerId) {
            return gestureConsumed;
        }

        long elapsed = Math.max(0L, eventTimeMs - pointerDownTimeMs);
        float dx = x - downX;
        float dy = y - downY;
        float dist = (float) Math.hypot(dx, dy);

        if (downKey.kind == GboardKeyLayoutInspector.KeyKind.SPACE) {
            if (!gestureConsumed && (Math.abs(dx) > touchSlopPx || elapsed >= longPressTimeoutMs)) {
                // Delegate to preserve Spacebar Cursor Trackpad and language switcher long-press.
                synchronized (stateLock) {
                    resetComposingStateLocked();
                    lastAutocorrection = null;
                }
                ui.hideBar();
                gestureDelegatedToStock = true;
            }
            return gestureConsumed;
        }

        if (downKey.kind == GboardKeyLayoutInspector.KeyKind.BACKSPACE) {
            if (!gestureConsumed && (dist > touchSlopPx || elapsed >= longPressTimeoutMs)) {
                // Delegate to preserve swipe-to-delete and hold-to-repeat Backspace.
                synchronized (stateLock) {
                    resetComposingStateLocked();
                    lastAutocorrection = null;
                }
                gestureDelegatedToStock = true;
            }
            return gestureConsumed;
        }

        if (downKey.kind != GboardKeyLayoutInspector.KeyKind.LETTER) {
            if (gestureConsumed) {
                return true;
            }
            gestureDelegatedToStock = true;
            return false;
        }

        if (swiping) {
            appendSwipePoint(x, y, elapsed, pointerId);
            ui.updateSwipeTrail(new ArrayList<>(swipePoints));
            return true;
        }

        if (elapsed >= longPressTimeoutMs) {
            // Preserve Gboard Long-Press Editing Shortcuts and popup accents.
            gestureDelegatedToStock = true;
            return false;
        }

        GboardKeyLayoutInspector.KeyInfo currentLetter = layout.findLetterKeyAt(x, y);
        if (currentLetter != null) {
            visitedLetterKeys.add(currentLetter);
        }

        float swipeThreshold = layout.mostCommonKeyWidth * SWIPE_DISTANCE_KEY_WIDTH_FACTOR;
        if (settings.isSwipeEnabled()
                && visitedLetterKeys.size() >= 2
                && dist > swipeThreshold) {
            swiping = true;
            if (!gestureConsumed) {
                gestureConsumed = true;
                ui.dispatchSyntheticCancel(gestureDownTimeMs);
            }
            appendSwipePoint(x, y, elapsed, pointerId);
            ui.updateSwipeTrail(new ArrayList<>(swipePoints));
            return true;
        }

        return gestureConsumed;
    }

    private boolean handleActionUp(GboardKeyLayoutInspector.LayoutSnapshot layout,
            TextEditorPort editor, float x, float y, long eventTimeMs, boolean isFinalUp) {
        if (!gestureActive || gestureDelegatedToStock || downKey == null) {
            boolean consumed = !gestureDelegatedToStock && gestureConsumed;
            if (isFinalUp) {
                resetGestureAndTrail(true);
            } else {
                resetActivePointerOnly();
            }
            return consumed;
        }

        long elapsed = Math.max(0L, eventTimeMs - pointerDownTimeMs);
        if (!gestureConsumed && elapsed >= longPressTimeoutMs) {
            resetGestureAndTrail(true);
            return false;
        }

        GboardKeyLayoutInspector.KeyInfo key = downKey;
        boolean wasSwiping = swiping;
        boolean wasConsumed = gestureConsumed;
        long cancelDownTime = gestureDownTimeMs;
        List<YandexT9ProtoModels.TouchPoint> collectedSwipe = wasSwiping
                ? new ArrayList<>(swipePoints) : null;
        boolean shiftedAtStart = swipeStartedShifted;
        int ptrId = activePointerId;

        if (wasSwiping) {
            collectedSwipe.add(new YandexT9ProtoModels.TouchPoint(
                    Math.round(x), Math.round(y), (int) Math.min(Integer.MAX_VALUE, elapsed), ptrId));
            finishPointerLifecycle(isFinalUp);
            handleSwipeFinished(collectedSwipe, shiftedAtStart, layout, editor);
            return true;
        }

        if (key.kind == GboardKeyLayoutInspector.KeyKind.LETTER) {
            finishPointerLifecycle(isFinalUp);
            if (!wasConsumed) {
                ui.dispatchSyntheticCancel(cancelDownTime);
            }
            handleLetterTap(key, x, y, eventTimeMs, layout, editor);
            return true;
        }

        if (key.kind == GboardKeyLayoutInspector.KeyKind.SPACE) {
            finishPointerLifecycle(isFinalUp);
            if (getComposingWord().isEmpty()) {
                if (!wasConsumed) {
                    return false;
                }
                editor.commitText(" ", 1);
                return true;
            }
            if (!wasConsumed) {
                ui.dispatchSyntheticCancel(cancelDownTime);
            }
            handleSpaceTap(layout, editor);
            return true;
        }

        if (key.kind == GboardKeyLayoutInspector.KeyKind.BACKSPACE) {
            finishPointerLifecycle(isFinalUp);
            boolean hasComposing = !getComposingWord().isEmpty();
            boolean validUndo = canUndoLastAutocorrection(editor);
            if (!hasComposing && !validUndo) {
                synchronized (stateLock) {
                    lastAutocorrection = null;
                }
                if (!wasConsumed) {
                    return false;
                }
                editor.deleteSurroundingText(1, 0);
                return true;
            }
            if (!wasConsumed) {
                ui.dispatchSyntheticCancel(cancelDownTime);
            }
            handleBackspaceTap(layout, editor, true);
            return true;
        }

        finishPointerLifecycle(isFinalUp);
        if (wasConsumed) {
            if (key.kind == GboardKeyLayoutInspector.KeyKind.ENTER) {
                finalizeComposingBeforeStockControlKey(editor);
                editor.commitText("\n", 1);
                return true;
            }
            if (key.kind == GboardKeyLayoutInspector.KeyKind.OTHER
                    && isPrintableControlText(key.primaryText)) {
                finalizeComposingBeforeStockControlKey(editor);
                editor.commitText(key.primaryText, 1);
                return true;
            }
            return true;
        }

        return false;
    }

    private void finishPointerLifecycle(boolean isFinalUp) {
        if (isFinalUp) {
            resetGestureAndTrail(true);
        } else {
            resetActivePointerOnly();
        }
    }

    private void resetActivePointerOnly() {
        synchronized (stateLock) {
            activePointerId = -1;
            downKey = null;
            swiping = false;
            swipeStartedShifted = false;
            swipePoints.clear();
            visitedLetterKeys.clear();
            gestureActive = true;
            gestureConsumed = true;
        }
        ui.clearSwipeTrail();
    }

    private boolean canUndoLastAutocorrection(TextEditorPort editor) {
        AutocorrectionUndo undo;
        synchronized (stateLock) {
            undo = lastAutocorrection;
        }
        if (undo == null || editor == null) {
            return false;
        }
        String expected = undo.committedWord + " ";
        CharSequence before = safeTextBeforeCursor(editor, undo.deleteLength + 4);
        return before != null && before.toString().endsWith(expected);
    }

    private static boolean isPrintableControlText(String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        if (text.codePointCount(0, text.length()) != 1) {
            return false;
        }
        int cp = text.codePointAt(0);
        if (Character.isWhitespace(cp) || Character.isISOControl(cp)) {
            return false;
        }
        return cp != 0x21E7 && cp != 0x21EA && cp != 0x232B && cp != 0x21B5 && cp != 0x23CE;
    }

    private void handleLetterTap(GboardKeyLayoutInspector.KeyInfo key, float x, float y,
            long eventTimeMs, GboardKeyLayoutInspector.LayoutSnapshot layout,
            TextEditorPort editor) {
        String rawCh = key.primaryText;
        if (rawCh == null || rawCh.isEmpty()) {
            if (key.charCode <= 0) {
                return;
            }
            rawCh = new String(Character.toChars(key.charCode));
        }

        // If user just swiped a word and starts typing a new word without space, commit previous.
        String prevSwipedToCommit = null;
        String prevWordForSwipe = "";
        synchronized (stateLock) {
            if (composingWasSwipe && composingWord.length() > 0) {
                prevSwipedToCommit = composingWord.toString();
                prevWordForSwipe = lastPrevWord;
                resetComposingStateLocked();
            }
        }
        if (prevSwipedToCommit != null) {
            editor.commitText(prevSwipedToCommit + " ", 1);
            engine.recordAcceptedWord(layout.locale, "", prevSwipedToCommit, prevWordForSwipe, true);
        }

        boolean startingNewWord;
        synchronized (stateLock) {
            startingNewWord = composingWord.length() == 0;
        }
        boolean preStartOfSentence = false;
        if (startingNewWord) {
            ContextWindow preCtx = extractContext(
                    safeTextBeforeCursor(editor, CONTEXT_LOOKBACK_CHARS), "");
            preStartOfSentence = preCtx.startOfSentence;
        }

        String typedNow;
        List<YandexT9ProtoModels.TouchPoint> tapPointsSnapshot;
        String pkgName;
        int capMode;
        synchronized (stateLock) {
            boolean layoutShifted = layout.shifted || key.uppercase;
            boolean fieldCapChars = activeEditorField != null && activeEditorField.isCapCharacters();
            boolean fieldCapWords = activeEditorField != null && activeEditorField.isCapWords();
            boolean effectiveUppercase;

            if (!layoutShifted) {
                userSingleShift = false;
                userCapsLock = false;
                shiftConsumedWhileLayoutShifted = false;
                effectiveUppercase = fieldCapChars;
            } else if (userCapsLock || fieldCapChars) {
                effectiveUppercase = true;
            } else if (userSingleShift) {
                effectiveUppercase = true;
                userSingleShift = false;
                shiftConsumedWhileLayoutShifted = true;
            } else if (composingWord.length() == 0) {
                if (!shiftConsumedWhileLayoutShifted || preStartOfSentence || fieldCapWords) {
                    effectiveUppercase = true;
                    shiftConsumedWhileLayoutShifted = true;
                } else {
                    effectiveUppercase = false;
                }
            } else {
                // Single-shot shift (or auto-shift) already capitalized letter #1; lowercase 2nd+.
                effectiveUppercase = false;
            }

            String ch = resolveCasedLetter(rawCh, key.charCode, effectiveUppercase);

            if (composingWord.length() == 0) {
                composingStartTimeMs = eventTimeMs;
                composingTapPoints.clear();
                suppressAutocorrectForCurrentWord = false;
            }
            lastAutocorrection = null;
            pendingNeuroOriginal = null;
            pendingNeuroCorrected = null;
            composingWord.append(ch);
            int relMs = (int) Math.max(0L, Math.min(Integer.MAX_VALUE,
                    eventTimeMs - composingStartTimeMs));
            composingTapPoints.add(new YandexT9ProtoModels.TouchPoint(
                    Math.round(x), Math.round(y), relMs, 0));
            typedNow = composingWord.toString();
            tapPointsSnapshot = new ArrayList<>(composingTapPoints);
            pkgName = activeEditorField != null ? activeEditorField.packageName : "";
            capMode = computeCapMode(typedNow, userCapsLock || fieldCapChars);
            lastComposingEditMonotonicMs = monotonicClock.nowMs();
        }

        editor.setComposingText(typedNow, 1);

        ContextWindow ctx = extractContext(
                safeTextBeforeCursor(editor, CONTEXT_LOOKBACK_CHARS), typedNow);
        YandexT9ProtoModels.SuggestionsResult result = safeQuerySuggestions(
                layout.locale, typedNow, tapPointsSnapshot, ctx.prevWords,
                ctx.startOfSentence, ctx.fullContext, pkgName, false, capMode);

        boolean willAutocorrect;
        synchronized (stateLock) {
            lastResult = result;
            lastPrevWord = ctx.lastPrevWord();
            willAutocorrect = settings.isAutocorrectEnabled()
                    && !suppressAutocorrectForCurrentWord
                    && result.willAutocorrect
                    && !result.suggestions.isEmpty();
        }
        if (result.suggestions.isEmpty()) {
            ui.hideBar();
        } else {
            ui.showCandidates(result.suggestions, willAutocorrect, null, null);
        }
    }

    private void handleSwipeFinished(List<YandexT9ProtoModels.TouchPoint> points,
            boolean shiftedAtStart, GboardKeyLayoutInspector.LayoutSnapshot layout,
            TextEditorPort editor) {
        if (points == null || points.size() < 2) {
            return;
        }

        // If user had a previous composing word, commit it with a trailing space first.
        String prevComposing = null;
        boolean prevWasSwipe = false;
        String prevWord = "";
        synchronized (stateLock) {
            if (composingWord.length() > 0) {
                prevComposing = composingWord.toString();
                prevWasSwipe = composingWasSwipe;
                prevWord = lastPrevWord;
                resetComposingStateLocked();
            }
            lastAutocorrection = null;
            pendingNeuroOriginal = null;
            pendingNeuroCorrected = null;
        }
        if (prevComposing != null) {
            editor.commitText(prevComposing + " ", 1);
            engine.recordAcceptedWord(layout.locale, prevComposing, prevComposing, prevWord, prevWasSwipe);
        }

        CharSequence beforeCursor = safeTextBeforeCursor(editor, CONTEXT_LOOKBACK_CHARS);
        ContextWindow ctx = extractContext(beforeCursor, "");
        String pkgName = activeEditorField != null ? activeEditorField.packageName : "";

        int swipeCapMode;
        synchronized (stateLock) {
            boolean fieldCapChars = activeEditorField != null && activeEditorField.isCapCharacters();
            boolean fieldCapWords = activeEditorField != null && activeEditorField.isCapWords();
            if (!shiftedAtStart) {
                swipeCapMode = fieldCapChars ? CAP_MODE_ALL_CAPS : CAP_MODE_LOWER;
            } else if (userCapsLock || fieldCapChars) {
                swipeCapMode = CAP_MODE_ALL_CAPS;
            } else if (userSingleShift || !shiftConsumedWhileLayoutShifted
                    || ctx.startOfSentence || fieldCapWords) {
                swipeCapMode = CAP_MODE_FIRST_UPPER;
                userSingleShift = false;
                shiftConsumedWhileLayoutShifted = true;
            } else {
                swipeCapMode = CAP_MODE_LOWER;
            }
        }

        YandexT9ProtoModels.SuggestionsResult result = safeQuerySuggestions(
                layout.locale, "", points, ctx.prevWords,
                ctx.startOfSentence, ctx.fullContext, pkgName, true, swipeCapMode);

        if (result.suggestions.isEmpty()) {
            ui.hideBar();
            return;
        }

        String topWord = result.suggestions.get(0).text;
        if (topWord == null || topWord.isEmpty()) {
            return;
        }
        if (swipeCapMode == CAP_MODE_ALL_CAPS) {
            topWord = topWord.toUpperCase(java.util.Locale.ROOT);
        } else if (swipeCapMode == CAP_MODE_FIRST_UPPER) {
            topWord = capitalizeFirstCodePoint(topWord);
        }

        synchronized (stateLock) {
            lastComposingEditMonotonicMs = monotonicClock.nowMs();
        }
        editor.beginBatchEdit();
        try {
            if (needsLeadingSpaceBeforeWord(beforeCursor)) {
                editor.commitText(" ", 1);
            }
            editor.setComposingText(topWord, 1);
        } finally {
            editor.endBatchEdit();
        }

        synchronized (stateLock) {
            composingWord.setLength(0);
            composingWord.append(topWord);
            composingTapPoints.clear();
            composingWasSwipe = true;
            suppressAutocorrectForCurrentWord = false;
            lastResult = result;
            lastPrevWord = ctx.lastPrevWord();
            lastComposingEditMonotonicMs = monotonicClock.nowMs();
        }

        ui.showCandidates(result.suggestions, false, null, null);
    }

    private void handleSpaceTap(GboardKeyLayoutInspector.LayoutSnapshot layout,
            TextEditorPort editor) {
        String raw;
        boolean wasSwipe;
        String prevWord;
        String committed;
        boolean autoApplied;
        String pkgName;

        synchronized (stateLock) {
            raw = composingWord.toString();
            wasSwipe = composingWasSwipe;
            prevWord = lastPrevWord;
            pkgName = activeEditorField != null ? activeEditorField.packageName : "";

            boolean shouldAutocorrect = !wasSwipe
                    && !suppressAutocorrectForCurrentWord
                    && settings.isAutocorrectEnabled()
                    && lastResult != null
                    && lastResult.willAutocorrect
                    && !lastResult.suggestions.isEmpty()
                    && lastResult.suggestions.get(0).text != null
                    && !lastResult.suggestions.get(0).text.isEmpty();

            String candidate0 = shouldAutocorrect ? lastResult.suggestions.get(0).text : raw;
            autoApplied = shouldAutocorrect && !raw.equals(candidate0);
            committed = autoApplied ? candidate0 : raw;

            resetComposingStateLocked();
            if (autoApplied) {
                lastAutocorrection = new AutocorrectionUndo(raw, committed, committed.length() + 1);
            } else {
                lastAutocorrection = null;
            }
        }

        editor.commitText(committed + " ", 1);
        engine.recordAcceptedWord(layout.locale, raw, committed, prevWord, wasSwipe);

        refreshNextWordPredictions(layout.locale, pkgName, editor);
        maybeRequestNeurocorrect(editor);
    }

    private void handleBackspaceTap(GboardKeyLayoutInspector.LayoutSnapshot layout,
            TextEditorPort editor, boolean deleteCharFallbackIfEmpty) {
        AutocorrectionUndo undo;
        synchronized (stateLock) {
            undo = lastAutocorrection;
        }

        if (undo != null) {
            CharSequence before = safeTextBeforeCursor(editor, undo.deleteLength + 4);
            String expected = undo.committedWord + " ";
            if (before != null && before.toString().endsWith(expected)) {
                editor.beginBatchEdit();
                try {
                    editor.deleteSurroundingText(undo.deleteLength, 0);
                    editor.setComposingText(undo.rawWord, 1);
                } finally {
                    editor.endBatchEdit();
                }

                String pkgName;
                int capMode;
                synchronized (stateLock) {
                    lastAutocorrection = null;
                    composingWord.setLength(0);
                    composingWord.append(undo.rawWord);
                    composingTapPoints.clear();
                    composingWasSwipe = false;
                    suppressAutocorrectForCurrentWord = true;
                    pkgName = activeEditorField != null ? activeEditorField.packageName : "";
                    capMode = computeCapMode(undo.rawWord, userCapsLock);
                    lastComposingEditMonotonicMs = monotonicClock.nowMs();
                }

                ContextWindow ctx = extractContext(
                        safeTextBeforeCursor(editor, CONTEXT_LOOKBACK_CHARS), undo.rawWord);
                YandexT9ProtoModels.SuggestionsResult result = safeQuerySuggestions(
                        layout.locale, undo.rawWord,
                        Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                        ctx.prevWords, ctx.startOfSentence, ctx.fullContext, pkgName, false,
                        capMode);
                synchronized (stateLock) {
                    lastResult = result;
                    lastPrevWord = ctx.lastPrevWord();
                }
                if (result.suggestions.isEmpty()) {
                    ui.hideBar();
                } else {
                    ui.showCandidates(result.suggestions, false, null, null);
                }
                return;
            }
            boolean hasComposing;
            synchronized (stateLock) {
                lastAutocorrection = null;
                hasComposing = composingWord.length() > 0;
            }
            if (!hasComposing) {
                if (deleteCharFallbackIfEmpty) {
                    editor.deleteSurroundingText(1, 0);
                }
                return;
            }
        }

        boolean wasSwipe;
        String remaining;
        List<YandexT9ProtoModels.TouchPoint> tapPointsSnapshot;
        String pkgName;
        synchronized (stateLock) {
            wasSwipe = composingWasSwipe;
            pkgName = activeEditorField != null ? activeEditorField.packageName : "";
            if (wasSwipe) {
                resetComposingStateLocked();
                remaining = "";
                tapPointsSnapshot = Collections.emptyList();
            } else if (composingWord.length() > 0) {
                int lastCpStart = composingWord.offsetByCodePoints(composingWord.length(), -1);
                composingWord.delete(lastCpStart, composingWord.length());
                if (!composingTapPoints.isEmpty()) {
                    composingTapPoints.remove(composingTapPoints.size() - 1);
                }
                remaining = composingWord.toString();
                tapPointsSnapshot = new ArrayList<>(composingTapPoints);
            } else {
                remaining = "";
                tapPointsSnapshot = Collections.emptyList();
            }
        }

        if (remaining.isEmpty()) {
            editor.setComposingText("", 1);
            editor.finishComposingText();
            refreshNextWordPredictions(layout.locale, pkgName, editor);
        } else {
            int capMode;
            synchronized (stateLock) {
                capMode = computeCapMode(remaining, userCapsLock);
                lastComposingEditMonotonicMs = monotonicClock.nowMs();
            }
            editor.setComposingText(remaining, 1);
            ContextWindow ctx = extractContext(
                    safeTextBeforeCursor(editor, CONTEXT_LOOKBACK_CHARS), remaining);
            YandexT9ProtoModels.SuggestionsResult result = safeQuerySuggestions(
                    layout.locale, remaining, tapPointsSnapshot,
                    ctx.prevWords, ctx.startOfSentence, ctx.fullContext, pkgName, false, capMode);
            boolean willAutocorrect;
            synchronized (stateLock) {
                lastResult = result;
                lastPrevWord = ctx.lastPrevWord();
                willAutocorrect = settings.isAutocorrectEnabled()
                        && !suppressAutocorrectForCurrentWord
                        && result.willAutocorrect
                        && !result.suggestions.isEmpty();
            }
            if (result.suggestions.isEmpty()) {
                ui.hideBar();
            } else {
                ui.showCandidates(result.suggestions, willAutocorrect, null, null);
            }
        }
    }

    private void finalizeComposingBeforeStockControlKey(TextEditorPort editor) {
        String pending;
        synchronized (stateLock) {
            pending = composingWord.toString();
            resetComposingStateLocked();
            lastAutocorrection = null;
        }
        if (!pending.isEmpty() && editor != null) {
            editor.finishComposingText();
        }
    }

    private void refreshNextWordPredictions(String locale, String pkgName, TextEditorPort editor) {
        ContextWindow ctx = extractContext(
                safeTextBeforeCursor(editor, CONTEXT_LOOKBACK_CHARS), "");
        int nextCapMode;
        synchronized (stateLock) {
            boolean fieldCapChars = activeEditorField != null && activeEditorField.isCapCharacters();
            if (userCapsLock || fieldCapChars) {
                nextCapMode = CAP_MODE_ALL_CAPS;
            } else if (ctx.startOfSentence) {
                nextCapMode = CAP_MODE_FIRST_UPPER;
            } else {
                nextCapMode = CAP_MODE_LOWER;
            }
        }
        YandexT9ProtoModels.SuggestionsResult nextResult = safeQuerySuggestions(
                locale, "", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                ctx.prevWords, ctx.startOfSentence, ctx.fullContext, pkgName, false, nextCapMode);

        String neuroOrig;
        String neuroCorr;
        synchronized (stateLock) {
            lastResult = nextResult;
            lastPrevWord = ctx.lastPrevWord();
            neuroOrig = pendingNeuroOriginal;
            neuroCorr = pendingNeuroCorrected;
        }
        if (nextResult.suggestions.isEmpty()
                && (neuroCorr == null || neuroCorr.isEmpty())) {
            ui.hideBar();
        } else {
            ui.showCandidates(nextResult.suggestions, false, neuroOrig, neuroCorr);
        }
    }

    private void maybeRequestNeurocorrect(TextEditorPort editor) {
        if (neurocorrect == null || !settings.isNeurocorrectEnabled() || !neurocorrect.isAvailable()) {
            return;
        }
        CharSequence before = safeTextBeforeCursor(editor, CONTEXT_LOOKBACK_CHARS);
        String sentence = extractSentenceForNeurocorrect(before);
        if (sentence == null) {
            return;
        }

        final long expectedGen;
        synchronized (stateLock) {
            if (sentence.equals(lastNeuroRequestedSentence)) {
                return;
            }
            lastNeuroRequestedSentence = sentence;
            expectedGen = sessionGeneration;
        }

        neurocorrect.requestCorrectionAsync(sentence, (original, corrected, confidence) -> {
            if (original == null || corrected == null || corrected.isEmpty()
                    || original.equals(corrected)) {
                return;
            }
            List<YandexT9ProtoModels.SuggestionItem> currentSuggestions;
            boolean currentWillAutocorrect;
            synchronized (stateLock) {
                if (sessionGeneration != expectedGen) {
                    return;
                }
                pendingNeuroOriginal = original;
                pendingNeuroCorrected = corrected;
                currentSuggestions = lastResult != null
                        ? lastResult.suggestions
                        : Collections.<YandexT9ProtoModels.SuggestionItem>emptyList();
                currentWillAutocorrect = composingWord.length() > 0
                        && settings.isAutocorrectEnabled()
                        && !suppressAutocorrectForCurrentWord
                        && lastResult != null
                        && lastResult.willAutocorrect;
            }
            ui.showCandidates(currentSuggestions, currentWillAutocorrect, original, corrected);
        });
    }

    private void syncLayoutIfNeeded(GboardKeyLayoutInspector.LayoutSnapshot layout) {
        synchronized (stateLock) {
            activeLocale = layout.locale;
            if (layout.keysHash == lastSyncedLayoutHash
                    && layout.layoutId.equals(lastSyncedLayoutId)) {
                return;
            }
            lastSyncedLayoutHash = layout.keysHash;
            lastSyncedLayoutId = layout.layoutId;
        }
        engine.updateKeyboardLayout(
                layout.locale,
                layout.layoutId,
                layout.width,
                layout.height,
                layout.mostCommonKeyWidth,
                layout.mostCommonKeyHeight,
                layout.protoKeyRects);
    }

    private YandexT9ProtoModels.SuggestionsResult safeQuerySuggestions(
            String locale, String typedInput, List<YandexT9ProtoModels.TouchPoint> points,
            List<String> prevWords, boolean startOfSentence, String fullContext,
            String packageName, boolean isSwipe, int capitalizationMode) {
        if (engine == null) {
            return YandexT9ProtoModels.SuggestionsResult.empty();
        }
        boolean autocorrectEnabled = settings.isAutocorrectEnabled()
                && !suppressAutocorrectForCurrentWord;
        YandexT9ProtoModels.SuggestionsResult res = engine.querySuggestions(
                locale, typedInput, points, prevWords, startOfSentence,
                fullContext, packageName, isSwipe, capitalizationMode, autocorrectEnabled);
        return res != null ? res : YandexT9ProtoModels.SuggestionsResult.empty();
    }

    private void appendSwipePoint(float x, float y, long elapsedMs, int pointerId) {
        if (swipePoints.size() >= MAX_SWIPE_POINTS) {
            return;
        }
        int rx = Math.round(x);
        int ry = Math.round(y);
        if (!swipePoints.isEmpty()) {
            YandexT9ProtoModels.TouchPoint prev = swipePoints.get(swipePoints.size() - 1);
            int ddx = rx - prev.x;
            int ddy = ry - prev.y;
            if ((ddx * ddx) + (ddy * ddy) < 4) {
                return;
            }
        }
        swipePoints.add(new YandexT9ProtoModels.TouchPoint(
                rx, ry, (int) Math.min(Integer.MAX_VALUE, elapsedMs), pointerId));
    }

    private void resetGestureAndTrail(boolean clearLayoutCache) {
        synchronized (stateLock) {
            resetGestureStateLocked(clearLayoutCache);
        }
        ui.clearSwipeTrail();
    }

    private void resetGestureStateLocked(boolean clearLayoutCache) {
        gestureActive = false;
        activePointerId = -1;
        downKey = null;
        gestureDelegatedToStock = false;
        gestureConsumed = false;
        swiping = false;
        swipeStartedShifted = false;
        swipePoints.clear();
        visitedLetterKeys.clear();
        if (clearLayoutCache) {
            cachedGestureLayout = null;
        }
    }

    private void resetShiftStateLocked() {
        userSingleShift = false;
        userCapsLock = false;
        shiftConsumedWhileLayoutShifted = false;
        lastShiftTapTimeMs = 0L;
    }

    private void resetComposingStateLocked() {
        composingWord.setLength(0);
        composingTapPoints.clear();
        composingWasSwipe = false;
        suppressAutocorrectForCurrentWord = false;
        lastComposingEditMonotonicMs = 0L;
        lastResult = YandexT9ProtoModels.SuggestionsResult.empty();
        pendingNeuroOriginal = null;
        pendingNeuroCorrected = null;
    }

    private static boolean isStaleComposingPrefix(String beforeStr, String currentComposing) {
        if (beforeStr == null || beforeStr.isEmpty()
                || currentComposing == null || currentComposing.length() <= 1) {
            return false;
        }
        if (beforeStr.length() < currentComposing.length()
                && currentComposing.startsWith(beforeStr)) {
            return true;
        }
        int tailStart = beforeStr.length();
        while (tailStart > 0) {
            int cp = beforeStr.codePointBefore(tailStart);
            if (!Character.isLetterOrDigit(cp) && cp != '\'' && cp != '-') {
                break;
            }
            tailStart -= Character.charCount(cp);
        }
        if (tailStart < beforeStr.length()) {
            String trailingToken = beforeStr.substring(tailStart);
            return !trailingToken.isEmpty()
                    && trailingToken.length() < currentComposing.length()
                    && currentComposing.startsWith(trailingToken);
        }
        return false;
    }

    private static String resolveCasedLetter(String rawCh, int lowerCharCode, boolean uppercase) {
        if (uppercase) {
            int cp = rawCh.codePointAt(0);
            if (Character.isUpperCase(cp)) {
                return rawCh;
            }
            return new String(Character.toChars(Character.toUpperCase(cp)));
        }
        if (lowerCharCode > 0) {
            return new String(Character.toChars(Character.toLowerCase(lowerCharCode)));
        }
        int cp = rawCh.codePointAt(0);
        return new String(Character.toChars(Character.toLowerCase(cp)));
    }

    static int computeCapMode(String word, boolean capsLockActive) {
        if (capsLockActive) {
            return CAP_MODE_ALL_CAPS;
        }
        if (word == null || word.isEmpty()) {
            return CAP_MODE_LOWER;
        }
        int letterCount = 0;
        int upperCount = 0;
        boolean firstLetterUpper = false;
        for (int i = 0; i < word.length(); ) {
            int cp = word.codePointAt(i);
            if (Character.isLetter(cp)) {
                boolean upper = Character.isUpperCase(cp);
                if (letterCount == 0) {
                    firstLetterUpper = upper;
                }
                letterCount++;
                if (upper) {
                    upperCount++;
                }
            }
            i += Character.charCount(cp);
        }
        if (letterCount >= 2 && upperCount == letterCount) {
            return CAP_MODE_ALL_CAPS;
        }
        if (firstLetterUpper) {
            return CAP_MODE_FIRST_UPPER;
        }
        return CAP_MODE_LOWER;
    }

    private static String describeEditorField(EditorFieldInfo field) {
        if (field == null) {
            return "null_editor";
        }
        return field.packageName + " inputType=0x" + Integer.toHexString(field.inputType);
    }

    private void clearPendingNeuro() {
        synchronized (stateLock) {
            pendingNeuroOriginal = null;
            pendingNeuroCorrected = null;
        }
    }

    private static CharSequence safeTextBeforeCursor(TextEditorPort editor, int maxChars) {
        if (editor == null || maxChars <= 0) {
            return "";
        }
        try {
            CharSequence seq = editor.getTextBeforeCursor(maxChars);
            return seq != null ? seq : "";
        } catch (Throwable t) {
            YandexT9Diagnostics.recordError("editor.getTextBeforeCursor", t);
            return "";
        }
    }

    static ContextWindow extractContext(CharSequence textBeforeCursor, String activeComposingWord) {
        String full = textBeforeCursor != null ? textBeforeCursor.toString() : "";
        String prefix = full;
        if (activeComposingWord != null && !activeComposingWord.isEmpty()
                && full.endsWith(activeComposingWord)) {
            prefix = full.substring(0, full.length() - activeComposingWord.length());
        }

        String trimmedEnd = rtrim(prefix);
        boolean startOfSentence = trimmedEnd.isEmpty();
        if (!startOfSentence) {
            char last = trimmedEnd.charAt(trimmedEnd.length() - 1);
            startOfSentence = (last == '.' || last == '!' || last == '?'
                    || last == '\n' || last == '\u2026');
        }

        List<String> prevWords = new ArrayList<>(3);
        if (!startOfSentence) {
            int sentenceStart = findSentenceBoundary(prefix);
            String sentencePart = prefix.substring(sentenceStart).trim();
            if (!sentencePart.isEmpty()) {
                String[] rawTokens = sentencePart.split("\\s+");
                int startIdx = Math.max(0, rawTokens.length - 3);
                for (int i = startIdx; i < rawTokens.length; i++) {
                    String cleaned = stripOuterPunctuation(rawTokens[i]);
                    if (!cleaned.isEmpty()) {
                        prevWords.add(cleaned);
                    }
                }
            }
        }
        return new ContextWindow(prefix, Collections.unmodifiableList(prevWords), startOfSentence);
    }

    static String extractSentenceForNeurocorrect(CharSequence textBeforeCursor) {
        if (textBeforeCursor == null || textBeforeCursor.length() == 0) {
            return null;
        }
        String text = textBeforeCursor.toString();
        int boundary = findSentenceBoundary(text);
        String candidate = text.substring(boundary).trim();
        if (candidate.length() < MIN_NEURO_CHARS || candidate.length() > MAX_NEURO_CHARS) {
            return null;
        }
        String[] words = candidate.split("\\s+");
        if (words.length < MIN_NEURO_WORDS) {
            return null;
        }
        return candidate;
    }

    static boolean needsLeadingSpaceBeforeWord(CharSequence textBeforeCursor) {
        if (textBeforeCursor == null || textBeforeCursor.length() == 0) {
            return false;
        }
        char last = textBeforeCursor.charAt(textBeforeCursor.length() - 1);
        if (Character.isWhitespace(last)) {
            return false;
        }
        return last != '(' && last != '[' && last != '{' && last != '"'
                && last != '\'' && last != '\u00ab' && last != '/' && last != '\n';
    }

    private static int findSentenceBoundary(String text) {
        for (int i = text.length() - 1; i >= 0; i--) {
            char c = text.charAt(i);
            if (c == '\n' || c == '.' || c == '!' || c == '?' || c == '\u2026') {
                return i + 1;
            }
        }
        return 0;
    }

    private static String stripOuterPunctuation(String token) {
        int start = 0;
        int end = token.length();
        while (start < end && !Character.isLetterOrDigit(token.codePointAt(start))) {
            start += Character.charCount(token.codePointAt(start));
        }
        while (end > start) {
            int cp = token.codePointBefore(end);
            if (Character.isLetterOrDigit(cp)) {
                break;
            }
            end -= Character.charCount(cp);
        }
        return token.substring(start, end);
    }

    private static String rtrim(String s) {
        int end = s.length();
        while (end > 0 && Character.isWhitespace(s.charAt(end - 1))) {
            end--;
        }
        return s.substring(0, end);
    }

    private static String capitalizeFirstCodePoint(String word) {
        if (word == null || word.isEmpty()) {
            return word;
        }
        int cp = word.codePointAt(0);
        if (Character.isUpperCase(cp)) {
            return word;
        }
        int upper = Character.toTitleCase(cp);
        return new String(Character.toChars(upper)) + word.substring(Character.charCount(cp));
    }

    // ---- Android Runtime Adapters (only invoked on device, never during JVM unit tests) ----

    public static EnginePort wrapEngine(YandexT9Engine engine) {
        return new EnginePort() {
            @Override
            public boolean ensureLoadedForLocale(String locale) {
                return engine != null && engine.ensureLoadedForLocale(locale);
            }

            @Override
            public boolean isNativeLoaded() {
                return YandexNativeLibraryLoader.isT9Loaded();
            }

            @Override
            public void updateKeyboardLayout(String locale, String layoutId, int width, int height,
                    int mostCommonKeyWidth, int mostCommonKeyHeight,
                    List<YandexT9ProtoModels.KeyRect> keys) {
                if (engine != null) {
                    engine.updateKeyboardLayout(locale, layoutId, width, height,
                            mostCommonKeyWidth, mostCommonKeyHeight, keys);
                }
            }

            @Override
            public YandexT9ProtoModels.SuggestionsResult querySuggestions(String locale,
                    String typedInput, List<YandexT9ProtoModels.TouchPoint> points,
                    List<String> prevWords, boolean startOfSentence, String fullContext,
                    String packageName, boolean isSwipe,
                    int capitalizationMode, boolean autocorrectEnabled) {
                if (engine == null) {
                    return YandexT9ProtoModels.SuggestionsResult.empty();
                }
                return engine.querySuggestions(locale, typedInput, points, prevWords,
                        startOfSentence, fullContext, packageName, isSwipe,
                        capitalizationMode, autocorrectEnabled);
            }

            @Override
            public void recordAcceptedWord(String locale, String typedWord, String acceptedWord,
                    String prevWord, boolean isSwipe) {
                if (engine != null) {
                    engine.recordAcceptedWord(locale, typedWord, acceptedWord, prevWord, isSwipe);
                }
            }

            @Override
            public void savePersonalDictionariesAsync() {
                if (engine != null) {
                    engine.savePersonalDictionariesAsync();
                }
            }
        };
    }

    public static NeurocorrectPort wrapNeurocorrect(YandexNeurocorrectEngine neuro) {
        return new NeurocorrectPort() {
            @Override
            public boolean isAvailable() {
                return neuro != null && neuro.isAvailable();
            }

            @Override
            public void requestCorrectionAsync(String sentence,
                    YandexNeurocorrectEngine.Callback callback) {
                if (neuro != null) {
                    neuro.requestCorrectionAsync(sentence, callback);
                }
            }
        };
    }

    public static SettingsPort wrapSettings(Context context) {
        Context appContext = context != null && context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        return new SettingsPort() {
            @Override
            public boolean isEnabled() {
                return YandexT9Settings.isEnabled(appContext);
            }

            @Override
            public boolean isAutocorrectEnabled() {
                return YandexT9Settings.isAutocorrectEnabled(appContext);
            }

            @Override
            public boolean isSwipeEnabled() {
                return YandexT9Settings.isSwipeEnabled(appContext);
            }

            @Override
            public boolean isMultiAutoccEnabled() {
                return YandexT9Settings.isMultiAutoccEnabled(appContext);
            }

            @Override
            public boolean isNeurocorrectEnabled() {
                return YandexT9Settings.isNeurocorrectEnabled(appContext);
            }

            @Override
            public boolean isCoreEngineReady() {
                return appContext != null
                        && YandexT9AssetManager.getInstance(appContext).isCoreEngineReady();
            }

            @Override
            public boolean isLanguageDownloaded(String locale) {
                return appContext != null
                        && YandexT9AssetManager.getInstance(appContext).isLanguageDownloaded(locale);
            }

            @Override
            public boolean isSetupBannerDismissed() {
                return YandexT9Settings.isSetupBannerDismissed(appContext);
            }

            @Override
            public void dismissSetupBanner() {
                YandexT9Settings.setSetupBannerDismissed(appContext, true);
            }
        };
    }

    public static TextEditorPort wrapInputConnection(InputConnection ic) {
        if (ic == null) {
            return null;
        }
        return new TextEditorPort() {
            @Override
            public CharSequence getTextBeforeCursor(int n) {
                return ic.getTextBeforeCursor(n, 0);
            }

            @Override
            public boolean setComposingText(CharSequence text, int newCursorPosition) {
                return ic.setComposingText(text, newCursorPosition);
            }

            @Override
            public boolean commitText(CharSequence text, int newCursorPosition) {
                return ic.commitText(text, newCursorPosition);
            }

            @Override
            public boolean finishComposingText() {
                return ic.finishComposingText();
            }

            @Override
            public boolean deleteSurroundingText(int beforeLength, int afterLength) {
                return ic.deleteSurroundingText(beforeLength, afterLength);
            }

            @Override
            public void beginBatchEdit() {
                ic.beginBatchEdit();
            }

            @Override
            public void endBatchEdit() {
                ic.endBatchEdit();
            }
        };
    }

    public boolean dispatchAndroidMotionEvent(View softKeyboardView, MotionEvent event,
            InputConnection ic, Context context) {
        if (softKeyboardView == null || event == null || ic == null
                || event.getPointerCount() <= 0) {
            return false;
        }
        if (dispatchingSyntheticCancel) {
            return false;
        }
        int actionMasked = event.getActionMasked();
        int actionIndex = event.getActionIndex();
        int pointerId;
        float x;
        float y;
        if (actionMasked == MotionEvent.ACTION_POINTER_DOWN
                || actionMasked == MotionEvent.ACTION_POINTER_UP) {
            pointerId = event.getPointerId(actionIndex);
            x = event.getX(actionIndex);
            y = event.getY(actionIndex);
        } else if (actionMasked == MotionEvent.ACTION_MOVE && activePointerId >= 0) {
            int activeIdx = event.findPointerIndex(activePointerId);
            if (activeIdx < 0) {
                activeIdx = 0;
            }
            pointerId = event.getPointerId(activeIdx);
            x = event.getX(activeIdx);
            y = event.getY(activeIdx);
        } else {
            pointerId = event.getPointerId(0);
            x = event.getX(0);
            y = event.getY(0);
        }

        int viewIdentity = System.identityHashCode(softKeyboardView);
        int viewWidth = softKeyboardView.getWidth();
        int viewHeight = softKeyboardView.getHeight();
        GboardKeyLayoutInspector.LayoutSnapshot layout;
        if (actionMasked == MotionEvent.ACTION_DOWN
                || actionMasked == MotionEvent.ACTION_POINTER_DOWN
                || cachedGestureLayout == null
                || cachedLayoutViewIdHash != viewIdentity
                || cachedLayoutWidth != viewWidth
                || cachedLayoutHeight != viewHeight) {
            layout = GboardKeyLayoutInspector.inspect(softKeyboardView, context);
            cachedGestureLayout = layout;
            cachedLayoutViewIdHash = viewIdentity;
            cachedLayoutWidth = viewWidth;
            cachedLayoutHeight = viewHeight;
        } else {
            layout = cachedGestureLayout;
        }
        if (layout == null) {
            if (actionMasked == MotionEvent.ACTION_DOWN) {
                YandexT9Diagnostics.recordBypass(
                        YandexT9Diagnostics.BYPASS_NO_LAYOUT, "inspect_returned_null");
                resetGestureAndTrail(true);
            }
            return false;
        }
        return onTouchEventInternal(layout, wrapInputConnection(ic), actionMasked, pointerId,
                x, y, event.getDownTime(), event.getEventTime());
    }
}
