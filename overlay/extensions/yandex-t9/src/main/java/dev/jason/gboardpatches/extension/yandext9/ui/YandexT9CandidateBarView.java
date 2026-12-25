package dev.jason.gboardpatches.extension.yandext9.ui;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

import dev.jason.gboardpatches.extension.yandext9.diagnostics.YandexT9Diagnostics;
import dev.jason.gboardpatches.extension.yandext9.engine.YandexT9ProtoModels;

/**
 * Renders the Yandex T9 candidate strip, first-run setup banner, and optional swipe trail overlay
 * atop Gboard's keyboard panel inside its {@code InputView} {@link FrameLayout}.
 */
public final class YandexT9CandidateBarView {
    private static final String TAG = "YandexT9CandidateBar";
    public static final String BAR_TAG = "gboard-patches-yandex-t9-bar";
    public static final String SWIPE_TRAIL_TAG = "gboard-patches-yandex-t9-swipe-trail";

    private static final int BAR_HEIGHT_DP = 44;
    private static final int MIN_BODY_SOFT_KEYBOARD_HEIGHT_DP = 88;
    private static final int MAX_CANDIDATE_CHIPS = 5;
    private static final int MAX_NEURO_PREVIEW_CHARS = 28;

    private YandexT9CandidateBarView() {
    }

    public interface Listener {
        void onCandidateClicked(int index, String text);

        void onNeurocorrectClicked(String originalSentence, String correctedSentence);

        void onSettingsClicked();

        void onSetupDownloadClicked();

        void onSetupBannerDismissed();
    }

    public static Placement resolvePlacement(View inputView) {
        return resolvePlacement(inputView, null);
    }

    public static Placement resolvePlacement(View inputView, View activeSoftKeyboardView) {
        if (!(inputView instanceof FrameLayout)) {
            YandexT9Diagnostics.recordBypass(
                    YandexT9Diagnostics.BYPASS_BAR_PLACEMENT_NULL,
                    inputView == null ? "inputView=null" : ("inputView=" + inputView.getClass().getSimpleName()));
            return null;
        }
        FrameLayout host = (FrameLayout) inputView;
        if (host.getWidth() <= 0 || host.getHeight() <= 0 || !host.isAttachedToWindow()) {
            YandexT9Diagnostics.recordBypass(
                    YandexT9Diagnostics.BYPASS_BAR_PLACEMENT_NULL,
                    "host=" + host.getWidth() + "x" + host.getHeight() + " attached=" + host.isAttachedToWindow());
            return null;
        }
        int[] hostLocation = new int[2];
        host.getLocationOnScreen(hostLocation);
        Context context = host.getContext();
        int keyboardTop = findKeyboardPanelTop(
                host, host, hostLocation[1], Integer.MAX_VALUE, 0);
        if (keyboardTop != Integer.MAX_VALUE) {
            int topMargin = Math.max(0, keyboardTop - hostLocation[1] + dp(context, 4));
            return new Placement(host, topMargin);
        }

        // Fallback 1: use caller-supplied attached body SoftKeyboardView screen top.
        Placement softFallback = resolveFromSoftKeyboardView(host, hostLocation[1], activeSoftKeyboardView);
        if (softFallback != null) {
            return softFallback;
        }

        // Fallback 2: locate an attached body SoftKeyboardView inside host.
        View discoveredBody = findAttachedBodySoftKeyboardView(host, context, 0);
        softFallback = resolveFromSoftKeyboardView(host, hostLocation[1], discoveredBody);
        if (softFallback != null) {
            return softFallback;
        }

        // Fallback 3: relaxed panel search for large bottom nav insets (>48dp) or floating mode.
        int relaxedTop = findKeyboardPanelTopRelaxed(
                host, host, hostLocation[1], Integer.MAX_VALUE, 0);
        if (relaxedTop != Integer.MAX_VALUE) {
            int topMargin = Math.max(0, relaxedTop - hostLocation[1] + dp(context, 4));
            return new Placement(host, topMargin);
        }

        YandexT9Diagnostics.recordBypass(
                YandexT9Diagnostics.BYPASS_BAR_PLACEMENT_NULL,
                "keyboardTop=MAX host=" + host.getWidth() + "x" + host.getHeight()
                        + " softKb=" + (activeSoftKeyboardView == null ? "null"
                        : activeSoftKeyboardView.getWidth() + "x" + activeSoftKeyboardView.getHeight()));
        return null;
    }

