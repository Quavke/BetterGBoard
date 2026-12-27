package dev.jason.gboardpatches.extension.yandext9.ui;

import java.util.Arrays;
import java.util.List;

import dev.jason.gboardpatches.extension.yandext9.engine.YandexT9ProtoModels;

/**
 * Pure-JVM computational geometry and theme-color solver for BetterGBoard's native-style glide
 * typing trail.
 *
 * <p>Produces a single closed, smoothly tapered ribbon polygon ({@link RibbonWorkspace#outlineX},
 * {@link RibbonWorkspace#outlineY}) so {@link SwipeTrailView} can render the entire trail in one
 * {@code canvas.drawPath(ribbonPath, fillPaint)} pass with {@code Paint.Style.FILL} and
 * {@code Path.FillType.WINDING}. Because no overlapping {@code Cap.ROUND} stroke segments are ever
 * drawn, alpha-overdraw beads/polka-dots are mathematically impossible at any opacity.
 *
 * <p>Deliberately free of {@code android.*} imports so every geometric invariant can be verified
 * directly on the JVM with JUnit.
 */
public final class SwipeTrailGeometry {
    /** Leading fingertip ribbon diameter in dp, matching stock Gboard's Material You trail. */
    public static final float HEAD_DIAMETER_DP = 12.0f;
    /** Trailing minimum ribbon diameter in dp at the expiry cutoff. */
    public static final float TAIL_MIN_DIAMETER_DP = 1.6f;
    /** Target spine resampling spacing in dp for silky curves without per-frame bloat. */
    public static final float RESAMPLE_STEP_DP = 2.6f;

    /** Maximum raw touch samples retained for trail rendering (covers >500ms even at 240Hz). */
    public static final int MAX_TRAIL_POINTS = 128;
    /** Duration in ms before a trail point smoothly retracts off the tail. */
    public static final int TRAIL_LIFETIME_MS = 380;
    /** Release fade-out duration in ms after ACTION_UP / ACTION_CANCEL. */
    public static final long TRAIL_FADE_OUT_MS = 140L;
    /** Full solid opacity during active swiping (matches original Gboard's opaque ribbon). */
    public static final int ACTIVE_TRAIL_ALPHA = 0xFF;

    /** Soft pastel periwinkle-blue fallback matching Gboard Material You dark theme (API 26-30). */
    public static final int DEFAULT_DARK_TRAIL_COLOR = 0xFFAEC6F6;
    /** Crisp Google Blue fallback matching Gboard light theme (API 26-30). */
    public static final int DEFAULT_LIGHT_TRAIL_COLOR = 0xFF4285F4;

    static final int CAP_ARC_STEPS = 10;
    private static final int MAX_SUBDIV_PER_SEGMENT = 24;
    private static final int MAX_SUBDIV_TWO_POINT = 32;
    private static final float MIN_POINT_DIST_SQ = 0.25f;
    private static final float SMOOTH_JOIN_DOT_THRESHOLD = 0.92f;
    private static final float MIN_CONTRAST_RATIO = 3.0f;
    private static final float STRONG_CONTRAST_RATIO = 3.2f;
    private static final float MONET_HUE_MATCH_DEGREES = 45.0f;
    private static final float MIN_CHROMATIC_SATURATION = 0.18f;

    private SwipeTrailGeometry() {
    }

    /**
     * Reusable primitive workspace populated by {@link #buildRibbon}. Reusing a single instance
     * per {@link SwipeTrailView} guarantees zero heap allocations per {@code onDraw} frame once
     * steady-state capacity is reached.
     */
    public static final class RibbonWorkspace {
        float[] monoX = new float[MAX_TRAIL_POINTS];
        float[] monoY = new float[MAX_TRAIL_POINTS];
        float[] monoTs = new float[MAX_TRAIL_POINTS];

        float[] ctrlX = new float[MAX_TRAIL_POINTS + 2];
        float[] ctrlY = new float[MAX_TRAIL_POINTS + 2];
        float[] ctrlTs = new float[MAX_TRAIL_POINTS + 2];

        public float[] spineX = new float[256];
        public float[] spineY = new float[256];
        public float[] spineTs = new float[256];
        public float[] spineArc = new float[256];
        public float[] spineRadius = new float[256];
        public int spineCount;

