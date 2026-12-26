package dev.jason.gboardpatches.extension.yandext9.ui;

import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.BlendModeColorFilter;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.DrawableWrapper;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import dev.jason.gboardpatches.extension.yandext9.diagnostics.YandexT9Diagnostics;
import dev.jason.gboardpatches.extension.yandext9.engine.YandexT9ProtoModels;

/**
 * Native Gboard 18.8.3 docked candidate strip, Proofread/Neurocorrect strip, first-run setup
 * banner, and tapered swipe trail overlay rendered inside Gboard's {@code InputView}
 * {@link FrameLayout}.
 */
public final class YandexT9CandidateBarView {
    private static final String TAG = "YandexT9CandidateBar";
    public static final String BAR_TAG = "gboard-patches-yandex-t9-bar";
    public static final String SWIPE_TRAIL_TAG = "gboard-patches-yandex-t9-swipe-trail";

    private static final String HEADER_HOLDER_RES_NAME = "keyboard_header_view_holder";

    private static final int DEFAULT_BAR_HEIGHT_DP = 44;
    private static final int MIN_BAR_HEIGHT_DP = 36;
    private static final int MAX_BAR_HEIGHT_DP = 60;
    private static final int MIN_BAR_WIDTH_DP = 120;
    private static final int MIN_BODY_SOFT_KEYBOARD_HEIGHT_DP = 88;
    private static final int PILL_HEIGHT_DP = 32;
    private static final int PILL_RADIUS_DP = 16;
    private static final int FLAT_RIPPLE_RADIUS_DP = 8;

    private static final int MAX_TRAIL_POINTS = 28;
    private static final int TRAIL_WINDOW_MS = 260;
    private static final long TRAIL_FADE_OUT_MS = 140L;
    private static final int TRAIL_MAX_ALPHA = 0xD8;

    private static final Typeface TYPEFACE_MEDIUM =
            Typeface.create("sans-serif-medium", Typeface.NORMAL);
    private static final Typeface TYPEFACE_REGULAR =
            Typeface.create("sans-serif", Typeface.NORMAL);

    private static volatile int cachedHeaderHolderId = View.NO_ID;
    private static volatile ThemeTokensCache cachedThemeTokens;
    private static volatile int lastSampledTrailColor = 0;

    private YandexT9CandidateBarView() {
    }

    public interface Listener {
        void onCandidateClicked(int index, String text);

        void onNeurocorrectClicked(String originalSentence, String correctedSentence);

        void onNeurocorrectDismissed();

        void onSetupDownloadClicked();

        void onSetupBannerDismissed();
    }

    public static Placement resolvePlacement(View inputView, View activeSoftKeyboardView) {
        if (!(inputView instanceof FrameLayout)) {
            YandexT9Diagnostics.recordBypass(
                    YandexT9Diagnostics.BYPASS_BAR_PLACEMENT_NULL,
                    inputView == null ? "inputView=null"
                            : ("inputView=" + inputView.getClass().getSimpleName()));
            return null;
        }
        FrameLayout host = (FrameLayout) inputView;
        if (host.getWidth() <= 0 || host.getHeight() <= 0 || !host.isAttachedToWindow()) {
            YandexT9Diagnostics.recordBypass(
                    YandexT9Diagnostics.BYPASS_BAR_PLACEMENT_NULL,
                    "host=" + host.getWidth() + "x" + host.getHeight()
                            + " attached=" + host.isAttachedToWindow());
            return null;
        }

        Context context = host.getContext();
        int[] hostLoc = new int[2];
        host.getLocationOnScreen(hostLoc);

        View bodySoftKeyboard = resolveBodySoftKeyboardView(host, context, activeSoftKeyboardView);
        View headerHolder = findHeaderHolder(host);
        if (headerHolder != null) {
            return buildHeaderPlacement(host, hostLoc, headerHolder, bodySoftKeyboard);
        }

        // Fallback 1: align directly above keyboard body SoftKeyboardView.
        if (bodySoftKeyboard != null) {
            Placement bodyPlacement = buildBodyFallbackPlacement(host, hostLoc, bodySoftKeyboard);
            if (bodyPlacement != null) {
                return bodyPlacement;
            }
        }

        // Fallback 2: panel top heuristics (flush, 0dp offset).
        int keyboardTop = findKeyboardPanelTop(
                host, host, hostLoc[1], Integer.MAX_VALUE, 0);
        if (keyboardTop == Integer.MAX_VALUE) {
            keyboardTop = findKeyboardPanelTopRelaxed(
                    host, host, hostLoc[1], Integer.MAX_VALUE, 0);
        }
        if (keyboardTop != Integer.MAX_VALUE) {
            int barHeight = dp(context, DEFAULT_BAR_HEIGHT_DP);
            int topMargin = Math.max(0, keyboardTop - hostLoc[1]);
            int width = Math.max(dp(context, MIN_BAR_WIDTH_DP), host.getWidth());
            return new Placement(host, null, bodySoftKeyboard, 0, topMargin, width, barHeight, 0f);
        }

        YandexT9Diagnostics.recordBypass(
                YandexT9Diagnostics.BYPASS_BAR_PLACEMENT_NULL,
                "header=null host=" + host.getWidth() + "x" + host.getHeight()
                        + " softKb=" + (activeSoftKeyboardView == null ? "null"
                        : activeSoftKeyboardView.getWidth() + "x"
                                + activeSoftKeyboardView.getHeight()));
        return null;
    }

    public static Handle showCandidates(
            Placement placement,
            List<YandexT9ProtoModels.SuggestionItem> suggestions,
            String verbatimTyped,
            boolean willAutocorrect,
            String neuroOriginal,
            String neuroCorrected,
            Listener listener) {
        if (placement == null || placement.host == null || !placement.host.isAttachedToWindow()) {
            return null;
        }
        boolean hasNeuro = neuroOriginal != null && !neuroOriginal.isEmpty()
                && neuroCorrected != null && !neuroCorrected.isEmpty()
                && !neuroOriginal.equals(neuroCorrected);

        List<SlotEntry> distinctEntries = collectDistinctSuggestions(suggestions);
        if (!hasNeuro && distinctEntries.isEmpty()) {
            hideFrom(placement.host);
            return null;
        }

        FrameLayout host = placement.host;
        ThemeTokens tokens = resolveThemeTokens(
                host, placement.headerHolder, placement.activeSoftKeyboardView, false);
        CandidateBarRoot root = getOrAttachRoot(host, placement, tokens);
        root.bindCandidates(
                distinctEntries, verbatimTyped, willAutocorrect,
                hasNeuro ? neuroOriginal : null,
                hasNeuro ? neuroCorrected : null,
                tokens, placement.height, listener);
        root.setVisibility(View.VISIBLE);
        bringToFrontIfNeeded(host, root);
        return new Handle(root);
    }

    public static Handle showSetupBanner(Placement placement, Listener listener) {
        if (placement == null || placement.host == null || !placement.host.isAttachedToWindow()) {
            return null;
        }
        FrameLayout host = placement.host;
        ThemeTokens tokens = resolveThemeTokens(
                host, placement.headerHolder, placement.activeSoftKeyboardView, false);
        CandidateBarRoot root = getOrAttachRoot(host, placement, tokens);
        root.bindSetupBanner(tokens, listener);
        root.setVisibility(View.VISIBLE);
        bringToFrontIfNeeded(host, root);
        return new Handle(root);
    }

    /**
     * Hides the persistent candidate bar in place without detaching it, preventing per-keystroke
     * view thrash while immediately revealing Gboard's underlying header bar.
     */
    public static void hideFrom(FrameLayout host) {
        if (host == null) {
            return;
        }
        for (int index = host.getChildCount() - 1; index >= 0; index--) {
            View child = host.getChildAt(index);
            if (child != null && BAR_TAG.equals(child.getTag())) {
                child.setVisibility(View.GONE);
            }
        }
    }

    /**
     * Detaches the persistent candidate bar and removes all header layout observers. Call on
     * {@code onFinishInputView} / {@code onInputWindowHidden} or host changes.
     */
    public static void removeFrom(FrameLayout host) {
        if (host == null) {
            return;
        }
        for (int index = host.getChildCount() - 1; index >= 0; index--) {
            View child = host.getChildAt(index);
            if (child != null && BAR_TAG.equals(child.getTag())) {
                if (child instanceof CandidateBarRoot) {
                    ((CandidateBarRoot) child).detachHeaderObserver();
                }
                host.removeViewAt(index);
            }
        }
    }

    /**
     * Invalidates cached theme tokens and re-synchronizes geometry and colors on an attached
     * bar (used by the 120ms post-start re-sync and header layout changes).
     */
    public static void refreshThemeAndLayout(FrameLayout host, View activeSoftKeyboardView) {
        invalidateThemeCache();
        if (host == null || !host.isAttachedToWindow() || host.getWidth() <= 0) {
            return;
        }
        CandidateBarRoot existing = findExistingRoot(host);
        Placement placement = resolvePlacement(host, activeSoftKeyboardView);
        if (placement == null) {
            return;
        }
        ThemeTokens tokens = resolveThemeTokens(
                host, placement.headerHolder, placement.activeSoftKeyboardView, true);
        if (existing != null && existing.getParent() == host) {
            existing.applyPlacementAndTheme(placement, tokens);
            if (existing.getVisibility() == View.VISIBLE) {
                existing.reapplyActiveModeStyling(tokens, placement.height);
            }
        }
    }

    public static void invalidateThemeCache() {
        cachedThemeTokens = null;
        lastSampledTrailColor = 0;
    }

    public static void updateSwipeTrail(View softKeyboardView,
            List<YandexT9ProtoModels.TouchPoint> points) {
        if (!(softKeyboardView instanceof FrameLayout)) {
            return;
        }
        FrameLayout host = (FrameLayout) softKeyboardView;
        if (!host.isAttachedToWindow()) {
            return;
        }
        SwipeTrailView trailView = findSwipeTrailView(host);
        if (points == null || points.size() < 2) {
            if (trailView != null) {
                trailView.fadeOutAndClear();
            }
            return;
        }
        int trailColor = resolveSwipeTrailColor(softKeyboardView);
        if (trailView == null) {
            trailView = new SwipeTrailView(host.getContext(), trailColor);
            trailView.setTag(SWIPE_TRAIL_TAG);
            FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            host.addView(trailView, params);
            trailView.bringToFront();
        } else {
            trailView.setTrailColor(trailColor);
            bringToFrontIfNeeded(host, trailView);
        }
        trailView.setPoints(points);
    }

    public static void clearSwipeTrail(View softKeyboardView) {
        if (!(softKeyboardView instanceof FrameLayout)) {
            return;
        }
        FrameLayout host = (FrameLayout) softKeyboardView;
        SwipeTrailView trailView = findSwipeTrailView(host);
        if (trailView != null) {
            trailView.fadeOutAndClear();
        }
    }

    public static void removeSwipeTrailImmediately(View softKeyboardView) {
        if (!(softKeyboardView instanceof FrameLayout)) {
            return;
        }
        FrameLayout host = (FrameLayout) softKeyboardView;
        for (int index = host.getChildCount() - 1; index >= 0; index--) {
            View child = host.getChildAt(index);
            if (child != null && SWIPE_TRAIL_TAG.equals(child.getTag())) {
                if (child instanceof SwipeTrailView) {
                    ((SwipeTrailView) child).cancelAndClearImmediately();
                }
                host.removeViewAt(index);
            }
        }
    }

    // -------------------------------------------------------------------------
    // Persistent bar management & placement
    // -------------------------------------------------------------------------