    private static Placement resolveFromSoftKeyboardView(FrameLayout host, int hostScreenTop,
            View softKeyboardView) {
        if (softKeyboardView == null || !softKeyboardView.isAttachedToWindow()
                || softKeyboardView.getVisibility() != View.VISIBLE) {
            return null;
        }
        Context context = host.getContext();
        if (softKeyboardView.getHeight() < dp(context, MIN_BODY_SOFT_KEYBOARD_HEIGHT_DP)) {
            return null;
        }
        int[] softLoc = new int[2];
        softKeyboardView.getLocationOnScreen(softLoc);
        int relTop = softLoc[1] - hostScreenTop;
        int hostHeight = host.getHeight();
        if (relTop < 0 || relTop >= hostHeight) {
            return null;
        }
        int barHeightPx = dp(context, BAR_HEIGHT_DP);
        int topMargin = relTop >= barHeightPx
                ? Math.max(0, relTop - barHeightPx)
                : Math.max(0, relTop);
        return new Placement(host, topMargin);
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
                View found = findAttachedBodySoftKeyboardView(group.getChildAt(i), context, depth + 1);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    public static Handle showCandidates(
            Placement placement,
            List<YandexT9ProtoModels.SuggestionItem> suggestions,
            boolean willAutocorrect,
            String neuroOriginal,
            String neuroCorrected,
            Listener listener) {
        if (placement == null || placement.host == null) {
            return null;
        }
        FrameLayout host = placement.host;
        Context context = host.getContext();
        Palette palette = Palette.from(context);

        LinearLayout root = createRootBar(context, palette);
        HorizontalScrollView scroll = new HorizontalScrollView(context);
        scroll.setFillViewport(true);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);

        LinearLayout chipsRow = new LinearLayout(context);
        chipsRow.setOrientation(LinearLayout.HORIZONTAL);
        chipsRow.setGravity(Gravity.CENTER_VERTICAL);
        chipsRow.setPadding(dp(context, 4), 0, dp(context, 4), 0);

        boolean hasNeuro = neuroOriginal != null && !neuroOriginal.isEmpty()
                && neuroCorrected != null && !neuroCorrected.isEmpty()
                && !neuroOriginal.equals(neuroCorrected);
        if (hasNeuro) {
            TextView neuroChip = createNeuroChip(
                    context, palette, neuroOriginal, neuroCorrected, listener);
            LinearLayout.LayoutParams neuroParams = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(context, 34));
            neuroParams.setMarginEnd(dp(context, 6));
            chipsRow.addView(neuroChip, neuroParams);
        }

