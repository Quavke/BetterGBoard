package dev.jason.gboardpatches.extension.yandext9.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;

import java.util.List;

import dev.jason.gboardpatches.extension.yandext9.engine.YandexT9ProtoModels;

/**
 * Hardware-friendly glide-typing trail overlay matching stock Gboard's solid tapered ribbon.
 *
 * <p>Renders the entire smooth tapered ribbon as a single closed {@link Path} ({@link
 * Path.FillType#WINDING}) in a single {@link Canvas#drawPath(Path, Paint)} call with {@link
 * Paint.Style#FILL} and anti-aliasing enabled. This eliminates per-segment {@code Cap.ROUND}
 * alpha-overdraw polka-dots completely (both at full opacity while swiping and during the smooth
 * release fade-out) while avoiding {@code saveLayer} GPU penalties and per-frame allocations.
 */
public final class SwipeTrailView extends View {
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path ribbonPath = new Path();
    private final SwipeTrailGeometry.RibbonWorkspace workspace =
            new SwipeTrailGeometry.RibbonWorkspace();

    private final float[] inputX = new float[SwipeTrailGeometry.MAX_TRAIL_POINTS];
    private final float[] inputY = new float[SwipeTrailGeometry.MAX_TRAIL_POINTS];
    private final float[] inputTs = new float[SwipeTrailGeometry.MAX_TRAIL_POINTS];
    private int inputCount;
    private int lastRawTotalCount;

    private final float headRadiusPx;
    private final float tailMinRadiusPx;
    private final float resampleStepPx;

    private int baseRgb;
    private long anchorUptimeMs;
    private float anchorPointTs;
    private float maxRenderedDisplayTimeMs = Float.NEGATIVE_INFINITY;

    private boolean fadingOut;
    private long fadeStartUptimeMs;
    private final Runnable hideIfEmptyRunnable = new Runnable() {
        @Override
        public void run() {
            if (inputCount == 0 && !fadingOut) {
                setVisibility(View.GONE);
            }
        }
    };

    public SwipeTrailView(Context context, int color) {
        super(context);
        setClickable(false);
        setFocusable(false);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);

        float density = context != null
                ? context.getResources().getDisplayMetrics().density
                : 1.0f;
        headRadiusPx = Math.max(2.0f, (SwipeTrailGeometry.HEAD_DIAMETER_DP * 0.5f) * density);
        tailMinRadiusPx = Math.max(
                0.75f,
                Math.min(headRadiusPx * 0.5f,
                        (SwipeTrailGeometry.TAIL_MIN_DIAMETER_DP * 0.5f) * density));
        resampleStepPx = Math.max(1.5f, SwipeTrailGeometry.RESAMPLE_STEP_DP * density);