    private static CandidateBarRoot getOrAttachRoot(
            FrameLayout host, Placement placement, ThemeTokens tokens) {
        CandidateBarRoot existing = findExistingRoot(host);
        if (existing != null) {
            existing.applyPlacementAndTheme(placement, tokens);
            return existing;
        }
        CandidateBarRoot created = new CandidateBarRoot(host.getContext());
        created.setTag(BAR_TAG);
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                placement.width, placement.height);
        params.gravity = Gravity.TOP | Gravity.LEFT;
        params.leftMargin = placement.leftMargin;
        params.topMargin = placement.topMargin;
        host.addView(created, params);
        created.applyPlacementAndTheme(placement, tokens);
        return created;
    }

    private static CandidateBarRoot findExistingRoot(FrameLayout host) {
        for (int index = host.getChildCount() - 1; index >= 0; index--) {
            View child = host.getChildAt(index);
            if (child instanceof CandidateBarRoot && BAR_TAG.equals(child.getTag())) {
                return (CandidateBarRoot) child;
            }
        }
        return null;
    }

    private static void bringToFrontIfNeeded(FrameLayout host, View child) {
        int count = host.getChildCount();
        if (count > 0 && host.getChildAt(count - 1) != child) {
            child.bringToFront();
        }
    }

    private static SwipeTrailView findSwipeTrailView(FrameLayout host) {
        for (int index = host.getChildCount() - 1; index >= 0; index--) {
            View child = host.getChildAt(index);
            if (child instanceof SwipeTrailView && SWIPE_TRAIL_TAG.equals(child.getTag())) {
                return (SwipeTrailView) child;
            }
        }
        return null;
    }

    private static Placement buildHeaderPlacement(
            FrameLayout host, int[] hostLoc, View headerHolder, View bodySoftKeyboard) {
        Context context = host.getContext();
        int[] headerLoc = new int[2];
        headerHolder.getLocationOnScreen(headerLoc);

        int rawHeaderWidth = headerHolder.getWidth();
        int rawHeaderHeight = headerHolder.getHeight();
        int height = rawHeaderHeight > 0
                ? clamp(rawHeaderHeight, dp(context, MIN_BAR_HEIGHT_DP), dp(context, MAX_BAR_HEIGHT_DP))
                : dp(context, DEFAULT_BAR_HEIGHT_DP);

        HeaderInsets insets = measureHeaderInsets(context, headerHolder, headerLoc[0], rawHeaderWidth);
        int minWidth = dp(context, MIN_BAR_WIDTH_DP);
        int leftInset = insets.leftInset;
        int rightInset = insets.rightInset;
        if (rawHeaderWidth > 0 && rawHeaderWidth - leftInset - rightInset < minWidth) {
            int maxTotalInset = Math.max(0, rawHeaderWidth - minWidth);
            int totalInset = leftInset + rightInset;
            if (totalInset > 0) {
                leftInset = (leftInset * maxTotalInset) / totalInset;
                rightInset = maxTotalInset - leftInset;
            } else {
                leftInset = 0;
                rightInset = 0;
            }
        }

        int topMargin = Math.max(0, headerLoc[1] - hostLoc[1]);
        int leftMargin = Math.max(0, (headerLoc[0] - hostLoc[0]) + leftInset);
        int width = Math.max(minWidth, rawHeaderWidth - leftInset - rightInset);
        int maxHostWidth = host.getWidth() - leftMargin;
        if (maxHostWidth >= minWidth && width > maxHostWidth) {
            width = maxHostWidth;
        }
        float elevation = maxAncestorElevation(headerHolder, host);
        return new Placement(
                host, headerHolder, bodySoftKeyboard, leftMargin, topMargin, width, height, elevation);
    }

    private static Placement buildBodyFallbackPlacement(
            FrameLayout host, int[] hostLoc, View bodySoftKeyboard) {
        Context context = host.getContext();
        int[] bodyLoc = new int[2];
        bodySoftKeyboard.getLocationOnScreen(bodyLoc);
        int relTop = bodyLoc[1] - hostLoc[1];
        int hostHeight = host.getHeight();
        if (relTop < 0 || relTop >= hostHeight) {
            return null;
        }
        int barHeight = dp(context, DEFAULT_BAR_HEIGHT_DP);
        int topMargin = relTop >= barHeight ? (relTop - barHeight) : Math.max(0, relTop);
        int leftMargin = Math.max(0, bodyLoc[0] - hostLoc[0]);
        int bodyWidth = bodySoftKeyboard.getWidth() > 0
                ? bodySoftKeyboard.getWidth() : host.getWidth();
        int width = Math.max(dp(context, MIN_BAR_WIDTH_DP), bodyWidth);
        if (host.getWidth() > leftMargin && width > host.getWidth() - leftMargin) {
            width = Math.max(dp(context, MIN_BAR_WIDTH_DP), host.getWidth() - leftMargin);
        }
        return new Placement(
                host, null, bodySoftKeyboard, leftMargin, topMargin, width, barHeight, 0f);
    }

    private static View findHeaderHolder(FrameLayout host) {
        if (host == null) {
            return null;
        }
        int cachedId = cachedHeaderHolderId;
        if (cachedId != View.NO_ID) {
            View fast = host.findViewById(cachedId);
            if (isHeaderHolderView(fast)) {
                return fast;
            }
        }
        View found = findHeaderHolderRecursive(host, 0);
        if (found != null) {
            return found;
        }
        View rootView = host.getRootView();
        if (rootView != null && rootView != host) {
            View inputArea = rootView.findViewById(android.R.id.inputArea);
            if (inputArea != null && inputArea != host) {
                if (cachedId != View.NO_ID) {
                    View fastArea = inputArea.findViewById(cachedId);
                    if (isHeaderHolderView(fastArea)) {
                        return fastArea;
                    }
                }
                return findHeaderHolderRecursive(inputArea, 0);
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
        if (BAR_TAG.equals(tag) || SWIPE_TRAIL_TAG.equals(tag)) {
            return null;
        }
        if (isHeaderHolderView(current)) {
            int id = current.getId();
            if (id != View.NO_ID) {
                cachedHeaderHolderId = id;
            }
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

    private static boolean isHeaderHolderView(View view) {
        if (view == null || !view.isAttachedToWindow() || view.getVisibility() != View.VISIBLE
                || view.getWidth() <= 0 || view.getHeight() <= 0) {
            return false;
        }
        return HEADER_HOLDER_RES_NAME.equals(safeResourceEntryName(view));
    }

    private static float maxAncestorElevation(View target, View stopAt) {
        float maxElevation = 0f;
        View current = target;
        int depth = 0;
        while (current != null && depth < 12) {
            float elev = current.getElevation();
            if (elev > maxElevation) {
                maxElevation = elev;
            }
            if (current == stopAt) {
                break;
            }
            ViewParent parent = current.getParent();
            current = parent instanceof View ? (View) parent : null;
            depth++;
        }
        return maxElevation;
    }

    private static HeaderInsets measureHeaderInsets(
            Context context, View headerHolder, int headerScreenLeft, int headerWidth) {
        if (headerHolder == null || headerWidth <= 0) {
            return HeaderInsets.ZERO;
        }
        List<HeaderIconInfo> icons = new ArrayList<>();
        int[] loc = new int[2];
        int maxIconWidth = dp(context, 68);
        collectHeaderIcons(headerHolder, headerScreenLeft, headerWidth, maxIconWidth, loc, icons, 0);
        if (icons.isEmpty()) {
            return HeaderInsets.ZERO;
        }

        int edgeThreshold = dp(context, 56);
        int minInset = dp(context, 40);
        int maxInset = dp(context, 52);
        int padAfterIcon = dp(context, 10);
        int safetyGap = dp(context, 2);
        int distinctDelta = dp(context, 6);
        int minSecondCenter = dp(context, 44);

        // Left inset: preserve [⊞] / back button.
        HeaderIconInfo leftPrimary = null;
        HeaderIconInfo leftExplicit = null;
        for (int i = 0; i < icons.size(); i++) {
            HeaderIconInfo info = icons.get(i);
            if (info.visualCenter > edgeThreshold) {
                continue;
            }
            if (info.isLeftExplicit) {
                if (leftExplicit == null || info.visualLeft < leftExplicit.visualLeft) {
                    leftExplicit = info;
                }
            }
            if (leftPrimary == null || info.visualLeft < leftPrimary.visualLeft) {
                leftPrimary = info;
            }
        }
        HeaderIconInfo chosenLeft = leftExplicit != null ? leftExplicit : leftPrimary;
        if (chosenLeft != null && !chosenLeft.isImageView) {
            // Prefer tighter inner ImageView glyph bounds inside the same button container.
            for (int i = 0; i < icons.size(); i++) {
                HeaderIconInfo info = icons.get(i);
                if (info.isImageView
                        && info.visualCenter >= chosenLeft.visualLeft
                        && info.visualCenter <= chosenLeft.visualRight
                        && info.visualRight <= chosenLeft.visualRight + safetyGap) {
                    chosenLeft = info;
                    break;
                }
            }
        }

        int leftInset = 0;
        if (chosenLeft != null) {
            int rawLeft = clamp(chosenLeft.visualRight + padAfterIcon, minInset, maxInset);
            int secondIconLeft = Integer.MAX_VALUE;
            for (int i = 0; i < icons.size(); i++) {
                HeaderIconInfo info = icons.get(i);
                if (info.visualCenter > chosenLeft.visualRight + distinctDelta
                        && info.visualCenter > minSecondCenter
                        && info.visualLeft >= chosenLeft.visualRight - safetyGap) {
                    if (info.visualLeft < secondIconLeft) {
                        secondIconLeft = info.visualLeft;
                    }
                }
            }
            if (secondIconLeft != Integer.MAX_VALUE) {
                int cap = secondIconLeft - safetyGap;
                if (cap >= chosenLeft.visualRight + safetyGap) {
                    rawLeft = Math.min(rawLeft, cap);
                }
            }
            leftInset = Math.max(0, rawLeft);
        }

        // Right inset: preserve [🎙] mic button.
        HeaderIconInfo rightPrimary = null;
        HeaderIconInfo rightMic = null;
        int rightThreshold = headerWidth - edgeThreshold;
        for (int i = 0; i < icons.size(); i++) {
            HeaderIconInfo info = icons.get(i);
            if (info.visualCenter < rightThreshold) {
                continue;
            }
            if (info.isRightMic) {
                if (rightMic == null || info.visualRight > rightMic.visualRight) {
                    rightMic = info;
                }
            }
            if (rightPrimary == null || info.visualRight > rightPrimary.visualRight) {
                rightPrimary = info;
            }
        }
        HeaderIconInfo chosenRight = rightMic != null ? rightMic : rightPrimary;
        if (chosenRight != null && !chosenRight.isImageView) {
            for (int i = 0; i < icons.size(); i++) {
                HeaderIconInfo info = icons.get(i);
                if (info.isImageView
                        && info.visualCenter >= chosenRight.visualLeft
                        && info.visualCenter <= chosenRight.visualRight
                        && info.visualLeft >= chosenRight.visualLeft - safetyGap) {
                    chosenRight = info;
                    break;
                }
            }
        }

        int rightInset = 0;
        if (chosenRight != null) {
            int rawRight = clamp(
                    headerWidth - (chosenRight.visualLeft - padAfterIcon), minInset, maxInset);
            int prevIconRight = Integer.MIN_VALUE;
            int maxPrevCenter = headerWidth - minSecondCenter;
            for (int i = 0; i < icons.size(); i++) {
                HeaderIconInfo info = icons.get(i);
                if (info.visualCenter < chosenRight.visualLeft - distinctDelta
                        && info.visualCenter < maxPrevCenter
                        && info.visualRight <= chosenRight.visualLeft + safetyGap) {
                    if (info.visualRight > prevIconRight) {
                        prevIconRight = info.visualRight;
                    }
                }
            }
            if (prevIconRight != Integer.MIN_VALUE) {
                int cap = headerWidth - (prevIconRight + safetyGap);
                if (cap >= (headerWidth - chosenRight.visualLeft) + safetyGap) {
                    rawRight = Math.min(rawRight, cap);
                }
            }
            rightInset = Math.max(0, rawRight);
        }

        return new HeaderInsets(leftInset, rightInset);
    }

    private static void collectHeaderIcons(
            View current,
            int headerScreenLeft,
            int headerWidth,
            int maxIconWidth,
            int[] locScratch,
            List<HeaderIconInfo> out,
            int depth) {
        if (current == null || depth > 12 || current.getVisibility() != View.VISIBLE
                || current.getAlpha() <= 0.05f || current.getWidth() <= 0
                || current.getHeight() <= 0) {
            return;
        }
        String tag = viewTagLower(current);
        boolean isLeftExplicit = tag.contains(".entry")
                || tag.contains(".access-point-menu-icon")
                || tag.contains(".nav_back_key");
        boolean isRightMic = tag.contains(".for-mic");
        boolean isGenericIcon = tag.contains(".icon");

        if ((isLeftExplicit || isRightMic || isGenericIcon) && current.getWidth() <= maxIconWidth) {
            current.getLocationOnScreen(locScratch);
            int relLeft = locScratch[0] - headerScreenLeft;
            int relRight = relLeft + current.getWidth();
            if (relRight > 0 && relLeft < headerWidth) {
                int visualLeft = relLeft;
                int visualRight = relRight;
                boolean isImage = current instanceof ImageView;
                if (isImage) {
                    int paddedLeft = relLeft + current.getPaddingLeft();
                    int paddedRight = relRight - current.getPaddingRight();
                    if (paddedRight > paddedLeft) {
                        visualLeft = paddedLeft;
                        visualRight = paddedRight;
                    }
                }
                int center = (visualLeft + visualRight) / 2;
                out.add(new HeaderIconInfo(
                        visualLeft, visualRight, center, isLeftExplicit, isRightMic, isImage));
            }
        }

        if (current instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) current;
            for (int i = 0; i < group.getChildCount(); i++) {
                collectHeaderIcons(
                        group.getChildAt(i), headerScreenLeft, headerWidth, maxIconWidth,
                        locScratch, out, depth + 1);
            }
        }
    }

    private static View resolveBodySoftKeyboardView(
            FrameLayout host, Context context, View activeSoftKeyboardView) {
        if (isValidBodySoftKeyboardView(activeSoftKeyboardView, context)) {
            return activeSoftKeyboardView;
        }
        return findAttachedBodySoftKeyboardView(host, context, 0);
    }

    private static boolean isValidBodySoftKeyboardView(View view, Context context) {
        return view != null
                && view.isAttachedToWindow()
                && view.getVisibility() == View.VISIBLE
                && view.getHeight() >= dp(context, MIN_BODY_SOFT_KEYBOARD_HEIGHT_DP);
    }

    private static View findAttachedBodySoftKeyboardView(View current, Context context, int depth) {
        if (current == null || depth > 16 || current.getVisibility() != View.VISIBLE
                || !current.isAttachedToWindow()) {
            return null;
        }
        String className = current.getClass().getName();
        if ((className.endsWith(".SoftKeyboardView") || "SoftKeyboardView".equals(className))
                && current.getHeight() >= dp(context, MIN_BODY_SOFT_KEYBOARD_HEIGHT_DP)) {
            return current;
        }
        if (current instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) current;
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = findAttachedBodySoftKeyboardView(
                        group.getChildAt(i), context, depth + 1);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static int findKeyboardPanelTop(FrameLayout host, View current,
            int hostScreenTop, int bestScreenTop, int depth) {
        if (current == null || depth > 16 || current.getVisibility() != View.VISIBLE
                || !current.isAttachedToWindow()) {
            return bestScreenTop;
        }
        if (current != host
                && !BAR_TAG.equals(current.getTag())
                && current.getWidth() >= Math.round(host.getWidth() * 0.85f)
                && current.getHeight() >= dp(host.getContext(), 160)) {
            int[] location = new int[2];
            current.getLocationOnScreen(location);
            int hostHeight = host.getHeight();
            int hostBottom = hostScreenTop + hostHeight;
            boolean enforceFloor = current.getHeight() < Math.round(hostHeight * 0.75f);
            int minimumTop = enforceFloor ? (hostScreenTop + hostHeight / 3) : hostScreenTop;
            if (location[1] >= minimumTop
                    && location[1] + current.getHeight()
                            >= hostBottom - dp(host.getContext(), 48)) {
                bestScreenTop = Math.min(bestScreenTop, location[1]);
            }
        }
        if (current instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) current;
            for (int index = 0; index < group.getChildCount(); index++) {
                bestScreenTop = findKeyboardPanelTop(
                        host, group.getChildAt(index), hostScreenTop,
                        bestScreenTop, depth + 1);
            }
        }
        return bestScreenTop;
    }

    private static int findKeyboardPanelTopRelaxed(FrameLayout host, View current,
            int hostScreenTop, int bestScreenTop, int depth) {
        if (current == null || depth > 16 || current.getVisibility() != View.VISIBLE
                || !current.isAttachedToWindow()) {
            return bestScreenTop;
        }
        Context context = host.getContext();
        if (current != host
                && !BAR_TAG.equals(current.getTag())
                && current.getWidth() >= Math.round(host.getWidth() * 0.70f)
                && current.getHeight() >= dp(context, 96)) {
            int[] location = new int[2];
            current.getLocationOnScreen(location);
            int hostBottom = hostScreenTop + host.getHeight();
            if (location[1] >= hostScreenTop
                    && location[1] + current.getHeight() <= hostBottom + dp(context, 8)
                    && location[1] + current.getHeight() >= hostBottom - dp(context, 160)) {
                bestScreenTop = Math.min(bestScreenTop, location[1]);
            }
        }
        if (current instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) current;
            for (int index = 0; index < group.getChildCount(); index++) {
                bestScreenTop = findKeyboardPanelTopRelaxed(
                        host, group.getChildAt(index), hostScreenTop,
                        bestScreenTop, depth + 1);
            }
        }
        return bestScreenTop;
    }

    // -------------------------------------------------------------------------
    // Live Gboard Theme Sampling
    // -------------------------------------------------------------------------

    private static ThemeTokens resolveThemeTokens(
            FrameLayout host, View headerHolder, View softKeyboardView, boolean forceRefresh) {
        Context context = host.getContext();
        int headerIdentity = headerHolder != null ? System.identityHashCode(headerHolder) : 0;
        int uiModeNight = context != null
                ? (context.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                : 0;
        int headerWidth = headerHolder != null ? headerHolder.getWidth() : host.getWidth();

        ThemeTokensCache cache = cachedThemeTokens;
        if (!forceRefresh && cache != null
                && cache.headerIdentity == headerIdentity
                && cache.uiModeNight == uiModeNight
                && cache.headerWidth == headerWidth) {
            return cache.tokens;
        }
        SurfaceSample surface = sampleSurfaceColor(context, host, headerHolder, softKeyboardView);
        Drawable clonedSurface = resolveClonedSurfaceDrawable(
                surface.headerDrawable, surface.headerOpaque,
                context != null ? context.getResources() : null);

        int surfaceColor = surface.surfaceColor;
        boolean isDarkSurface = relativeLuminance(surfaceColor) < 0.35f;

        // Primary text: sample letter-key label TextView with WCAG >= 4.5 contrast guard.
        Integer sampledLabelColor = sampleLetterKeyTextColor(softKeyboardView, surfaceColor);
        int defaultPrimary = isDarkSurface ? 0xFFF1F3F4 : 0xFF1F1F1F;
        int primaryText = (sampledLabelColor != null
                && contrastRatio(sampledLabelColor, surfaceColor) >= 4.5f)
                ? sampledLabelColor
                : defaultPrimary;

        // Secondary text: sample header icon tint with WCAG >= 3.0 contrast guard.
        Integer sampledIconTint = sampleHeaderIconTint(headerHolder, surfaceColor);
        int secondaryText = (sampledIconTint != null
                && contrastRatio(sampledIconTint, surfaceColor) >= 3.0f)
                ? sampledIconTint
                : withAlpha(primaryText, 0xB8);

        // Live Accent & borderless tonal pill.
        Integer actionKeyFill = sampleActionKeyFillColor(softKeyboardView, surfaceColor);
        int baseAccent;
        if (actionKeyFill != null) {
            baseAccent = actionKeyFill;
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Integer monetAccent = Api31ColorHelper.getSystemAccent(context, isDarkSurface);
            baseAccent = monetAccent != null
                    ? monetAccent
                    : (isDarkSurface ? 0xFF8AB4F8 : 0xFF1A73E8);
        } else {
            baseAccent = isDarkSurface ? 0xFF8AB4F8 : 0xFF1A73E8;
        }

        int tonalPillBg;
        if (actionKeyFill != null) {
            float fillVsSurfaceContrast = contrastRatio(actionKeyFill, surfaceColor);
            if (fillVsSurfaceContrast >= 1.25f && fillVsSurfaceContrast <= 3.5f) {
                // Muted tonal Enter key (e.g. slate #3B4659 on #1B1C1E): blend closely for native look.
                tonalPillBg = blendRgb(surfaceColor, actionKeyFill, 0.70f);
            } else {
                tonalPillBg = blendRgb(surfaceColor, actionKeyFill, isDarkSurface ? 0.28f : 0.16f);
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            tonalPillBg = blendRgb(surfaceColor, baseAccent, isDarkSurface ? 0.28f : 0.16f);
        } else {
            tonalPillBg = isDarkSurface ? 0xFF2A3444 : 0xFFD3E3FD;
        }
        // Guarantee tonal pill is visibly distinct from surfaceColor.
        if (contrastRatio(tonalPillBg, surfaceColor) < 1.15f) {
            tonalPillBg = blendRgb(surfaceColor, isDarkSurface ? 0xFFFFFFFF : 0xFF000000,
                    isDarkSurface ? 0.14f : 0.10f);
        }

        int tonalPillText = contrastRatio(primaryText, tonalPillBg) >= 4.5f
                ? primaryText
                : (relativeLuminance(tonalPillBg) < 0.35f ? 0xFFF1F3F4 : 0xFF041E49);

        // Vivid accent for sparkle icon and swipe trail (boosted so never muddy on dark/light).
        int vividAccent = ensureVividAccent(context, baseAccent, surfaceColor, isDarkSurface);

        int dividerColor = withAlpha(primaryText, isDarkSurface ? 0x26 : 0x22);
        int rippleColor = withAlpha(primaryText, isDarkSurface ? 0x26 : 0x1A);

        ThemeTokens tokens = new ThemeTokens(
                clonedSurface,
                surfaceColor,
                primaryText,
                secondaryText,
                vividAccent,
                tonalPillBg,
                tonalPillText,
                dividerColor,
                rippleColor);
        cachedThemeTokens = new ThemeTokensCache(
                headerIdentity, uiModeNight, headerWidth, tokens);
        lastSampledTrailColor = vividAccent;
        return tokens;
    }

    private static int resolveSwipeTrailColor(View softKeyboardView) {
        int cached = lastSampledTrailColor;
        if (cached != 0) {
            return cached;
        }
        Context context = softKeyboardView != null ? softKeyboardView.getContext() : null;
        boolean dark = isSystemDark(context);
        int surfaceColor = dark ? 0xFF1B1C1E : 0xFFECEFF4;
        if (softKeyboardView != null) {
            Drawable bg = softKeyboardView.getBackground();
            if (bg != null) {
                Integer bgColor = extractDrawableColor(bg, softKeyboardView.getResources(), true);
                if (bgColor != null && Color.alpha(bgColor) >= 200) {
                    surfaceColor = opaque(bgColor);
                    dark = relativeLuminance(surfaceColor) < 0.35f;
                }
            }
            Integer actionFill = sampleActionKeyFillColor(softKeyboardView, surfaceColor);
            if (actionFill != null) {
                int vivid = ensureVividAccent(context, actionFill, surfaceColor, dark);
                lastSampledTrailColor = vivid;
                return vivid;
            }
        }
        if (context != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Integer monet = Api31ColorHelper.getSystemAccent(context, dark);
            if (monet != null) {
                return ensureVividAccent(context, monet, surfaceColor, dark);
            }
        }
        return dark ? 0xFF8AB4F8 : 0xFF1A73E8;
    }

    private static int ensureVividAccent(
            Context context, int candidateAccent, int surfaceColor, boolean isDarkSurface) {
        int accent = opaque(candidateAccent);
        if (contrastRatio(accent, surfaceColor) >= 3.2f) {
            return accent;
        }
        // Boost HSV value/saturation toward light or dark side to keep hue while guaranteeing legibility.
        float[] hsv = new float[3];
        Color.colorToHSV(accent, hsv);
        if (hsv[1] < 0.15f) {
            // Nearly achromatic action key -> prefer Material You or crisp Google blue.
            if (context != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Integer monet = Api31ColorHelper.getSystemAccent(context, isDarkSurface);
                if (monet != null && contrastRatio(monet, surfaceColor) >= 3.0f) {
                    return opaque(monet);
                }
            }
            return isDarkSurface ? 0xFF8AB4F8 : 0xFF1A73E8;
        }
        if (isDarkSurface) {
            hsv[2] = Math.max(hsv[2], 0.88f);
            hsv[1] = Math.min(Math.max(hsv[1], 0.42f), 0.72f);
        } else {
            hsv[2] = Math.min(hsv[2], 0.56f);
            hsv[1] = Math.max(hsv[1], 0.55f);
        }
        int boosted = Color.HSVToColor(0xFF, hsv);
        if (contrastRatio(boosted, surfaceColor) >= 3.0f) {
            return boosted;
        }
        return isDarkSurface ? 0xFF8AB4F8 : 0xFF1A73E8;
    }

    private static SurfaceSample sampleSurfaceColor(
            Context context, FrameLayout host, View headerHolder, View softKeyboardView) {
        Resources res = context != null ? context.getResources() : null;
        Drawable headerDrawable = null;
        if (headerHolder != null) {
            View headerArea = findDescendantByTag(headerHolder, ".keyboard-header-area", 8);
            if (headerArea != null && headerArea.getBackground() != null) {
                headerDrawable = headerArea.getBackground();
            } else if (headerHolder.getBackground() != null) {
                headerDrawable = headerHolder.getBackground();
            }
        }

        Integer headerColor = headerDrawable != null
                ? extractDrawableColor(headerDrawable, res, true)
                : null;
        boolean headerOpaque = headerColor != null && Color.alpha(headerColor) >= 250;

        Integer backingColor = null;
        if (!headerOpaque) {
            backingColor = sampleBackingSurfaceColor(host, headerHolder, softKeyboardView, res);
        }

        int resolvedRgb;
        if (headerOpaque) {
            resolvedRgb = opaque(headerColor);
        } else if (headerColor != null && Color.alpha(headerColor) > 0 && backingColor != null) {
            resolvedRgb = compositeOver(headerColor, opaque(backingColor));
        } else if (backingColor != null) {
            resolvedRgb = opaque(backingColor);
        } else if (headerColor != null && Color.alpha(headerColor) > 0) {
            resolvedRgb = opaque(headerColor);
        } else {
            resolvedRgb = isSystemDark(context) ? 0xFF1B1C1E : 0xFFECEFF4;
        }
        return new SurfaceSample(headerDrawable, headerOpaque, resolvedRgb);
    }

    private static Drawable resolveClonedSurfaceDrawable(
            Drawable headerDrawable, boolean headerOpaque, Resources res) {
        // Only clone non-solid header drawables when verified 100% opaque with zero transparent corners
        // (protects Frosted Glass and transparent headers from stock-icon bleed-through).
        if (headerDrawable != null && headerOpaque && !(headerDrawable instanceof ColorDrawable)
                && !(headerDrawable instanceof GradientDrawable)) {
            Drawable clone = cloneDrawable(headerDrawable, res);
            if (clone != null && isDrawableFullyOpaque(clone)) {
                return clone;
            }
        }
        return null;
    }

    private static Integer sampleBackingSurfaceColor(
            FrameLayout host, View headerHolder, View softKeyboardView, Resources res) {
        String[] areaTags = new String[] {
                ".keyboard-base-area.keyboard-outline",
                ".keyboard-base-area",
                ".keyboard-body-area"
        };
        // Check ancestors & siblings of headerHolder up to host first.
        View walk = headerHolder;
        int depth = 0;
        while (walk != null && depth < 8) {
            for (String areaTag : areaTags) {
                if (viewTagLower(walk).contains(areaTag) && walk.getBackground() != null) {
                    Integer c = extractDrawableColor(walk.getBackground(), res, true);
                    if (c != null && Color.alpha(c) >= 200) {
                        return c;
                    }
                }
            }
            if (walk == host) {
                break;
            }
            ViewParent parent = walk.getParent();
            if (parent instanceof ViewGroup) {
                ViewGroup group = (ViewGroup) parent;
                for (int i = 0; i < group.getChildCount(); i++) {
                    View sib = group.getChildAt(i);
                    if (sib == walk || sib == null || sib.getVisibility() != View.VISIBLE
                            || BAR_TAG.equals(sib.getTag())) {
                        continue;
                    }
                    String sibTag = viewTagLower(sib);
                    for (String areaTag : areaTags) {
                        if (sibTag.contains(areaTag) && sib.getBackground() != null) {
                            Integer c = extractDrawableColor(sib.getBackground(), res, true);
                            if (c != null && Color.alpha(c) >= 200) {
                                return c;
                            }
                        }
                    }
                }
                walk = group;
            } else {
                break;
            }
            depth++;
        }

        // Check host descendants up to depth 6.
        for (String areaTag : areaTags) {
            View match = findDescendantByTag(host, areaTag, 6);
            if (match != null && match.getBackground() != null) {
                Integer c = extractDrawableColor(match.getBackground(), res, true);
                if (c != null && Color.alpha(c) >= 200) {
                    return c;
                }
            }
        }

        // Last resort: softKeyboardView background or its ancestors.
        View kb = softKeyboardView;
        int kbDepth = 0;
        while (kb != null && kbDepth < 6) {
            if (kb.getBackground() != null) {
                Integer c = extractDrawableColor(kb.getBackground(), res, true);
                if (c != null && Color.alpha(c) >= 200) {
                    return c;
                }
            }
            if (kb == host) {
                break;
            }
            ViewParent p = kb.getParent();
            kb = p instanceof View ? (View) p : null;
            kbDepth++;
        }
        return null;
    }

    private static View findDescendantByTag(View root, String tagSubstring, int maxDepth) {
        return findDescendantByTagRecursive(root, tagSubstring, 0, maxDepth);
    }

    private static View findDescendantByTagRecursive(
            View current, String tagSubstring, int depth, int maxDepth) {
        if (current == null || depth > maxDepth || current.getVisibility() != View.VISIBLE) {
            return null;
        }
        Object rawTag = current.getTag();
        if (BAR_TAG.equals(rawTag) || SWIPE_TRAIL_TAG.equals(rawTag)) {
            return null;
        }
        if (viewTagLower(current).contains(tagSubstring)) {
            return current;
        }
        if (current instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) current;
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = findDescendantByTagRecursive(
                        group.getChildAt(i), tagSubstring, depth + 1, maxDepth);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static Integer sampleLetterKeyTextColor(View softKeyboardView, int surfaceColor) {
        if (softKeyboardView == null) {
            return null;
        }
        int[] visited = new int[] { 0 };
        return findLetterKeyTextColorRecursive(softKeyboardView, surfaceColor, 0, visited);
    }

    private static Integer findLetterKeyTextColorRecursive(
            View current, int surfaceColor, int depth, int[] visited) {
        if (current == null || depth > 10 || visited[0] > 96
                || current.getVisibility() != View.VISIBLE) {
            return null;
        }
        if (SWIPE_TRAIL_TAG.equals(current.getTag())) {
            return null;
        }
        visited[0]++;
        if (current instanceof TextView) {
            String tag = viewTagLower(current);
            if (tag.contains(".label")
                    && !tag.contains(".label-secondary")
                    && !tag.contains(".label-sup")
                    && !tag.contains(".label-sub")) {
                CharSequence cs = ((TextView) current).getText();
                if (cs != null && cs.length() >= 1 && cs.length() <= 3
                        && Character.isLetter(Character.codePointAt(cs, 0))) {
                    int color = ((TextView) current).getCurrentTextColor();
                    int alpha = Color.alpha(color);
                    if (alpha >= 180) {
                        return alpha < 255 ? compositeOver(color, surfaceColor) : color;
                    }
                }
            }
        }
        if (current instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) current;
            for (int i = 0; i < group.getChildCount(); i++) {
                Integer found = findLetterKeyTextColorRecursive(
                        group.getChildAt(i), surfaceColor, depth + 1, visited);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static Integer sampleHeaderIconTint(View headerHolder, int surfaceColor) {
        if (headerHolder == null) {
            return null;
        }
        Integer preferred = findIconTintRecursive(headerHolder, ".for-access-point-icon", surfaceColor, 0);
        if (preferred != null) {
            return preferred;
        }
        return findIconTintRecursive(headerHolder, ".icon", surfaceColor, 0);
    }

    private static Integer findIconTintRecursive(
            View current, String requiredTag, int surfaceColor, int depth) {
        if (current == null || depth > 12 || current.getVisibility() != View.VISIBLE) {
            return null;
        }
        if (current instanceof ImageView && viewTagLower(current).contains(requiredTag)) {
            Integer color = extractImageViewTint((ImageView) current, surfaceColor);
            if (color != null) {
                return color;
            }
        }
        if (current instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) current;
            for (int i = 0; i < group.getChildCount(); i++) {
                Integer found = findIconTintRecursive(
                        group.getChildAt(i), requiredTag, surfaceColor, depth + 1);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static Integer extractImageViewTint(ImageView iv, int surfaceColor) {
        ColorStateList tintList = iv.getImageTintList();
        if (tintList != null) {
            int color = tintList.getColorForState(iv.getDrawableState(), tintList.getDefaultColor());
            if (Color.alpha(color) >= 120) {
                return Color.alpha(color) < 255 ? compositeOver(color, surfaceColor) : color;
            }
        }
        ColorFilter cf = iv.getColorFilter();
        if (cf == null && iv.getDrawable() != null) {
            cf = iv.getDrawable().getColorFilter();
        }
        if (cf != null) {
            Integer filtered = extractColorFromFilter(cf);
            if (filtered != null && Color.alpha(filtered) >= 120) {
                return Color.alpha(filtered) < 255
                        ? compositeOver(filtered, surfaceColor) : filtered;
            }
        }
        return null;
    }

    private static Integer extractColorFromFilter(ColorFilter filter) {
        if (filter == null) {
            return null;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Integer bmColor = Api29ColorFilterHelper.extractBlendModeColor(filter);
            if (bmColor != null) {
                return bmColor;
            }
        }
        // Safe API 26+ 1x1 white pixel probe (works for PorterDuffColorFilter & LightingColorFilter).
        Bitmap bmp = null;
        try {
            bmp = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bmp);
            Paint probePaint = new Paint();
            probePaint.setColor(Color.WHITE);
            probePaint.setColorFilter(filter);
            canvas.drawRect(0f, 0f, 1f, 1f, probePaint);
            int pixel = bmp.getPixel(0, 0);
            return Color.alpha(pixel) > 0 ? pixel : null;
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (bmp != null) {
                bmp.recycle();
            }
        }
    }

    private static Integer sampleActionKeyFillColor(View softKeyboardView, int surfaceColor) {
        if (softKeyboardView == null) {
            return null;
        }
        int[] visited = new int[] { 0 };
        return findActionKeyFillRecursive(
                softKeyboardView, softKeyboardView.getResources(), surfaceColor, 0, visited);
    }

    private static Integer findActionKeyFillRecursive(
            View current, Resources res, int surfaceColor, int depth, int[] visited) {
        if (current == null || depth > 12 || visited[0] > 400
                || current.getVisibility() != View.VISIBLE) {
            return null;
        }
        if (SWIPE_TRAIL_TAG.equals(current.getTag())) {
            return null;
        }
        visited[0]++;
        String tag = viewTagLower(current);
        if (tag.startsWith(".background-icon.for-action-key")
                || (tag.contains(".for-action-key") && tag.contains(".background"))) {
            Drawable bg = current.getBackground();
            if (bg == null && current instanceof ImageView) {
                bg = ((ImageView) current).getDrawable();
            }
            if (bg != null) {
                Integer extracted = extractDrawableColor(bg, res, true);
                if (extracted != null && Color.alpha(extracted) >= 180) {
                    int flat = Color.alpha(extracted) < 255
                            ? compositeOver(extracted, surfaceColor) : extracted;
                    if (contrastRatio(flat, surfaceColor) >= 1.15f) {
                        return flat;
                    }
                }
            }
        }
        if (current instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) current;
            // Iterate in reverse so bottom-right Enter/Action key is reached in ~10-15 views.
            for (int i = group.getChildCount() - 1; i >= 0; i--) {
                Integer found = findActionKeyFillRecursive(
                        group.getChildAt(i), res, surfaceColor, depth + 1, visited);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static Integer extractDrawableColor(Drawable drawable, Resources res, boolean allowProbe) {
        if (drawable == null) {
            return null;
        }
        if (drawable instanceof StateListDrawable) {
            Drawable current = drawable.getCurrent();
            if (current != null && current != drawable) {
                return extractDrawableColor(current, res, allowProbe);
            }
        }
        if (drawable instanceof ColorDrawable) {
            return ((ColorDrawable) drawable).getColor();
        }
        if (drawable instanceof GradientDrawable) {
            GradientDrawable gd = (GradientDrawable) drawable;
            ColorStateList csl = gd.getColor();
            if (csl != null) {
                return csl.getDefaultColor();
            }
            int[] colors = gd.getColors();
            if (colors != null && colors.length > 0) {
                return colors[colors.length / 2];
            }
        }
        if (drawable instanceof DrawableWrapper) {
            Drawable inner = ((DrawableWrapper) drawable).getDrawable();
            if (inner != null && inner != drawable) {
                return extractDrawableColor(inner, res, allowProbe);
            }
        }
        if (drawable instanceof LayerDrawable) {
            LayerDrawable layers = (LayerDrawable) drawable;
            Integer fallback = null;
            for (int i = layers.getNumberOfLayers() - 1; i >= 0; i--) {
                Integer layerColor = extractDrawableColor(layers.getDrawable(i), res, false);
                if (layerColor != null) {
                    if (Color.alpha(layerColor) >= 200) {
                        return layerColor;
                    }
                    if (fallback == null && Color.alpha(layerColor) > 0) {
                        fallback = layerColor;
                    }
                }
            }
            if (fallback != null) {
                return fallback;
            }
        }
        if (!allowProbe) {
            return null;
        }
        Drawable clone = cloneDrawable(drawable, res);
        if (clone == null) {
            return null;
        }
        Bitmap bmp = null;
        try {
            bmp = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bmp);
            clone.setBounds(0, 0, 4, 4);
            clone.draw(canvas);
            return bmp.getPixel(2, 2);
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (bmp != null) {
                bmp.recycle();
            }
        }
    }

    private static boolean isDrawableFullyOpaque(Drawable clone) {
        Bitmap bmp = null;
        try {
            bmp = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bmp);
            clone.setBounds(0, 0, 4, 4);
            clone.draw(canvas);
            return Color.alpha(bmp.getPixel(0, 0)) >= 250
                    && Color.alpha(bmp.getPixel(3, 0)) >= 250
                    && Color.alpha(bmp.getPixel(0, 3)) >= 250
                    && Color.alpha(bmp.getPixel(3, 3)) >= 250
                    && Color.alpha(bmp.getPixel(2, 2)) >= 250;
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (bmp != null) {
                bmp.recycle();
            }
        }
    }

    private static Drawable cloneDrawable(Drawable source, Resources res) {
        if (source == null) {
            return null;
        }
        try {
            Drawable.ConstantState state = source.getConstantState();
            if (state == null) {
                return null;
            }
            Drawable copy = (res != null ? state.newDrawable(res) : state.newDrawable()).mutate();
            ColorFilter cf = source.getColorFilter();
            if (cf != null) {
                copy.setColorFilter(cf);
            }
            return copy;
        } catch (Throwable ignored) {
            return null;
        }
    }

    // -------------------------------------------------------------------------
    // Color & WCAG math helpers
    // -------------------------------------------------------------------------

    private static boolean isSystemDark(Context context) {
        return context != null
                && (context.getResources().getConfiguration().uiMode
                        & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
    }

    private static int opaque(int color) {
        return color | 0xFF000000;
    }

    private static int withAlpha(int color, int alpha) {
        return (color & 0x00FFFFFF) | ((alpha & 0xFF) << 24);
    }

    private static int compositeOver(int fgArgb, int bgRgb) {
        int a = Color.alpha(fgArgb);
        if (a >= 255) {
            return opaque(fgArgb);
        }
        if (a <= 0) {
            return opaque(bgRgb);
        }
        float alpha = a / 255f;
        float inv = 1f - alpha;
        int r = Math.round(Color.red(fgArgb) * alpha + Color.red(bgRgb) * inv);
        int g = Math.round(Color.green(fgArgb) * alpha + Color.green(bgRgb) * inv);
        int b = Math.round(Color.blue(fgArgb) * alpha + Color.blue(bgRgb) * inv);
        return Color.rgb(clamp(r, 0, 255), clamp(g, 0, 255), clamp(b, 0, 255));
    }

    private static int blendRgb(int fromColor, int toColor, float ratio) {
        float t = Math.max(0f, Math.min(1f, ratio));
        float inv = 1f - t;
        int r = Math.round(Color.red(fromColor) * inv + Color.red(toColor) * t);
        int g = Math.round(Color.green(fromColor) * inv + Color.green(toColor) * t);
        int b = Math.round(Color.blue(fromColor) * inv + Color.blue(toColor) * t);
        return Color.rgb(clamp(r, 0, 255), clamp(g, 0, 255), clamp(b, 0, 255));
    }

    private static float relativeLuminance(int color) {
        double r = linearizeChannel(Color.red(color) / 255.0);
        double g = linearizeChannel(Color.green(color) / 255.0);
        double b = linearizeChannel(Color.blue(color) / 255.0);
        return (float) (0.2126 * r + 0.7152 * g + 0.0722 * b);
    }

    private static double linearizeChannel(double c) {
        return c <= 0.03928 ? (c / 12.92) : Math.pow((c + 0.055) / 1.055, 2.4);
    }

    private static float contrastRatio(int color1, int color2) {
        float l1 = relativeLuminance(color1);
        float l2 = relativeLuminance(color2);
        float lighter = Math.max(l1, l2);
        float darker = Math.min(l1, l2);
        return (lighter + 0.05f) / (darker + 0.05f);
    }

    // -------------------------------------------------------------------------
    // Suggestion list & View utilities
    // -------------------------------------------------------------------------

    private static List<SlotEntry> collectDistinctSuggestions(
            List<YandexT9ProtoModels.SuggestionItem> suggestions) {
        List<SlotEntry> out = new ArrayList<>(4);
        if (suggestions == null || suggestions.isEmpty()) {
            return out;
        }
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
                out.add(new SlotEntry(i, item.text));
                if (out.size() >= 5) {
                    break;
                }
            }
        }
        return out;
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
        if (id == View.NO_ID) {
            return "";
        }
        try {
            Resources resources = view.getResources();
            if (resources == null) {
                return "";
            }
            String name = resources.getResourceEntryName(id);
            return name == null ? "" : name.toLowerCase(Locale.ROOT);
        } catch (Resources.NotFoundException notFound) {
            return "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static GradientDrawable roundedShape(int fillColor, int radiusPx) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(fillColor);
        drawable.setCornerRadius(radiusPx);
        return drawable;
    }

    private static Drawable createFlatSlotBackground(
            Context context, int rippleColor) {
        RippleDrawable ripple = new RippleDrawable(
                ColorStateList.valueOf(rippleColor),
                null,
                roundedShape(Color.WHITE, dp(context, FLAT_RIPPLE_RADIUS_DP)));
        return new InsetDrawable(ripple, dp(context, 2), dp(context, 4), dp(context, 2), dp(context, 4));
    }

    private static Drawable createTonalPillSlotBackground(
            Context context, int fillColor, int rippleColor, int barHeightPx) {
        int radius = dp(context, PILL_RADIUS_DP);
        RippleDrawable ripple = new RippleDrawable(
                ColorStateList.valueOf(rippleColor),
                roundedShape(fillColor, radius),
                roundedShape(Color.WHITE, radius));
        int vInset = Math.max(dp(context, 2), (barHeightPx - dp(context, PILL_HEIGHT_DP)) / 2);
        return new InsetDrawable(ripple, dp(context, 2), vInset, dp(context, 2), vInset);
    }

    private static Drawable createTonalPillBackground(
            Context context, int fillColor, int rippleColor) {
        int radius = dp(context, PILL_RADIUS_DP);
        return new RippleDrawable(
                ColorStateList.valueOf(rippleColor),
                roundedShape(fillColor, radius),
                roundedShape(Color.WHITE, radius));
    }

    private static Drawable createCircularIconRipple(Context context, int rippleColor) {
        GradientDrawable mask = new GradientDrawable();
        mask.setShape(GradientDrawable.OVAL);
        mask.setColor(Color.WHITE);
        return new RippleDrawable(ColorStateList.valueOf(rippleColor), null, mask);
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static int dp(Context context, int value) {
        float density = context != null
                ? context.getResources().getDisplayMetrics().density : 1f;
        return Math.max(1, Math.round(value * density));
    }

    private static float dpFloat(Context context, float value) {
        float density = context != null
                ? context.getResources().getDisplayMetrics().density : 1f;
        return value * density;
    }

    private static void runSafely(Runnable action) {
        if (action == null) {
            return;
        }
        try {
            action.run();
        } catch (Throwable t) {
            try {
                Log.w(TAG, "candidateBar callback failed", t);
            } catch (Throwable ignored) {
                // Pure-JVM fallback.
            }
            YandexT9Diagnostics.recordError("candidateBar", t);
        }
    }

    // -------------------------------------------------------------------------
    // Public Placement & Handle
    // -------------------------------------------------------------------------

    public static final class Placement {
        private final FrameLayout host;
        private final View headerHolder;
        private final View activeSoftKeyboardView;
        private final int leftMargin;
        private final int topMargin;
        private final int width;
        private final int height;
        private final float elevation;

        private Placement(
                FrameLayout host,
                View headerHolder,
                View activeSoftKeyboardView,
                int leftMargin,
                int topMargin,
                int width,
                int height,
                float elevation) {
            this.host = host;
            this.headerHolder = headerHolder;
            this.activeSoftKeyboardView = activeSoftKeyboardView;
            this.leftMargin = leftMargin;
            this.topMargin = topMargin;
            this.width = width;
            this.height = height;
            this.elevation = elevation;
        }
    }

    public static final class Handle {
        private final CandidateBarRoot root;

        private Handle(CandidateBarRoot root) {
            this.root = root;
        }

        public void hide() {
            runSafely(() -> root.setVisibility(View.GONE));
        }

        public void close() {
            runSafely(() -> {
                root.detachHeaderObserver();
                if (root.getParent() instanceof ViewGroup) {
                    ((ViewGroup) root.getParent()).removeView(root);
                }
            });
        }
    }

    // -------------------------------------------------------------------------
    // Persistent Reused Native Candidate Bar Container
    // -------------------------------------------------------------------------

    private static final class CandidateBarRoot extends FrameLayout {
        private static final int MODE_NONE = 0;
        private static final int MODE_CANDIDATES = 1;
        private static final int MODE_NEURO = 2;
        private static final int MODE_SETUP = 3;

        private final LinearLayout candidatesRow;
        private final TextView slotLeft;
        private final View divider1;
        private final TextView slotCenter;
        private final View divider2;
        private final TextView slotRight;

        private final LinearLayout neuroRow;
        private final LinearLayout neuroPill;
        private final VectorIconView neuroSparkleIcon;
        private final TextView neuroLabel;
        private final VectorIconView neuroDismissBtn;

        private final LinearLayout setupRow;
        private final TextView setupCta;
        private final VectorIconView setupDismissBtn;

        private int activeMode = MODE_NONE;
        private ThemeTokens lastAppliedTokens;
        private int lastAppliedBarHeightPx = -1;
        private boolean lastCenterHadPill;

        private WeakReference<View> observedHeaderRef = new WeakReference<>(null);
        private WeakReference<View> lastSoftKeyboardRef = new WeakReference<>(null);
        private final int[] headerLocScratch = new int[2];
        private int lastHeaderScreenX = Integer.MIN_VALUE;
        private int lastHeaderScreenY = Integer.MIN_VALUE;
        private int lastHeaderWidth = -1;
        private int lastHeaderHeight = -1;
        private boolean resyncPending;

        private final Runnable resyncRunnable = new Runnable() {
            @Override
            public void run() {
                resyncPending = false;
                if (!isAttachedToWindow() || getVisibility() != View.VISIBLE) {
                    return;
                }
                ViewParent parent = getParent();
                if (!(parent instanceof FrameLayout)) {
                    return;
                }
                FrameLayout host = (FrameLayout) parent;
                View softKb = lastSoftKeyboardRef.get();
                Placement updated = resolvePlacement(host, softKb);
                if (updated == null) {
                    return;
                }
                boolean sizeChanged = updated.headerHolder != null
                        && (updated.headerHolder.getWidth() != lastHeaderWidth
                                || updated.headerHolder.getHeight() != lastHeaderHeight);
                ThemeTokens tokens = resolveThemeTokens(
                        host, updated.headerHolder, updated.activeSoftKeyboardView, sizeChanged);
                applyPlacementAndTheme(updated, tokens);
                reapplyActiveModeStyling(tokens, updated.height);
            }
        };

        private final View.OnLayoutChangeListener headerLayoutListener =
                new View.OnLayoutChangeListener() {
                    @Override
                    public void onLayoutChange(View v, int left, int top, int right, int bottom,
                            int oldLeft, int oldTop, int oldRight, int oldBottom) {
                        if (!isAttachedToWindow() || getVisibility() != View.VISIBLE) {
                            return;
                        }
                        v.getLocationOnScreen(headerLocScratch);
                        int w = right - left;
                        int h = bottom - top;
                        boolean boundsChanged = left != oldLeft || top != oldTop
                                || right != oldRight || bottom != oldBottom;
                        boolean screenOrSizeChanged = headerLocScratch[0] != lastHeaderScreenX
                                || headerLocScratch[1] != lastHeaderScreenY
                                || w != lastHeaderWidth
                                || h != lastHeaderHeight;
                        if (!boundsChanged && !screenOrSizeChanged) {
                            return;
                        }
                        if (!resyncPending) {
                            resyncPending = true;
                            post(resyncRunnable);
                        }
                    }
                };

        CandidateBarRoot(Context context) {
            super(context);
            setClickable(true);
            setFocusable(false);
            setOutlineProvider(null);
            setClipToPadding(true);

            // 1. Native 3-slot candidate strip.
            candidatesRow = new LinearLayout(context);
            candidatesRow.setOrientation(LinearLayout.HORIZONTAL);
            candidatesRow.setGravity(Gravity.CENTER_VERTICAL);
            int padH = dp(context, 4);
            candidatesRow.setPadding(padH, 0, padH, 0);

            slotLeft = createCandidateSlotView(context, false);
            divider1 = createDividerView(context);
            slotCenter = createCandidateSlotView(context, true);
            divider2 = createDividerView(context);
            slotRight = createCandidateSlotView(context, false);

            candidatesRow.addView(slotLeft, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
            candidatesRow.addView(divider1, new LinearLayout.LayoutParams(
                    Math.max(1, Math.round(dpFloat(context, 0.75f))),
                    dp(context, 20)));
            candidatesRow.addView(slotCenter, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT, 1.15f));
            candidatesRow.addView(divider2, new LinearLayout.LayoutParams(
                    Math.max(1, Math.round(dpFloat(context, 0.75f))),
                    dp(context, 20)));
            candidatesRow.addView(slotRight, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
            candidatesRow.setVisibility(View.GONE);
            addView(candidatesRow, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

            // 2. Native Proofread / Neurocorrect strip.
            neuroRow = new LinearLayout(context);
            neuroRow.setOrientation(LinearLayout.HORIZONTAL);
            neuroRow.setGravity(Gravity.CENTER_VERTICAL);
            neuroRow.setPadding(padH, 0, padH, 0);

            neuroPill = new LinearLayout(context);
            neuroPill.setOrientation(LinearLayout.HORIZONTAL);
            neuroPill.setGravity(Gravity.CENTER_VERTICAL);
            neuroPill.setPadding(dp(context, 12), 0, dp(context, 12), 0);
            neuroPill.setClickable(true);
            neuroPill.setFocusable(true);

            neuroSparkleIcon = new VectorIconView(context, VectorIconView.ICON_SPARKLE, dp(context, 16));
            LinearLayout.LayoutParams sparkleParams = new LinearLayout.LayoutParams(
                    dp(context, 16), dp(context, 16));
            sparkleParams.setMarginEnd(dp(context, 6));
            neuroPill.addView(neuroSparkleIcon, sparkleParams);

            neuroLabel = new TextView(context);
            neuroLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
            neuroLabel.setTypeface(TYPEFACE_MEDIUM);
            neuroLabel.setMaxLines(1);
            neuroLabel.setHorizontallyScrolling(false);
            neuroLabel.setEllipsize(TextUtils.TruncateAt.END);
            neuroLabel.setIncludeFontPadding(false);
            neuroPill.addView(neuroLabel, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            neuroRow.addView(neuroPill, new LinearLayout.LayoutParams(
                    0, dp(context, PILL_HEIGHT_DP), 1f));

            neuroDismissBtn = new VectorIconView(context, VectorIconView.ICON_CLOSE, dp(context, 16));
            neuroDismissBtn.setClickable(true);
            neuroDismissBtn.setFocusable(true);
            neuroDismissBtn.setContentDescription("Скрыть подсказку пунктуации");
            LinearLayout.LayoutParams neuroDismissParams = new LinearLayout.LayoutParams(
                    dp(context, 36), dp(context, 36));
            neuroDismissParams.setMarginStart(dp(context, 4));
            neuroRow.addView(neuroDismissBtn, neuroDismissParams);

            neuroRow.setVisibility(View.GONE);
            addView(neuroRow, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

            // 3. First-run setup banner strip (same flush header container).
            setupRow = new LinearLayout(context);
            setupRow.setOrientation(LinearLayout.HORIZONTAL);
            setupRow.setGravity(Gravity.CENTER_VERTICAL);
            setupRow.setPadding(padH, 0, padH, 0);

            setupCta = new TextView(context);
            setupCta.setText("Установить Yandex T9 (RU + EN)");
            setupCta.setTypeface(TYPEFACE_MEDIUM);
            setupCta.setGravity(Gravity.CENTER);
            setupCta.setMaxLines(1);
            setupCta.setHorizontallyScrolling(false);
            setupCta.setEllipsize(TextUtils.TruncateAt.END);
            setupCta.setIncludeFontPadding(false);
            setupCta.setPadding(dp(context, 12), 0, dp(context, 12), 0);
            setupCta.setAutoSizeTextTypeUniformWithConfiguration(
                    11, 14, 1, TypedValue.COMPLEX_UNIT_SP);
            setupCta.setClickable(true);
            setupCta.setFocusable(true);
            setupRow.addView(setupCta, new LinearLayout.LayoutParams(
                    0, dp(context, PILL_HEIGHT_DP), 1f));

            setupDismissBtn = new VectorIconView(context, VectorIconView.ICON_CLOSE, dp(context, 16));
            setupDismissBtn.setClickable(true);
            setupDismissBtn.setFocusable(true);
            setupDismissBtn.setContentDescription("Скрыть баннер Yandex T9");
            LinearLayout.LayoutParams setupDismissParams = new LinearLayout.LayoutParams(
                    dp(context, 36), dp(context, 36));
            setupDismissParams.setMarginStart(dp(context, 4));
            setupRow.addView(setupDismissBtn, setupDismissParams);

            setupRow.setVisibility(View.GONE);
            addView(setupRow, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }

        private static TextView createCandidateSlotView(Context context, boolean isCenter) {
            TextView tv = new TextView(context);
            tv.setGravity(Gravity.CENTER);
            tv.setTypeface(isCenter ? TYPEFACE_MEDIUM : TYPEFACE_REGULAR);
            tv.setMaxLines(1);
            tv.setHorizontallyScrolling(false);
            tv.setEllipsize(TextUtils.TruncateAt.END);
            tv.setIncludeFontPadding(false);
            int padH = dp(context, 6);
            tv.setPadding(padH, 0, padH, 0);
            tv.setAutoSizeTextTypeUniformWithConfiguration(
                    12, isCenter ? 16 : 15, 1, TypedValue.COMPLEX_UNIT_SP);
            tv.setClickable(true);
            tv.setFocusable(true);
            return tv;
        }

        private static View createDividerView(Context context) {
            View divider = new View(context);
            divider.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            return divider;
        }

        void applyPlacementAndTheme(Placement placement, ThemeTokens tokens) {
            lastSoftKeyboardRef = new WeakReference<>(placement.activeSoftKeyboardView);
            attachHeaderObserver(placement.headerHolder);
            if (placement.headerHolder != null) {
                placement.headerHolder.getLocationOnScreen(headerLocScratch);
                lastHeaderScreenX = headerLocScratch[0];
                lastHeaderScreenY = headerLocScratch[1];
                lastHeaderWidth = placement.headerHolder.getWidth();
                lastHeaderHeight = placement.headerHolder.getHeight();
            }

            ViewGroup.LayoutParams rawParams = getLayoutParams();
            if (rawParams instanceof FrameLayout.LayoutParams) {
                FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) rawParams;
                boolean changed = lp.width != placement.width
                        || lp.height != placement.height
                        || lp.leftMargin != placement.leftMargin
                        || lp.topMargin != placement.topMargin
                        || lp.gravity != (Gravity.TOP | Gravity.LEFT);
                if (changed) {
                    lp.width = placement.width;
                    lp.height = placement.height;
                    lp.leftMargin = placement.leftMargin;
                    lp.topMargin = placement.topMargin;
                    lp.gravity = Gravity.TOP | Gravity.LEFT;
                    setLayoutParams(lp);
                }
            }

            if (Math.abs(getElevation() - placement.elevation) > 0.01f) {
                setElevation(placement.elevation);
            }
            setOutlineProvider(null);

            if (lastAppliedTokens == null
                    || lastAppliedTokens.surfaceColor != tokens.surfaceColor
                    || lastAppliedTokens.surfaceDrawable != tokens.surfaceDrawable) {
                if (tokens.surfaceDrawable != null) {
                    Drawable copy = cloneDrawable(tokens.surfaceDrawable, getResources());
                    if (copy != null) {
                        setBackground(copy);
                    } else {
                        setBackgroundColor(tokens.surfaceColor);
                    }
                } else {
                    setBackgroundColor(tokens.surfaceColor);
                }
            }

            if (lastAppliedBarHeightPx != placement.height) {
                int dividerHeight = Math.max(dp(getContext(), 14),
                        Math.round(placement.height * 0.45f));
                updateDividerHeight(divider1, dividerHeight);
                updateDividerHeight(divider2, dividerHeight);
            }
        }

        private static void updateDividerHeight(View divider, int targetHeight) {
            ViewGroup.LayoutParams lp = divider.getLayoutParams();
            if (lp != null && lp.height != targetHeight) {
                lp.height = targetHeight;
                divider.setLayoutParams(lp);
            }
        }

        void bindCandidates(
                List<SlotEntry> entries,
                String verbatimTyped,
                boolean willAutocorrect,
                String neuroOriginal,
                String neuroCorrected,
                ThemeTokens tokens,
                int barHeightPx,
                Listener listener) {
            if (neuroCorrected != null && !neuroCorrected.isEmpty()
                    && neuroOriginal != null && !neuroOriginal.isEmpty()
                    && !neuroOriginal.equals(neuroCorrected)) {
                activeMode = MODE_NEURO;
                candidatesRow.setVisibility(View.GONE);
                setupRow.setVisibility(View.GONE);
                neuroRow.setVisibility(View.VISIBLE);

                applyNeuroStyling(tokens);
                setTextIfChanged(neuroLabel, neuroCorrected);
                neuroPill.setContentDescription("Исправить пунктуацию: " + neuroCorrected);
                neuroPill.setOnClickListener(v -> {
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                    runSafely(() -> {
                        if (listener != null) {
                            listener.onNeurocorrectClicked(neuroOriginal, neuroCorrected);
                        }
                    });
                });
                neuroDismissBtn.setOnClickListener(v -> {
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                    runSafely(() -> {
                        if (listener != null) {
                            listener.onNeurocorrectDismissed();
                        }
                    });
                });
                lastAppliedTokens = tokens;
                lastAppliedBarHeightPx = barHeightPx;
                return;
            }

            activeMode = MODE_CANDIDATES;
            neuroRow.setVisibility(View.GONE);
            setupRow.setVisibility(View.GONE);
            candidatesRow.setVisibility(View.VISIBLE);

            SlotEntry centerEntry = entries.get(0);
            SlotEntry leftEntry = null;
            SlotEntry rightEntry = null;

            boolean hasVerbatim = verbatimTyped != null && !verbatimTyped.isEmpty();
            boolean centerHasPill = willAutocorrect && hasVerbatim
                    && !verbatimTyped.equals(centerEntry.text);

            if (centerHasPill) {
                leftEntry = new SlotEntry(-1, verbatimTyped);
                // Pick first distinct suggestion not matching center or verbatim.
                for (int i = 1; i < entries.size(); i++) {
                    SlotEntry cand = entries.get(i);
                    if (!cand.text.equals(verbatimTyped)
                            && !cand.text.equals(centerEntry.text)) {
                        rightEntry = cand;
                        break;
                    }
                }
            } else {
                if (entries.size() >= 2) {
                    leftEntry = entries.get(1);
                }
                if (entries.size() >= 3) {
                    rightEntry = entries.get(2);
                }
            }

            applyCandidateStyling(tokens, barHeightPx, centerHasPill);
            bindSlot(slotLeft, leftEntry, listener);
            bindSlot(slotCenter, centerEntry, listener);
            bindSlot(slotRight, rightEntry, listener);

            boolean showDividers = !centerHasPill;
            divider1.setVisibility(
                    showDividers && leftEntry != null && centerEntry != null
                            ? View.VISIBLE : View.GONE);
            divider2.setVisibility(
                    showDividers && centerEntry != null && rightEntry != null
                            ? View.VISIBLE : View.GONE);

            lastAppliedTokens = tokens;
            lastAppliedBarHeightPx = barHeightPx;
            lastCenterHadPill = centerHasPill;
        }

        void bindSetupBanner(ThemeTokens tokens, Listener listener) {
            activeMode = MODE_SETUP;
            candidatesRow.setVisibility(View.GONE);
            neuroRow.setVisibility(View.GONE);
            setupRow.setVisibility(View.VISIBLE);

            applySetupStyling(tokens);
            setupCta.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                runSafely(() -> {
                    if (listener != null) {
                        listener.onSetupDownloadClicked();
                    }
                });
            });
            setupDismissBtn.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                runSafely(() -> {
                    if (listener != null) {
                        listener.onSetupBannerDismissed();
                    }
                });
            });
            lastAppliedTokens = tokens;
        }

        void reapplyActiveModeStyling(ThemeTokens tokens, int barHeightPx) {
            if (activeMode == MODE_CANDIDATES) {
                applyCandidateStylingForce(tokens, barHeightPx, lastCenterHadPill);
            } else if (activeMode == MODE_NEURO) {
                applyNeuroStylingForce(tokens);
            } else if (activeMode == MODE_SETUP) {
                applySetupStylingForce(tokens);
            }
            lastAppliedTokens = tokens;
            lastAppliedBarHeightPx = barHeightPx;
        }

        private void applyCandidateStyling(ThemeTokens tokens, int barHeightPx, boolean centerHasPill) {
            boolean themeChanged = lastAppliedTokens == null
                    || !lastAppliedTokens.sameVisualPalette(tokens);
            boolean heightChanged = lastAppliedBarHeightPx != barHeightPx;
            boolean pillChanged = lastCenterHadPill != centerHasPill;
            if (themeChanged || heightChanged || pillChanged || slotCenter.getBackground() == null) {
                applyCandidateStylingForce(tokens, barHeightPx, centerHasPill);
            }
        }

        private void applyCandidateStylingForce(
                ThemeTokens tokens, int barHeightPx, boolean centerHasPill) {
            Context ctx = getContext();
            slotLeft.setTextColor(tokens.primaryText);
            slotLeft.setBackground(createFlatSlotBackground(ctx, tokens.rippleColor));
            slotRight.setTextColor(tokens.primaryText);
            slotRight.setBackground(createFlatSlotBackground(ctx, tokens.rippleColor));

            if (centerHasPill) {
                slotCenter.setTextColor(tokens.tonalPillText);
                slotCenter.setBackground(createTonalPillSlotBackground(
                        ctx, tokens.tonalPillBg, tokens.rippleColor, barHeightPx));
            } else {
                slotCenter.setTextColor(tokens.primaryText);
                slotCenter.setBackground(createFlatSlotBackground(ctx, tokens.rippleColor));
            }
            divider1.setBackgroundColor(tokens.dividerColor);
            divider2.setBackgroundColor(tokens.dividerColor);
        }

        private void applyNeuroStyling(ThemeTokens tokens) {
            if (lastAppliedTokens == null
                    || !lastAppliedTokens.sameVisualPalette(tokens)
                    || neuroPill.getBackground() == null) {
                applyNeuroStylingForce(tokens);
            }
        }

        private void applyNeuroStylingForce(ThemeTokens tokens) {
            Context ctx = getContext();
            neuroPill.setBackground(createTonalPillBackground(
                    ctx, tokens.tonalPillBg, tokens.rippleColor));
            neuroSparkleIcon.setIconColor(tokens.accentColor);
            neuroLabel.setTextColor(tokens.tonalPillText);
            neuroDismissBtn.setIconColor(tokens.secondaryText);
            neuroDismissBtn.setBackground(createCircularIconRipple(ctx, tokens.rippleColor));
        }

        private void applySetupStyling(ThemeTokens tokens) {
            if (lastAppliedTokens == null
                    || !lastAppliedTokens.sameVisualPalette(tokens)
                    || setupCta.getBackground() == null) {
                applySetupStylingForce(tokens);
            }
        }

        private void applySetupStylingForce(ThemeTokens tokens) {
            Context ctx = getContext();
            setupCta.setTextColor(tokens.tonalPillText);
            setupCta.setBackground(createTonalPillBackground(
                    ctx, tokens.tonalPillBg, tokens.rippleColor));
            setupDismissBtn.setIconColor(tokens.secondaryText);
            setupDismissBtn.setBackground(createCircularIconRipple(ctx, tokens.rippleColor));
        }

        private static void bindSlot(TextView slot, SlotEntry entry, Listener listener) {
            if (entry == null || entry.text == null || entry.text.isEmpty()) {
                slot.setVisibility(View.GONE);
                slot.setOnClickListener(null);
                return;
            }
            slot.setVisibility(View.VISIBLE);
            setTextIfChanged(slot, entry.text);
            slot.setContentDescription("Подсказка " + entry.text);
            final int slotIndex = entry.index;
            final String slotText = entry.text;
            slot.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                runSafely(() -> {
                    if (listener != null) {
                        listener.onCandidateClicked(slotIndex, slotText);
                    }
                });
            });
        }

        private static void setTextIfChanged(TextView tv, String text) {
            CharSequence current = tv.getText();
            if (current == null || !text.equals(current.toString())) {
                tv.setText(text);
            }
        }

        private void attachHeaderObserver(View headerHolder) {
            View prev = observedHeaderRef.get();
            if (prev == headerHolder) {
                return;
            }
            detachHeaderObserver();
            if (headerHolder != null) {
                headerHolder.addOnLayoutChangeListener(headerLayoutListener);
                observedHeaderRef = new WeakReference<>(headerHolder);
            }
        }

        void detachHeaderObserver() {
            removeCallbacks(resyncRunnable);
            resyncPending = false;
            View prev = observedHeaderRef.get();
            if (prev != null) {
                prev.removeOnLayoutChangeListener(headerLayoutListener);
            }
            observedHeaderRef.clear();
        }

        @Override
        protected void onDetachedFromWindow() {
            detachHeaderObserver();
            super.onDetachedFromWindow();
        }
    }

    // -------------------------------------------------------------------------
    // Path-Drawn Vector Icons (Zero Emoji / Font Dependency)
    // -------------------------------------------------------------------------

    private static final class VectorIconView extends View {
        static final int ICON_SPARKLE = 1;
        static final int ICON_CLOSE = 2;

        private final int iconType;
        private final int iconSizePx;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private float lastBuiltW = -1f;
        private float lastBuiltH = -1f;

        VectorIconView(Context context, int iconType, int iconSizePx) {
            super(context);
            this.iconType = iconType;
            this.iconSizePx = Math.max(1, iconSizePx);
            if (iconType == ICON_SPARKLE) {
                paint.setStyle(Paint.Style.FILL);
            } else {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeCap(Paint.Cap.ROUND);
                paint.setStrokeJoin(Paint.Join.ROUND);
            }
        }

        void setIconColor(int color) {
            if (paint.getColor() != color) {
                paint.setColor(color);
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth();
            float h = getHeight();
            if (w <= 0f || h <= 0f) {
                return;
            }
            if (w != lastBuiltW || h != lastBuiltH) {
                rebuildPath(w, h);
                lastBuiltW = w;
                lastBuiltH = h;
            }
            canvas.drawPath(path, paint);
        }

        private void rebuildPath(float viewW, float viewH) {
            path.reset();
            float size = Math.min(iconSizePx, Math.min(viewW, viewH));
            float left = (viewW - size) * 0.5f;
            float top = (viewH - size) * 0.5f;
            float scale = size / 24f;

            if (iconType == ICON_SPARKLE) {
                // Material 3 Proofread 4-point primary star + companion corner sparkle (24x24 grid).
                addFourPointStar(path, left, top, scale, 10.5f, 13.0f, 8.5f);
                addFourPointStar(path, left, top, scale, 18.8f, 5.2f, 3.4f);
            } else {
                paint.setStrokeWidth(Math.max(1.5f, 2.0f * scale));
                path.moveTo(left + 6f * scale, top + 6f * scale);
                path.lineTo(left + 18f * scale, top + 18f * scale);
                path.moveTo(left + 18f * scale, top + 6f * scale);
                path.lineTo(left + 6f * scale, top + 18f * scale);
            }
        }

        private static void addFourPointStar(
                Path out, float ox, float oy, float s, float cx, float cy, float r) {
            float k = r * 0.30f;
            out.moveTo(ox + cx * s, oy + (cy - r) * s);
            out.cubicTo(
                    ox + cx * s, oy + (cy - k) * s,
                    ox + (cx + k) * s, oy + cy * s,
                    ox + (cx + r) * s, oy + cy * s);
            out.cubicTo(
                    ox + (cx + k) * s, oy + cy * s,
                    ox + cx * s, oy + (cy + k) * s,
                    ox + cx * s, oy + (cy + r) * s);
            out.cubicTo(
                    ox + cx * s, oy + (cy + k) * s,
                    ox + (cx - k) * s, oy + cy * s,
                    ox + (cx - r) * s, oy + cy * s);
            out.cubicTo(
                    ox + (cx - k) * s, oy + cy * s,
                    ox + cx * s, oy + (cy - k) * s,
                    ox + cx * s, oy + (cy - r) * s);
            out.close();
        }
    }

    // -------------------------------------------------------------------------
    // Polished Native Tapered Swipe Trail
    // -------------------------------------------------------------------------

    private static final class SwipeTrailView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path segmentPath = new Path();
        private final List<YandexT9ProtoModels.TouchPoint> visiblePoints =
                new ArrayList<>(MAX_TRAIL_POINTS);
        private final float minStrokePx;
        private final float maxStrokePx;
        private int baseRgb;
        private boolean fadingOut;

        SwipeTrailView(Context context, int color) {
            super(context);
            setClickable(false);
            setFocusable(false);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            minStrokePx = Math.max(1f, dpFloat(context, 1.5f));
            maxStrokePx = Math.max(minStrokePx + 1f, dpFloat(context, 7.5f));
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            baseRgb = color & 0x00FFFFFF;
        }

        void setTrailColor(int color) {
            int rgb = color & 0x00FFFFFF;
            if (baseRgb != rgb) {
                baseRgb = rgb;
                invalidate();
            }
        }

        void setPoints(List<YandexT9ProtoModels.TouchPoint> rawPoints) {
            if (fadingOut) {
                animate().cancel();
                fadingOut = false;
            }
            if (getAlpha() < 1f) {
                setAlpha(1f);
            }
            if (getVisibility() != View.VISIBLE) {
                setVisibility(View.VISIBLE);
            }
            visiblePoints.clear();
            if (rawPoints != null && rawPoints.size() >= 2) {
                int total = rawPoints.size();
                int newestTs = rawPoints.get(total - 1).timestampMs;
                int startIdx = Math.max(0, total - MAX_TRAIL_POINTS);
                while (startIdx < total - 2
                        && (newestTs - rawPoints.get(startIdx).timestampMs) > TRAIL_WINDOW_MS) {
                    startIdx++;
                }
                for (int i = startIdx; i < total; i++) {
                    visiblePoints.add(rawPoints.get(i));
                }
            }
            invalidate();
        }

        void fadeOutAndClear() {
            if (visiblePoints.isEmpty()) {
                cancelAndClearImmediately();
                return;
            }
            if (!isAttachedToWindow()) {
                cancelAndClearImmediately();
                return;
            }
            if (fadingOut) {
                return;
            }
            fadingOut = true;
            animate().cancel();
            animate()
                    .alpha(0f)
                    .setDuration(TRAIL_FADE_OUT_MS)
                    .withEndAction(() -> {
                        if (fadingOut) {
                            fadingOut = false;
                            visiblePoints.clear();
                            setVisibility(View.GONE);
                            setAlpha(1f);
                        }
                    })
                    .start();
        }

        void cancelAndClearImmediately() {
            animate().cancel();
            fadingOut = false;
            visiblePoints.clear();
            setAlpha(1f);
            setVisibility(View.GONE);
            invalidate();
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            return false;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            int count = visiblePoints.size();
            if (count < 2) {
                return;
            }
            int newestTs = visiblePoints.get(count - 1).timestampMs;
            float invCount = 1f / (count - 1);

            YandexT9ProtoModels.TouchPoint p0 = visiblePoints.get(0);
            YandexT9ProtoModels.TouchPoint p1 = visiblePoints.get(1);

            if (count == 2) {
                drawTaperedSegment(canvas, p0.x, p0.y, p1.x, p1.y, p1.x, p1.y, false, 1f);
                return;
            }

            float prevX = p0.x;
            float prevY = p0.y;
            float firstMidX = (p0.x + p1.x) * 0.5f;
            float firstMidY = (p0.y + p1.y) * 0.5f;
            float t0 = computeProgress(0, invCount, newestTs, p0.timestampMs);
            drawTaperedSegment(canvas, prevX, prevY, firstMidX, firstMidY, firstMidX, firstMidY,
                    false, t0);
            prevX = firstMidX;
            prevY = firstMidY;

            for (int i = 1; i < count - 1; i++) {
                YandexT9ProtoModels.TouchPoint curr = visiblePoints.get(i);
                YandexT9ProtoModels.TouchPoint next = visiblePoints.get(i + 1);
                float nextMidX = (curr.x + next.x) * 0.5f;
                float nextMidY = (curr.y + next.y) * 0.5f;
                float t = computeProgress(i, invCount, newestTs, curr.timestampMs);
                drawTaperedSegment(canvas, prevX, prevY, curr.x, curr.y, nextMidX, nextMidY,
                        true, t);
                prevX = nextMidX;
                prevY = nextMidY;
            }

            YandexT9ProtoModels.TouchPoint last = visiblePoints.get(count - 1);
            drawTaperedSegment(canvas, prevX, prevY, last.x, last.y, last.x, last.y, false, 1f);
        }

        private float computeProgress(int index, float invCount, int newestTs, int pointTs) {
            float indexProgress = index * invCount;
            int age = Math.max(0, newestTs - pointTs);
            float timeProgress = Math.max(0f, 1f - (age / (float) TRAIL_WINDOW_MS));
            return Math.max(0f, Math.min(1f, indexProgress * 0.65f + timeProgress * 0.35f));
        }

        private void drawTaperedSegment(
                Canvas canvas,
                float startX, float startY,
                float ctrlX, float ctrlY,
                float endX, float endY,
                boolean quadratic,
                float progress) {
            int alpha = Math.round(TRAIL_MAX_ALPHA * progress);
            if (alpha <= 2) {
                return;
            }
            paint.setColor(baseRgb | (alpha << 24));
            paint.setStrokeWidth(minStrokePx + (maxStrokePx - minStrokePx) * progress);
            segmentPath.reset();
            segmentPath.moveTo(startX, startY);
            if (quadratic) {
                segmentPath.quadTo(ctrlX, ctrlY, endX, endY);
            } else {
                segmentPath.lineTo(endX, endY);
            }
            canvas.drawPath(segmentPath, paint);
        }
    }

    // -------------------------------------------------------------------------
    // API-Guarded Helpers (API 26 NewApi Lint & ART Verifier Safe)
    // -------------------------------------------------------------------------

    private static final class Api29ColorFilterHelper {
        private Api29ColorFilterHelper() {
        }

        static Integer extractBlendModeColor(ColorFilter filter) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                    && filter instanceof BlendModeColorFilter) {
                return ((BlendModeColorFilter) filter).getColor();
            }
            return null;
        }
    }

    private static final class Api31ColorHelper {
        private Api31ColorHelper() {
        }

        static Integer getSystemAccent(Context context, boolean isDarkSurface) {
            if (context != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    int resId = isDarkSurface
                            ? android.R.color.system_accent1_200
                            : android.R.color.system_accent1_600;
                    return context.getColor(resId);
                } catch (Throwable ignored) {
                    return null;
                }
            }
            return null;
        }
    }

    // -------------------------------------------------------------------------
    // Internal Value Objects
    // -------------------------------------------------------------------------

    private static final class SlotEntry {
        final int index;
        final String text;

        SlotEntry(int index, String text) {
            this.index = index;
            this.text = text;
        }
    }

    private static final class HeaderInsets {
        static final HeaderInsets ZERO = new HeaderInsets(0, 0);
        final int leftInset;
        final int rightInset;

        HeaderInsets(int leftInset, int rightInset) {
            this.leftInset = leftInset;
            this.rightInset = rightInset;
        }
    }

    private static final class HeaderIconInfo {
        final int visualLeft;
        final int visualRight;
        final int visualCenter;
        final boolean isLeftExplicit;
        final boolean isRightMic;
        final boolean isImageView;

        HeaderIconInfo(
                int visualLeft,
                int visualRight,
                int visualCenter,
                boolean isLeftExplicit,
                boolean isRightMic,
                boolean isImageView) {
            this.visualLeft = visualLeft;
            this.visualRight = visualRight;
            this.visualCenter = visualCenter;
            this.isLeftExplicit = isLeftExplicit;
            this.isRightMic = isRightMic;
            this.isImageView = isImageView;
        }
    }

    private static final class SurfaceSample {
        final Drawable headerDrawable;
        final boolean headerOpaque;
        final int surfaceColor;

        SurfaceSample(Drawable headerDrawable, boolean headerOpaque, int surfaceColor) {
            this.headerDrawable = headerDrawable;
            this.headerOpaque = headerOpaque;
            this.surfaceColor = surfaceColor;
        }
    }

    private static final class ThemeTokens {
        final Drawable surfaceDrawable;
        final int surfaceColor;
        final int primaryText;
        final int secondaryText;
        final int accentColor;
        final int tonalPillBg;
        final int tonalPillText;
        final int dividerColor;
        final int rippleColor;

        ThemeTokens(
                Drawable surfaceDrawable,
                int surfaceColor,
                int primaryText,
                int secondaryText,
                int accentColor,
                int tonalPillBg,
                int tonalPillText,
                int dividerColor,
                int rippleColor) {
            this.surfaceDrawable = surfaceDrawable;
            this.surfaceColor = surfaceColor;
            this.primaryText = primaryText;
            this.secondaryText = secondaryText;
            this.accentColor = accentColor;
            this.tonalPillBg = tonalPillBg;
            this.tonalPillText = tonalPillText;
            this.dividerColor = dividerColor;
            this.rippleColor = rippleColor;
        }

        boolean sameVisualPalette(ThemeTokens other) {
            return other != null
                    && surfaceColor == other.surfaceColor
                    && primaryText == other.primaryText
                    && secondaryText == other.secondaryText
                    && accentColor == other.accentColor
                    && tonalPillBg == other.tonalPillBg
                    && tonalPillText == other.tonalPillText
                    && dividerColor == other.dividerColor
                    && rippleColor == other.rippleColor;
        }
    }

    private static final class ThemeTokensCache {
        final int headerIdentity;
        final int uiModeNight;
        final int headerWidth;
        final ThemeTokens tokens;

        ThemeTokensCache(
                int headerIdentity,
                int uiModeNight,
                int headerWidth,
                ThemeTokens tokens) {
            this.headerIdentity = headerIdentity;
            this.uiModeNight = uiModeNight;
            this.headerWidth = headerWidth;
            this.tokens = tokens;
        }
    }
}