        float[] leftX = new float[384];
        float[] leftY = new float[384];
        int leftCount;

        float[] rightX = new float[384];
        float[] rightY = new float[384];
        int rightCount;

        public float[] outlineX = new float[768];
        public float[] outlineY = new float[768];
        public int outlineCount;

        public boolean hasOutline() {
            return outlineCount >= 3;
        }

        void reset() {
            spineCount = 0;
            leftCount = 0;
            rightCount = 0;
            outlineCount = 0;
        }

        void ensureMonoCapacity(int needed) {
            if (needed <= monoX.length) {
                return;
            }
            int cap = growCapacity(monoX.length, needed);
            monoX = new float[cap];
            monoY = new float[cap];
            monoTs = new float[cap];
        }

        void ensureCtrlCapacity(int needed) {
            if (needed <= ctrlX.length) {
                return;
            }
            int cap = growCapacity(ctrlX.length, needed);
            ctrlX = new float[cap];
            ctrlY = new float[cap];
            ctrlTs = new float[cap];
        }

        void addSpinePoint(float x, float y, float ts) {
            if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(ts)) {
                return;
            }
            if (spineCount > 0) {
                float dx = x - spineX[spineCount - 1];
                float dy = y - spineY[spineCount - 1];
                if ((dx * dx) + (dy * dy) < MIN_POINT_DIST_SQ) {
                    if (ts > spineTs[spineCount - 1]) {
                        spineTs[spineCount - 1] = ts;
                    }
                    return;
                }
            }
            if (spineCount >= spineX.length) {
                int cap = growCapacity(spineX.length, spineCount + 1);
                spineX = Arrays.copyOf(spineX, cap);
                spineY = Arrays.copyOf(spineY, cap);
                spineTs = Arrays.copyOf(spineTs, cap);
                spineArc = Arrays.copyOf(spineArc, cap);
                spineRadius = Arrays.copyOf(spineRadius, cap);
            }
            spineX[spineCount] = x;
            spineY[spineCount] = y;
            spineTs[spineCount] = ts;
            spineCount++;
        }

        void addLeft(float x, float y) {
            if (leftCount >= leftX.length) {
                int cap = growCapacity(leftX.length, leftCount + 1);
                leftX = Arrays.copyOf(leftX, cap);
                leftY = Arrays.copyOf(leftY, cap);
            }
            leftX[leftCount] = x;
            leftY[leftCount] = y;
            leftCount++;
        }

        void addRight(float x, float y) {
            if (rightCount >= rightX.length) {
                int cap = growCapacity(rightX.length, rightCount + 1);
                rightX = Arrays.copyOf(rightX, cap);
                rightY = Arrays.copyOf(rightY, cap);
            }
            rightX[rightCount] = x;
            rightY[rightCount] = y;
            rightCount++;
        }

        void addOutline(float x, float y) {
            if (outlineCount >= outlineX.length) {
                int cap = growCapacity(outlineX.length, outlineCount + 1);
                outlineX = Arrays.copyOf(outlineX, cap);
                outlineY = Arrays.copyOf(outlineY, cap);
            }
            outlineX[outlineCount] = x;
            outlineY[outlineCount] = y;
            outlineCount++;
        }