        fillPaint.setStyle(Paint.Style.FILL);
        fillPaint.setDither(true);
        ribbonPath.setFillType(Path.FillType.WINDING);
        baseRgb = color & 0x00FFFFFF;
    }

    public void setTrailColor(int color) {
        int rgb = color & 0x00FFFFFF;
        if (baseRgb != rgb) {
            baseRgb = rgb;
            if (inputCount > 0) {
                invalidate();
            }
        }
    }

    public void setPoints(List<YandexT9ProtoModels.TouchPoint> rawPoints) {
        if (rawPoints == null || rawPoints.isEmpty()) {
            fadeOutAndClear();
            return;
        }
        int total = rawPoints.size();
        int start = Math.max(0, total - SwipeTrailGeometry.MAX_TRAIL_POINTS);

        float prevLastX = inputCount > 0 ? inputX[inputCount - 1] : Float.NaN;
        float prevLastY = inputCount > 0 ? inputY[inputCount - 1] : Float.NaN;
        float prevLastTs = inputCount > 0 ? inputTs[inputCount - 1] : Float.NaN;
        int prevCount = inputCount;
        int prevRawTotal = lastRawTotalCount;
        boolean wasFading = fadingOut;

        int copied = 0;
        for (int i = start; i < total; i++) {
            YandexT9ProtoModels.TouchPoint pt = rawPoints.get(i);
            if (pt == null) {
                continue;
            }
            inputX[copied] = pt.x;
            inputY[copied] = pt.y;
            inputTs[copied] = pt.timestampMs;
            copied++;
        }
        if (copied == 0) {
            fadeOutAndClear();
            return;
        }

        inputCount = copied;
        lastRawTotalCount = total;
        fadingOut = false;
        removeCallbacks(hideIfEmptyRunnable);

        float newLastX = inputX[copied - 1];
        float newLastY = inputY[copied - 1];
        float newLastTs = inputTs[copied - 1];

        boolean isNewGesture = prevCount == 0
                || wasFading
                || total < prevRawTotal
                || newLastTs < prevLastTs;
        if (isNewGesture) {
            maxRenderedDisplayTimeMs = Float.NEGATIVE_INFINITY;
        }

        // Only advance the real-time animation anchor when fresh finger motion or a new gesture
        // arrives; stationary sub-threshold jitter must NOT freeze tail retraction.
        boolean isNewMotion = isNewGesture
                || total != prevRawTotal
                || newLastTs != prevLastTs
                || newLastX != prevLastX
                || newLastY != prevLastY;
        if (isNewMotion) {
            anchorUptimeMs = SystemClock.uptimeMillis();
            anchorPointTs = newLastTs;
        }

        if (getVisibility() != View.VISIBLE) {
            setVisibility(View.VISIBLE);
        }
        invalidate();
    }

    public void fadeOutAndClear() {
        if (inputCount == 0 || !isAttachedToWindow()) {
            cancelAndClearImmediately();
            return;
        }
        if (fadingOut) {
            return;
        }
        fadingOut = true;
        fadeStartUptimeMs = SystemClock.uptimeMillis();
        invalidate();
    }

    public void cancelAndClearImmediately() {
        removeCallbacks(hideIfEmptyRunnable);
        fadingOut = false;
        inputCount = 0;
        lastRawTotalCount = 0;
        maxRenderedDisplayTimeMs = Float.NEGATIVE_INFINITY;
        ribbonPath.reset();
        setVisibility(View.GONE);
        invalidate();
    }

    @Override
    public boolean hasOverlappingRendering() {
        // Single closed filled Path draw call has zero internal overdraw; no offscreen layer needed.
        return false;
    }

    @Override
    protected void onDetachedFromWindow() {
        removeCallbacks(hideIfEmptyRunnable);
        fadingOut = false;
        inputCount = 0;
        lastRawTotalCount = 0;
        maxRenderedDisplayTimeMs = Float.NEGATIVE_INFINITY;
        ribbonPath.reset();
        super.onDetachedFromWindow();
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        return false;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (inputCount <= 0) {
            return;
        }

        long nowUptime = SystemClock.uptimeMillis();
        int alpha = SwipeTrailGeometry.ACTIVE_TRAIL_ALPHA;
        if (fadingOut) {
            long fadeElapsed = Math.max(0L, nowUptime - fadeStartUptimeMs);
            alpha = SwipeTrailGeometry.computeReleaseFadeAlpha(fadeElapsed);
            if (alpha <= 0) {
                finishFadeOut();
                return;
            }
        }

        float elapsedSinceAnchor = Math.max(0L, nowUptime - anchorUptimeMs);
        float displayTimeMs = anchorPointTs + elapsedSinceAnchor;
        if (displayTimeMs < maxRenderedDisplayTimeMs) {
            displayTimeMs = maxRenderedDisplayTimeMs;
        } else {
            maxRenderedDisplayTimeMs = displayTimeMs;
        }

        boolean hasOutline = SwipeTrailGeometry.buildRibbon(
                inputX,
                inputY,
                inputTs,
                inputCount,
                displayTimeMs,
                headRadiusPx,
                tailMinRadiusPx,
                resampleStepPx,
                workspace);
        if (!hasOutline) {
            if (fadingOut) {
                finishFadeOut();
            }
            return;
        }

        ribbonPath.reset();
        ribbonPath.setFillType(Path.FillType.WINDING);
        ribbonPath.moveTo(workspace.outlineX[0], workspace.outlineY[0]);
        for (int i = 1; i < workspace.outlineCount; i++) {
            ribbonPath.lineTo(workspace.outlineX[i], workspace.outlineY[i]);
        }
        ribbonPath.close();

        fillPaint.setColor(baseRgb | (alpha << 24));
        canvas.drawPath(ribbonPath, fillPaint);

        if (isAttachedToWindow()) {
            postInvalidateOnAnimation();
        }
    }

    private void finishFadeOut() {
        fadingOut = false;
        inputCount = 0;
        lastRawTotalCount = 0;
        maxRenderedDisplayTimeMs = Float.NEGATIVE_INFINITY;
        ribbonPath.reset();
        // Defer GONE visibility change out of onDraw() to avoid requestLayout() during draw pass.
        post(hideIfEmptyRunnable);
    }
}