        if (suggestions != null) {
            int limit = Math.min(MAX_CANDIDATE_CHIPS, suggestions.size());
            for (int i = 0; i < limit; i++) {
                YandexT9ProtoModels.SuggestionItem item = suggestions.get(i);
                if (item == null || item.text == null || item.text.isEmpty()) {
                    continue;
                }
                boolean highlight = (i == 0 && willAutocorrect);
                TextView chip = createCandidateChip(
                        context, palette, i, item.text, highlight, listener);
                LinearLayout.LayoutParams chipParams = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, dp(context, 34));
                chipParams.setMarginEnd(dp(context, 6));
                chipsRow.addView(chip, chipParams);
            }
        }

        scroll.addView(chipsRow, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout.LayoutParams scrollParams = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        root.addView(scroll, scrollParams);

        TextView settingsBtn = createIconButton(
                context, palette, "\u2699", "Настройки Yandex T9",
                () -> {
                    if (listener != null) {
                        listener.onSettingsClicked();
                    }
                });
        LinearLayout.LayoutParams settingsParams = new LinearLayout.LayoutParams(
                dp(context, 36), dp(context, 36));
        settingsParams.setMarginStart(dp(context, 4));
        root.addView(settingsBtn, settingsParams);

        return attachBar(host, placement.topMargin, root);
    }

    public static Handle showSetupBanner(Placement placement, Listener listener) {
        if (placement == null || placement.host == null) {
            return null;
        }
        FrameLayout host = placement.host;
        Context context = host.getContext();
        Palette palette = Palette.from(context);

        LinearLayout root = createRootBar(context, palette);

        TextView downloadCta = new TextView(context);
        downloadCta.setText("Скачать Yandex T9 (RU + EN)");
        downloadCta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        downloadCta.setTypeface(Typeface.DEFAULT_BOLD);
        downloadCta.setTextColor(palette.accentText);
        downloadCta.setGravity(Gravity.CENTER);
        downloadCta.setSingleLine(true);
        downloadCta.setEllipsize(TextUtils.TruncateAt.END);
        downloadCta.setPadding(dp(context, 14), 0, dp(context, 14), 0);
        downloadCta.setBackground(rounded(palette.accentChipBg, dp(context, 18), palette.accentBorder, dp(context, 1)));
        downloadCta.setClickable(true);
        downloadCta.setFocusable(true);
        downloadCta.setOnClickListener(v -> runSafely(() -> {
            if (listener != null) {
                listener.onSetupDownloadClicked();
            }
        }));
        LinearLayout.LayoutParams ctaParams = new LinearLayout.LayoutParams(
                0, dp(context, 34), 1f);
        root.addView(downloadCta, ctaParams);

        TextView dismissBtn = createIconButton(
                context, palette, "\u2715", "Скрыть баннер Yandex T9",
                () -> {
                    if (listener != null) {
                        listener.onSetupBannerDismissed();
                    }
                });
        LinearLayout.LayoutParams dismissParams = new LinearLayout.LayoutParams(
                dp(context, 36), dp(context, 36));
        dismissParams.setMarginStart(dp(context, 6));
        root.addView(dismissBtn, dismissParams);

        return attachBar(host, placement.topMargin, root);
    }

    public static void removeFrom(FrameLayout host) {
        if (host == null) {
            return;
        }
        for (int index = host.getChildCount() - 1; index >= 0; index--) {
            View child = host.getChildAt(index);
            if (child != null && BAR_TAG.equals(child.getTag())) {
                host.removeViewAt(index);
            }
        }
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
                trailView.clear();
            }
            return;
        }
        if (trailView == null) {
            Context context = host.getContext();
            trailView = new SwipeTrailView(context, Palette.from(context).trailColor);
            trailView.setTag(SWIPE_TRAIL_TAG);
            FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            host.addView(trailView, params);
            trailView.bringToFront();
        }
        trailView.setPoints(points);
    }

    public static void clearSwipeTrail(View softKeyboardView) {
        if (!(softKeyboardView instanceof FrameLayout)) {
            return;
        }
        FrameLayout host = (FrameLayout) softKeyboardView;
        for (int index = host.getChildCount() - 1; index >= 0; index--) {
            View child = host.getChildAt(index);
            if (child != null && SWIPE_TRAIL_TAG.equals(child.getTag())) {
                host.removeViewAt(index);
            }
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

    private static LinearLayout createRootBar(Context context, Palette palette) {
        LinearLayout root = new LinearLayout(context);
        root.setTag(BAR_TAG);
        root.setOrientation(LinearLayout.HORIZONTAL);
        root.setGravity(Gravity.CENTER_VERTICAL);
        root.setPadding(dp(context, 6), dp(context, 3), dp(context, 6), dp(context, 3));
        root.setBackground(rounded(palette.barSurface, dp(context, 22), palette.barBorder, dp(context, 1)));
        root.setElevation(dp(context, 24));
        root.setClickable(true);
        return root;
    }

    private static Handle attachBar(FrameLayout host, int topMargin, LinearLayout root) {
        Context context = host.getContext();
        removeFrom(host);
        int horizontalMargin = dp(context, 8);
        int width = Math.max(dp(context, 240), host.getWidth() - (horizontalMargin * 2));
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                width, dp(context, BAR_HEIGHT_DP));
        params.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        params.topMargin = topMargin;
        host.addView(root, params);
        root.bringToFront();
        return new Handle(host, root);
    }

    private static TextView createCandidateChip(Context context, Palette palette, int index,
            String text, boolean highlight, Listener listener) {
        TextView chip = new TextView(context);
        chip.setText(text);
        chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        chip.setTypeface(highlight ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        chip.setTextColor(highlight ? palette.accentText : palette.primaryText);
        chip.setGravity(Gravity.CENTER);
        chip.setSingleLine(true);
        chip.setEllipsize(TextUtils.TruncateAt.END);
        chip.setMinWidth(dp(context, 56));
        chip.setMaxWidth(dp(context, 180));
        chip.setPadding(dp(context, 12), 0, dp(context, 12), 0);
        chip.setBackground(highlight
                ? rounded(palette.accentChipBg, dp(context, 17), palette.accentBorder, dp(context, 1))
                : rounded(palette.chipBg, dp(context, 17), Color.TRANSPARENT, 0));
        chip.setClickable(true);
        chip.setFocusable(true);
        chip.setContentDescription("Подсказка " + text);
        chip.setOnClickListener(v -> runSafely(() -> {
            if (listener != null) {
                listener.onCandidateClicked(index, text);
            }
        }));
        return chip;
    }

    private static TextView createNeuroChip(Context context, Palette palette,
            String original, String corrected, Listener listener) {
        String preview = corrected.length() > MAX_NEURO_PREVIEW_CHARS
                ? corrected.substring(0, MAX_NEURO_PREVIEW_CHARS - 1) + "\u2026"
                : corrected;
        TextView chip = new TextView(context);
        chip.setText("\u2728 " + preview);
        chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        chip.setTypeface(Typeface.DEFAULT_BOLD);
        chip.setTextColor(palette.neuroText);
        chip.setGravity(Gravity.CENTER);
        chip.setSingleLine(true);
        chip.setEllipsize(TextUtils.TruncateAt.END);
        chip.setMaxWidth(dp(context, 220));
        chip.setPadding(dp(context, 12), 0, dp(context, 12), 0);
        chip.setBackground(rounded(palette.neuroBg, dp(context, 17), palette.neuroBorder, dp(context, 1)));
        chip.setClickable(true);
        chip.setFocusable(true);
        chip.setContentDescription("Исправить пунктуацию: " + corrected);
        chip.setOnClickListener(v -> runSafely(() -> {
            if (listener != null) {
                listener.onNeurocorrectClicked(original, corrected);
            }
        }));
        return chip;
    }

    private static TextView createIconButton(Context context, Palette palette,
            String symbol, String contentDescription, Runnable onClick) {
        TextView button = new TextView(context);
        button.setText(symbol);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        button.setTextColor(palette.secondaryText);
        button.setGravity(Gravity.CENTER);
        button.setBackground(rounded(palette.chipBg, dp(context, 18), Color.TRANSPARENT, 0));
        button.setClickable(true);
        button.setFocusable(true);
        button.setContentDescription(contentDescription);
        button.setOnClickListener(v -> runSafely(onClick));
        return button;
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

    private static GradientDrawable rounded(int fillColor, int radiusPx,
            int strokeColor, int strokeWidthPx) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(fillColor);
        drawable.setCornerRadius(radiusPx);
        if (strokeWidthPx > 0 && strokeColor != Color.TRANSPARENT) {
            drawable.setStroke(strokeWidthPx, strokeColor);
        }
        return drawable;
    }

    private static int dp(Context context, int value) {
        float density = context != null
                ? context.getResources().getDisplayMetrics().density : 1f;
        return Math.max(1, Math.round(value * density));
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

    public static final class Placement {
        private final FrameLayout host;
        private final int topMargin;

        private Placement(FrameLayout host, int topMargin) {
            this.host = host;
            this.topMargin = topMargin;
        }

        public FrameLayout host() {
            return host;
        }
    }

    public static final class Handle {
        private final FrameLayout host;
        private final LinearLayout root;

        private Handle(FrameLayout host, LinearLayout root) {
            this.host = host;
            this.root = root;
        }

        public boolean isAttachedTo(FrameLayout expectedHost) {
            return host == expectedHost && root.getParent() == host;
        }

        public void close() {
            runSafely(() -> {
                if (root.getParent() instanceof ViewGroup) {
                    ((ViewGroup) root.getParent()).removeView(root);
                }
            });
        }
    }

    private static final class SwipeTrailView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final List<YandexT9ProtoModels.TouchPoint> points = new ArrayList<>();

        SwipeTrailView(Context context, int color) {
            super(context);
            setClickable(false);
            setFocusable(false);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setStrokeWidth(dp(context, 5));
            paint.setColor(color);
        }

        void setPoints(List<YandexT9ProtoModels.TouchPoint> newPoints) {
            points.clear();
            if (newPoints != null) {
                points.addAll(newPoints);
            }
            invalidate();
        }

        void clear() {
            points.clear();
            invalidate();
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            return false;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (points.size() < 2) {
                return;
            }
            path.reset();
            YandexT9ProtoModels.TouchPoint first = points.get(0);
            path.moveTo(first.x, first.y);
            for (int i = 1; i < points.size(); i++) {
                YandexT9ProtoModels.TouchPoint pt = points.get(i);
                path.lineTo(pt.x, pt.y);
            }
            canvas.drawPath(path, paint);
        }
    }

    private static final class Palette {
        final int barSurface;
        final int barBorder;
        final int chipBg;
        final int accentChipBg;
        final int accentBorder;
        final int accentText;
        final int primaryText;
        final int secondaryText;
        final int neuroBg;
        final int neuroBorder;
        final int neuroText;
        final int trailColor;

        private Palette(int barSurface, int barBorder, int chipBg, int accentChipBg,
                int accentBorder, int accentText, int primaryText, int secondaryText,
                int neuroBg, int neuroBorder, int neuroText, int trailColor) {
            this.barSurface = barSurface;
            this.barBorder = barBorder;
            this.chipBg = chipBg;
            this.accentChipBg = accentChipBg;
            this.accentBorder = accentBorder;
            this.accentText = accentText;
            this.primaryText = primaryText;
            this.secondaryText = secondaryText;
            this.neuroBg = neuroBg;
            this.neuroBorder = neuroBorder;
            this.neuroText = neuroText;
            this.trailColor = trailColor;
        }

        static Palette from(Context context) {
            boolean dark = context != null && (context.getResources().getConfiguration().uiMode
                    & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
            if (dark) {
                return new Palette(
                        0xF2202124,
                        0xFF3C4043,
                        0xFF303134,
                        0xFF1F334D,
                        0xFF8AB4F8,
                        0xFF8AB4F8,
                        0xFFE8EAED,
                        0xFFBDC1C6,
                        0xFF322745,
                        0xFFC58AF9,
                        0xFFD7AEFB,
                        0xAA8AB4F8);
            }
            return new Palette(
                    0xF5F1F3F4,
                    0xFFDADCE0,
                    0xFFFFFFFF,
                    0xFFE8F0FE,
                    0xFF1A73E8,
                    0xFF1A73E8,
                    0xFF202124,
                    0xFF5F6368,
                    0xFFF3E8FD,
                    0xFF8430CE,
                    0xFF7627BB,
                    0xAA1A73E8);
        }
    }
}