        private static int growCapacity(int current, int needed) {
            int cap = Math.max(16, current);
            while (cap < needed) {
                cap *= 2;
            }
            return cap;
        }
    }

    /**
     * Convenience overload for callers and pure-JVM tests holding a list of {@link
     * YandexT9ProtoModels.TouchPoint}.
     */
    public static boolean buildRibbon(
            List<YandexT9ProtoModels.TouchPoint> points,
            float displayTimeMs,
            float headRadiusPx,
            float tailMinRadiusPx,
            float resampleStepPx,
            RibbonWorkspace out) {
        if (out == null) {
            return false;
        }
        out.reset();
        if (points == null || points.isEmpty()) {
            return false;
        }
        int total = points.size();
        int start = Math.max(0, total - MAX_TRAIL_POINTS);
        int count = total - start;
        float[] xs = new float[count];
        float[] ys = new float[count];
        float[] ts = new float[count];
        int valid = 0;
        for (int i = start; i < total; i++) {
            YandexT9ProtoModels.TouchPoint pt = points.get(i);
            if (pt == null) {
                continue;
            }
            xs[valid] = pt.x;
            ys[valid] = pt.y;
            ts[valid] = pt.timestampMs;
            valid++;
        }
        return buildRibbon(xs, ys, ts, valid, displayTimeMs,
                headRadiusPx, tailMinRadiusPx, resampleStepPx, out);
    }

    /**
     * Builds a single closed smooth tapered ribbon polygon into {@code out}.
     *
     * @return {@code true} if {@code out} contains a valid closed outline ({@code outlineCount >= 3})
     */
    public static boolean buildRibbon(
            float[] rawX,
            float[] rawY,
            float[] rawTs,
            int rawCount,
            float displayTimeMs,
            float headRadiusPx,
            float tailMinRadiusPx,
            float resampleStepPx,
            RibbonWorkspace out) {
        if (out == null) {
            return false;
        }
        out.reset();
        if (rawX == null || rawY == null || rawTs == null || rawCount <= 0) {
            return false;
        }
        int limit = Math.min(rawCount, Math.min(rawX.length, Math.min(rawY.length, rawTs.length)));
        if (limit <= 0) {
            return false;
        }

        float safeHeadR = Float.isFinite(headRadiusPx) ? Math.max(1.0f, headRadiusPx) : 12.0f;
        float safeTailR = Float.isFinite(tailMinRadiusPx)
                ? Math.max(0.5f, Math.min(safeHeadR, tailMinRadiusPx))
                : Math.min(safeHeadR, 1.5f);
        float safeStep = Float.isFinite(resampleStepPx) ? Math.max(1.0f, resampleStepPx) : 4.0f;

        // 1. Copy finite samples enforcing non-decreasing timestamps.
        out.ensureMonoCapacity(limit);
        int monoCount = 0;
        float maxPointTs = Float.NEGATIVE_INFINITY;
        for (int i = 0; i < limit; i++) {
            float x = rawX[i];
            float y = rawY[i];
            float t = rawTs[i];
            if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(t)) {
                continue;
            }
            if (monoCount > 0 && t < out.monoTs[monoCount - 1]) {
                t = out.monoTs[monoCount - 1];
            }
            out.monoX[monoCount] = x;
            out.monoY[monoCount] = y;
            out.monoTs[monoCount] = t;
            if (t > maxPointTs) {
                maxPointTs = t;
            }
            monoCount++;
        }
        if (monoCount == 0) {
            return false;
        }

        float nowTs = Float.isFinite(displayTimeMs) ? Math.max(displayTimeMs, maxPointTs) : maxPointTs;
        float cutoffTs = nowTs - TRAIL_LIFETIME_MS;
        if (out.monoTs[monoCount - 1] < cutoffTs) {
            return false;
        }

        // 2. Time-window filtering with continuous linear cutpoint interpolation at the tail
        //    so aging points slide smoothly away rather than popping off in discrete jumps.
        int firstLive = 0;
        while (firstLive < monoCount && out.monoTs[firstLive] < cutoffTs) {
            firstLive++;
        }
        if (firstLive >= monoCount) {
            return false;
        }

        out.ensureCtrlCapacity((monoCount - firstLive) + 2);
        int ctrlCount = 0;
        if (firstLive > 0) {
            float oldX = out.monoX[firstLive - 1];
            float oldY = out.monoY[firstLive - 1];
            float oldTs = out.monoTs[firstLive - 1];
            float liveX = out.monoX[firstLive];
            float liveY = out.monoY[firstLive];
            float liveTs = out.monoTs[firstLive];
            float dt = liveTs - oldTs;
            if (dt > 1e-4f) {
                float frac = clamp01((cutoffTs - oldTs) / dt);
                out.ctrlX[ctrlCount] = oldX + (liveX - oldX) * frac;
                out.ctrlY[ctrlCount] = oldY + (liveY - oldY) * frac;
                out.ctrlTs[ctrlCount] = cutoffTs;
                ctrlCount++;
            }
        }
        for (int i = firstLive; i < monoCount; i++) {
            float x = out.monoX[i];
            float y = out.monoY[i];
            float t = out.monoTs[i];
            if (ctrlCount > 0) {
                float dx = x - out.ctrlX[ctrlCount - 1];
                float dy = y - out.ctrlY[ctrlCount - 1];
                if ((dx * dx) + (dy * dy) < MIN_POINT_DIST_SQ) {
                    // Collapse duplicate/stationary points while keeping the freshest timestamp.
                    if (t > out.ctrlTs[ctrlCount - 1]) {
                        out.ctrlTs[ctrlCount - 1] = t;
                    }
                    continue;
                }
            }
            out.ctrlX[ctrlCount] = x;
            out.ctrlY[ctrlCount] = y;
            out.ctrlTs[ctrlCount] = t;
            ctrlCount++;
        }

        if (ctrlCount == 0) {
            return false;
        }
        if (ctrlCount == 1) {
            float life = computeTimeLife(nowTs, out.ctrlTs[0]);
            float r = safeTailR + (safeHeadR - safeTailR) * life;
            out.addSpinePoint(out.ctrlX[0], out.ctrlY[0], out.ctrlTs[0]);
            out.spineArc[0] = 0f;
            out.spineRadius[0] = r;
            emitCircleOutline(out.ctrlX[0], out.ctrlY[0], r, out);
            return out.hasOutline();
        }

        // 3. Resample smooth quadratic midpoint B-spline (C1 smooth, variation-diminishing so sharp
        //    reversals never overshoot or loop).
        if (ctrlCount == 2) {
            float x0 = out.ctrlX[0];
            float y0 = out.ctrlY[0];
            float t0 = out.ctrlTs[0];
            float x1 = out.ctrlX[1];
            float y1 = out.ctrlY[1];
            float t1 = out.ctrlTs[1];
            float dist = hypot(x1 - x0, y1 - y0);
            int steps = clampInt((int) Math.ceil(dist / safeStep), 1, MAX_SUBDIV_TWO_POINT);
            for (int s = 0; s <= steps; s++) {
                float u = s / (float) steps;
                out.addSpinePoint(x0 + (x1 - x0) * u, y0 + (y1 - y0) * u, t0 + (t1 - t0) * u);
            }
        } else {
            float p0x = out.ctrlX[0];
            float p0y = out.ctrlY[0];
            float p0t = out.ctrlTs[0];
            float p1x = out.ctrlX[1];
            float p1y = out.ctrlY[1];
            float p1t = out.ctrlTs[1];

            float prevMx = (p0x + p1x) * 0.5f;
            float prevMy = (p0y + p1y) * 0.5f;
            float prevMt = (p0t + p1t) * 0.5f;

            float d0 = hypot(prevMx - p0x, prevMy - p0y);
            int steps0 = clampInt((int) Math.ceil(d0 / safeStep), 1, MAX_SUBDIV_PER_SEGMENT);
            for (int s = 0; s <= steps0; s++) {
                float u = s / (float) steps0;
                out.addSpinePoint(
                        p0x + (prevMx - p0x) * u,
                        p0y + (prevMy - p0y) * u,
                        p0t + (prevMt - p0t) * u);
            }

            for (int i = 1; i < ctrlCount - 1; i++) {
                float cx = out.ctrlX[i];
                float cy = out.ctrlY[i];
                float ct = out.ctrlTs[i];
                float nx = out.ctrlX[i + 1];
                float ny = out.ctrlY[i + 1];
                float nt = out.ctrlTs[i + 1];

                float curMx = (cx + nx) * 0.5f;
                float curMy = (cy + ny) * 0.5f;
                float curMt = (ct + nt) * 0.5f;

                float chord = hypot(cx - prevMx, cy - prevMy) + hypot(curMx - cx, curMy - cy);
                int steps = clampInt((int) Math.ceil(chord / safeStep), 1, MAX_SUBDIV_PER_SEGMENT);
                for (int s = 1; s <= steps; s++) {
                    float u = s / (float) steps;
                    float iu = 1.0f - u;
                    float qx = (iu * iu * prevMx) + (2.0f * iu * u * cx) + (u * u * curMx);
                    float qy = (iu * iu * prevMy) + (2.0f * iu * u * cy) + (u * u * curMy);
                    float qt = prevMt + (curMt - prevMt) * u;
                    out.addSpinePoint(qx, qy, qt);
                }
                prevMx = curMx;
                prevMy = curMy;
                prevMt = curMt;
            }

            float lastX = out.ctrlX[ctrlCount - 1];
            float lastY = out.ctrlY[ctrlCount - 1];
            float lastT = out.ctrlTs[ctrlCount - 1];
            float dEnd = hypot(lastX - prevMx, lastY - prevMy);
            int stepsEnd = clampInt((int) Math.ceil(dEnd / safeStep), 1, MAX_SUBDIV_PER_SEGMENT);
            for (int s = 1; s <= stepsEnd; s++) {
                float u = s / (float) stepsEnd;
                out.addSpinePoint(
                        prevMx + (lastX - prevMx) * u,
                        prevMy + (lastY - prevMy) * u,
                        prevMt + (lastT - prevMt) * u);
            }
        }

        int n = out.spineCount;
        if (n == 0) {
            return false;
        }
        if (n == 1) {
            float life = computeTimeLife(nowTs, out.spineTs[0]);
            float r = safeTailR + (safeHeadR - safeTailR) * life;
            out.spineArc[0] = 0f;
            out.spineRadius[0] = r;
            emitCircleOutline(out.spineX[0], out.spineY[0], r, out);
            return out.hasOutline();
        }

        // 4. Compute cumulative arc length and strictly monotonic tail->head taper radii.
        out.spineArc[0] = 0f;
        for (int i = 1; i < n; i++) {
            out.spineArc[i] = out.spineArc[i - 1]
                    + hypot(out.spineX[i] - out.spineX[i - 1], out.spineY[i] - out.spineY[i - 1]);
        }
        float totalLen = out.spineArc[n - 1];
        float timeSpan = out.spineTs[n - 1] - out.spineTs[0];

        for (int i = 0; i < n; i++) {
            float life = computeTimeLife(nowTs, out.spineTs[i]);
            if (timeSpan < 1.0f && totalLen > 1e-4f) {
                // Degenerate identical timestamps: apply gentle monotonic positional taper.
                float arcFrac = clamp01(out.spineArc[i] / totalLen);
                life *= (0.55f + 0.45f * arcFrac);
            }
            float r = safeTailR + (safeHeadR - safeTailR) * life;
            if (i > 0 && r < out.spineRadius[i - 1]) {
                r = out.spineRadius[i - 1];
            }
            out.spineRadius[i] = r;
        }

        // If the entire spine is shorter than (headRadius - tailRadius), the tail disk lies inside
        // the head disk; emit a clean circle at the fingertip rather than an inverted cone.
        if (totalLen <= Math.max(1.0f, (out.spineRadius[n - 1] - out.spineRadius[0]) + 0.5f)) {
            emitCircleOutline(out.spineX[n - 1], out.spineY[n - 1], out.spineRadius[n - 1], out);
            return out.hasOutline();
        }

        // 5. Offset left (+N) and right (-N) polygon rails with outer circular round joins at
        //    sharp turns/hairpins so corners never pinch, spike, or leave winding holes.
        float dx0 = out.spineX[1] - out.spineX[0];
        float dy0 = out.spineY[1] - out.spineY[0];
        float len0 = hypot(dx0, dy0);
        if (len0 <= 1e-4f) {
            emitCircleOutline(out.spineX[n - 1], out.spineY[n - 1], out.spineRadius[n - 1], out);
            return out.hasOutline();
        }
        float d0x = dx0 / len0;
        float d0y = dy0 / len0;
        float n0x = -d0y;
        float n0y = d0x;

        out.addLeft(out.spineX[0] + n0x * out.spineRadius[0],
                out.spineY[0] + n0y * out.spineRadius[0]);
        out.addRight(out.spineX[0] - n0x * out.spineRadius[0],
                out.spineY[0] - n0y * out.spineRadius[0]);

        float prevDirX = d0x;
        float prevDirY = d0y;

        for (int k = 1; k < n - 1; k++) {
            float dxOut = out.spineX[k + 1] - out.spineX[k];
            float dyOut = out.spineY[k + 1] - out.spineY[k];
            float lenOut = hypot(dxOut, dyOut);
            if (lenOut <= 1e-4f) {
                continue;
            }
            float outDirX = dxOut / lenOut;
            float outDirY = dyOut / lenOut;

            float nInX = -prevDirY;
            float nInY = prevDirX;
            float nOutX = -outDirY;
            float nOutY = outDirX;

            float dot = clamp((prevDirX * outDirX) + (prevDirY * outDirY), -1.0f, 1.0f);
            float cross = (prevDirX * outDirY) - (prevDirY * outDirX);
            float px = out.spineX[k];
            float py = out.spineY[k];
            float r = out.spineRadius[k];

            if (dot > SMOOTH_JOIN_DOT_THRESHOLD) {
                float avgX = nInX + nOutX;
                float avgY = nInY + nOutY;
                float avgLen = hypot(avgX, avgY);
                if (avgLen > 1e-4f) {
                    avgX /= avgLen;
                    avgY /= avgLen;
                } else {
                    avgX = nInX;
                    avgY = nInY;
                }
                out.addLeft(px + avgX * r, py + avgY * r);
                out.addRight(px - avgX * r, py - avgY * r);
            } else {
                double turn = Math.acos(dot);
                int arcSteps = clampInt(
                        (int) Math.ceil(turn / (Math.PI / CAP_ARC_STEPS)), 2, CAP_ARC_STEPS);
                if (cross >= 0.0f) {
                    // Right side (-N) is outer: sweep +turn from -N_in to -N_out.
                    out.addLeft(px + nInX * r, py + nInY * r);
                    out.addLeft(px + nOutX * r, py + nOutY * r);
                    double startAngle = Math.atan2(-nInY, -nInX);
                    for (int s = 0; s <= arcSteps; s++) {
                        double a = startAngle + turn * (s / (double) arcSteps);
                        out.addRight(
                                px + (float) Math.cos(a) * r,
                                py + (float) Math.sin(a) * r);
                    }
                } else {
                    // Left side (+N) is outer: sweep -turn from +N_in to +N_out.
                    double startAngle = Math.atan2(nInY, nInX);
                    for (int s = 0; s <= arcSteps; s++) {
                        double a = startAngle - turn * (s / (double) arcSteps);
                        out.addLeft(
                                px + (float) Math.cos(a) * r,
                                py + (float) Math.sin(a) * r);
                    }
                    out.addRight(px - nInX * r, py - nInY * r);
                    out.addRight(px - nOutX * r, py - nOutY * r);
                }
            }

            prevDirX = outDirX;
            prevDirY = outDirY;
        }

        float nEndX = -prevDirY;
        float nEndY = prevDirX;
        float endX = out.spineX[n - 1];
        float endY = out.spineY[n - 1];
        float endR = out.spineRadius[n - 1];
        out.addLeft(endX + nEndX * endR, endY + nEndY * endR);
        out.addRight(endX - nEndX * endR, endY - nEndY * endR);

        // 6. Stitch closed contour: left rail -> semicircular head cap -> reversed right rail ->
        //    semicircular tail cap.
        for (int i = 0; i < out.leftCount; i++) {
            out.addOutline(out.leftX[i], out.leftY[i]);
        }

        double headStartAngle = Math.atan2(nEndY, nEndX);
        for (int s = 1; s < CAP_ARC_STEPS; s++) {
            double a = headStartAngle - Math.PI * (s / (double) CAP_ARC_STEPS);
            out.addOutline(
                    endX + (float) Math.cos(a) * endR,
                    endY + (float) Math.sin(a) * endR);
        }

        for (int i = out.rightCount - 1; i >= 0; i--) {
            out.addOutline(out.rightX[i], out.rightY[i]);
        }

        float startX = out.spineX[0];
        float startY = out.spineY[0];
        float startR = out.spineRadius[0];
        double tailStartAngle = Math.atan2(-n0y, -n0x);
        for (int s = 1; s < CAP_ARC_STEPS; s++) {
            double a = tailStartAngle - Math.PI * (s / (double) CAP_ARC_STEPS);
            out.addOutline(
                    startX + (float) Math.cos(a) * startR,
                    startY + (float) Math.sin(a) * startR);
        }

        return out.hasOutline();
    }

    /**
     * Computes the unified single-pass fade alpha in {@code [0, 255]} during release fade-out.
     */
    public static int computeReleaseFadeAlpha(long elapsedFadeMs) {
        if (elapsedFadeMs <= 0L) {
            return ACTIVE_TRAIL_ALPHA;
        }
        if (elapsedFadeMs >= TRAIL_FADE_OUT_MS) {
            return 0;
        }
        float remaining = 1.0f - (elapsedFadeMs / (float) TRAIL_FADE_OUT_MS);
        return clampInt(Math.round(ACTIVE_TRAIL_ALPHA * remaining), 0, ACTIVE_TRAIL_ALPHA);
    }

    /**
     * Resolves an opaque Gboard-faithful swipe trail color from optional keyboard action-key fill,
     * Android 12+ Material You system accent, and keyboard surface color.
     *
     * <p>On Material You dynamic themes (where Gboard's Enter/action key is often a muted dark
     * tonal container sharing Monet's hue), prefers {@code systemAccentColor} directly so the trail
     * matches stock Gboard's soft light-periwinkle-blue accent. On custom non-dynamic themes whose
     * action key carries a distinct hue, preserves that theme hue while guaranteeing legibility.
     */
    public static int resolveTrailColor(
            Integer actionKeyFill,
            Integer systemAccentColor,
            int surfaceColor,
            boolean isDarkSurface) {
        int safeSurface = opaque(surfaceColor);
        Integer validMonet = null;
        if (systemAccentColor != null) {
            int opaqueMonet = opaque(systemAccentColor);
            if (contrastRatio(opaqueMonet, safeSurface) >= MIN_CONTRAST_RATIO) {
                validMonet = opaqueMonet;
            }
        }

        if (actionKeyFill != null) {
            int opaqueAction = opaque(actionKeyFill);
            float actionContrast = contrastRatio(opaqueAction, safeSurface);
            float[] actionHsv = new float[3];
            rgbToHsv(opaqueAction, actionHsv);

            if (actionHsv[1] < MIN_CHROMATIC_SATURATION) {
                // Neutral grey action key: prefer system Material You accent or clean blue fallback.
                return validMonet != null ? validMonet : defaultTrailColor(isDarkSurface);
            }

            if (actionContrast >= STRONG_CONTRAST_RATIO) {
                return opaqueAction;
            }

            if (validMonet != null) {
                float[] monetHsv = new float[3];
                rgbToHsv(validMonet, monetHsv);
                if (monetHsv[1] >= MIN_CHROMATIC_SATURATION
                        && hueDistanceDegrees(actionHsv[0], monetHsv[0]) <= MONET_HUE_MATCH_DEGREES) {
                    // Muted tonal Material You action key (e.g. dark slate-blue Enter in Dynamic
                    // Dark): use the exact Monet Tone-80/Tone-40 accent like stock Gboard.
                    return validMonet;
                }
            }

            // Custom colored theme with low-contrast tonal Enter key: lift brightness to a soft
            // Gboard-like pastel (dark) or vivid medium tone (light) while preserving theme hue.
            if (isDarkSurface) {
                actionHsv[2] = Math.max(actionHsv[2], 0.90f);
                actionHsv[1] = clamp(actionHsv[1], 0.24f, 0.50f);
            } else {
                actionHsv[2] = Math.min(actionHsv[2], 0.56f);
                actionHsv[1] = Math.max(actionHsv[1], 0.48f);
            }
            int lifted = hsvToRgb(actionHsv[0], actionHsv[1], actionHsv[2]);
            if (contrastRatio(lifted, safeSurface) >= MIN_CONTRAST_RATIO) {
                return lifted;
            }
        }

        if (validMonet != null) {
            return validMonet;
        }
        return defaultTrailColor(isDarkSurface);
    }

    public static int defaultTrailColor(boolean isDarkSurface) {
        return isDarkSurface ? DEFAULT_DARK_TRAIL_COLOR : DEFAULT_LIGHT_TRAIL_COLOR;
    }

    private static void emitCircleOutline(float cx, float cy, float r, RibbonWorkspace out) {
        int steps = CAP_ARC_STEPS * 2;
        for (int i = 0; i < steps; i++) {
            double a = (2.0 * Math.PI * i) / steps;
            out.addOutline(cx + (float) Math.cos(a) * r, cy + (float) Math.sin(a) * r);
        }
    }

    private static float computeTimeLife(float nowTs, float pointTs) {
        float age = Math.max(0.0f, nowTs - pointTs);
        return clamp01(1.0f - (age / (float) TRAIL_LIFETIME_MS));
    }

    private static float hypot(float dx, float dy) {
        return (float) Math.hypot(dx, dy);
    }

    private static float clamp01(float v) {
        return v < 0.0f ? 0.0f : (v > 1.0f ? 1.0f : v);
    }

    private static float clamp(float v, float min, float max) {
        return v < min ? min : (v > max ? max : v);
    }

    private static int clampInt(int v, int min, int max) {
        return v < min ? min : (v > max ? max : v);
    }

    private static int opaque(int argb) {
        return argb | 0xFF000000;
    }

    static float relativeLuminance(int argb) {
        double r = linearizeChannel(((argb >> 16) & 0xFF) / 255.0);
        double g = linearizeChannel(((argb >> 8) & 0xFF) / 255.0);
        double b = linearizeChannel((argb & 0xFF) / 255.0);
        return (float) (0.2126 * r + 0.7152 * g + 0.0722 * b);
    }

    private static double linearizeChannel(double c) {
        return c <= 0.03928 ? (c / 12.92) : Math.pow((c + 0.055) / 1.055, 2.4);
    }

    static float contrastRatio(int c1, int c2) {
        float l1 = relativeLuminance(c1);
        float l2 = relativeLuminance(c2);
        float lighter = Math.max(l1, l2);
        float darker = Math.min(l1, l2);
        return (lighter + 0.05f) / (darker + 0.05f);
    }

    static void rgbToHsv(int argb, float[] outHsv) {
        float r = ((argb >> 16) & 0xFF) / 255.0f;
        float g = ((argb >> 8) & 0xFF) / 255.0f;
        float b = (argb & 0xFF) / 255.0f;

        float max = Math.max(r, Math.max(g, b));
        float min = Math.min(r, Math.min(g, b));
        float delta = max - min;

        float h;
        if (delta < 1e-6f) {
            h = 0.0f;
        } else if (max == r) {
            h = 60.0f * (((g - b) / delta) % 6.0f);
        } else if (max == g) {
            h = 60.0f * (((b - r) / delta) + 2.0f);
        } else {
            h = 60.0f * (((r - g) / delta) + 4.0f);
        }
        if (h < 0.0f) {
            h += 360.0f;
        }
        float s = max < 1e-6f ? 0.0f : (delta / max);
        outHsv[0] = h;
        outHsv[1] = s;
        outHsv[2] = max;
    }

    static int hsvToRgb(float h, float s, float v) {
        float hue = ((h % 360.0f) + 360.0f) % 360.0f;
        float sat = clamp01(s);
        float val = clamp01(v);
        float c = val * sat;
        float x = c * (1.0f - Math.abs(((hue / 60.0f) % 2.0f) - 1.0f));
        float m = val - c;
        float rf;
        float gf;
        float bf;
        if (hue < 60.0f) {
            rf = c; gf = x; bf = 0.0f;
        } else if (hue < 120.0f) {
            rf = x; gf = c; bf = 0.0f;
        } else if (hue < 180.0f) {
            rf = 0.0f; gf = c; bf = x;
        } else if (hue < 240.0f) {
            rf = 0.0f; gf = x; bf = c;
        } else if (hue < 300.0f) {
            rf = x; gf = 0.0f; bf = c;
        } else {
            rf = c; gf = 0.0f; bf = x;
        }
        int r = clampInt(Math.round((rf + m) * 255.0f), 0, 255);
        int g = clampInt(Math.round((gf + m) * 255.0f), 0, 255);
        int b = clampInt(Math.round((bf + m) * 255.0f), 0, 255);
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }

    static float hueDistanceDegrees(float h1, float h2) {
        float diff = Math.abs(h1 - h2) % 360.0f;
        return diff > 180.0f ? (360.0f - diff) : diff;
    }
}
