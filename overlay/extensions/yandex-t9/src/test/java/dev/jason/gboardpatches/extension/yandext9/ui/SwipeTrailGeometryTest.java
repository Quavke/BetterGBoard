package dev.jason.gboardpatches.extension.yandext9.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import dev.jason.gboardpatches.extension.yandext9.engine.YandexT9ProtoModels;

/**
 * Pure-JVM JUnit 4 tests for {@link SwipeTrailGeometry}: monotonic head-to-tail tapering, smooth
 * quadratic B-spline resampling, sharp corner / 180-degree hairpin / self-intersection winding
 * integrity, zero NaN/Inf on duplicate or degenerate points, continuous tail expiry, release fade,
 * single-pass closed-contour fill invariant, and Material You / custom theme color resolution.
 */
public final class SwipeTrailGeometryTest {
    private static final float HEAD_R = 16.5f;     // ~12dp diameter at 2.75x density
    private static final float TAIL_MIN_R = 2.2f;  // ~1.6dp diameter at 2.75x density
    private static final float STEP_PX = 7.0f;

    private static YandexT9ProtoModels.TouchPoint tp(int x, int y, int tsMs) {
        return new YandexT9ProtoModels.TouchPoint(x, y, tsMs, 0);
    }

    private static void assertAllFinite(SwipeTrailGeometry.RibbonWorkspace ws) {
        for (int i = 0; i < ws.spineCount; i++) {
            assertTrue("spineX[" + i + "] not finite", Float.isFinite(ws.spineX[i]));
            assertTrue("spineY[" + i + "] not finite", Float.isFinite(ws.spineY[i]));
            assertTrue("spineRadius[" + i + "] not finite", Float.isFinite(ws.spineRadius[i]));
            assertTrue("spineRadius[" + i + "] must be positive", ws.spineRadius[i] > 0f);
        }
        for (int i = 0; i < ws.outlineCount; i++) {
            assertTrue("outlineX[" + i + "] not finite", Float.isFinite(ws.outlineX[i]));
            assertTrue("outlineY[" + i + "] not finite", Float.isFinite(ws.outlineY[i]));
        }
    }

    private static void assertMonotonicRadii(SwipeTrailGeometry.RibbonWorkspace ws) {
        assertTrue("Expected non-empty spine", ws.spineCount >= 1);
        for (int i = 1; i < ws.spineCount; i++) {
            assertTrue(
                    "Radius must be monotonically non-decreasing from tail to head at index " + i
                            + " (" + ws.spineRadius[i - 1] + " -> " + ws.spineRadius[i] + ")",
                    ws.spineRadius[i] + 1e-5f >= ws.spineRadius[i - 1]);
        }
    }

    /**
     * Exact non-zero winding number test (matching Android {@code Path.FillType.WINDING}).
     */
    private static int windingNumber(float[] polyX, float[] polyY, int count, float px, float py) {
        int wn = 0;
        for (int i = 0; i < count; i++) {
            int j = (i + 1) % count;
            float x1 = polyX[i];
            float y1 = polyY[i];
            float x2 = polyX[j];
            float y2 = polyY[j];
            if (y1 <= py) {
                if (y2 > py && ((x2 - x1) * (py - y1) - (px - x1) * (y2 - y1)) > 0f) {
                    wn++;
                }
            } else {
                if (y2 <= py && ((x2 - x1) * (py - y1) - (px - x1) * (y2 - y1)) < 0f) {
                    wn--;
                }
            }
        }
        return wn;
    }

    private static void assertNoWindingHolesAndNoSpikes(SwipeTrailGeometry.RibbonWorkspace ws) {
        assertAllFinite(ws);
        assertTrue("Expected closed polygon with >= 3 vertices", ws.outlineCount >= 3);

        // Every outline vertex must lie within (headRadius + small epsilon) of some spine point:
        // proves no miter spikes exist on acute corners or hairpins.
        for (int v = 0; v < ws.outlineCount; v++) {
            float vx = ws.outlineX[v];
            float vy = ws.outlineY[v];
            float minExcess = Float.POSITIVE_INFINITY;
            for (int s = 0; s < ws.spineCount; s++) {
                float d = (float) Math.hypot(vx - ws.spineX[s], vy - ws.spineY[s])
                        - ws.spineRadius[s];
                if (d < minExcess) {
                    minExcess = d;
                }
            }
            assertTrue("Outline spike detected at vertex " + v + " (excess=" + minExcess + "px)",
                    minExcess <= 0.5f);
        }

        // Every interior point within 80% of any swept disk along the spine must have non-zero
        // winding number under Path.FillType.WINDING (proves zero holes on bends/hairpins/loops).
        for (int s = 0; s < ws.spineCount; s++) {
            float sx = ws.spineX[s];
            float sy = ws.spineY[s];
            float sr = ws.spineRadius[s];
            assertTrue("Spine center " + s + " must lie inside ribbon",
                    windingNumber(ws.outlineX, ws.outlineY, ws.outlineCount, sx, sy) != 0);
            for (int a = 0; a < 8; a++) {
                double ang = (Math.PI * 0.25) * a;
                float tx = sx + (float) Math.cos(ang) * sr * 0.80f;
                float ty = sy + (float) Math.sin(ang) * sr * 0.80f;
                assertTrue("Interior disk point at spine " + s + " angle " + a + " left a hole",
                        windingNumber(ws.outlineX, ws.outlineY, ws.outlineCount, tx, ty) != 0);
            }
        }
    }

    @Test
    public void testMonotonicTaperMatchesOriginalGboardProportions() {
        // 6-key horizontal glide across Russian home row over ~155ms (like Photo 1).
        List<YandexT9ProtoModels.TouchPoint> pts = Arrays.asList(
                tp(80, 230, 0),
                tp(190, 218, 30),
                tp(310, 206, 62),
                tp(430, 198, 95),
                tp(540, 191, 130),
                tp(610, 186, 155));

        SwipeTrailGeometry.RibbonWorkspace ws = new SwipeTrailGeometry.RibbonWorkspace();
        assertTrue(SwipeTrailGeometry.buildRibbon(pts, 155f, HEAD_R, TAIL_MIN_R, STEP_PX, ws));

        assertMonotonicRadii(ws);
        assertNoWindingHolesAndNoSpikes(ws);
        // Resampled smoothly beyond raw input count
        assertTrue("Expected smooth spine subdivision", ws.spineCount > pts.size() * 4);

        // Head radius reaches full configured radius; tail tapers gently (~60-70% of head for 155ms)
        float headR = ws.spineRadius[ws.spineCount - 1];
        float tailR = ws.spineRadius[0];
        assertEquals(HEAD_R, headR, 0.05f);
        assertTrue("Tail should be narrower than head", tailR < headR * 0.80f);
        assertTrue("Short 155ms swipe tail should stay plump like stock Gboard",
                tailR > headR * 0.50f);
    }

    @Test
    public void testLongSwipeTapersMonotonicallyDownToTailMinRadius() {
        List<YandexT9ProtoModels.TouchPoint> pts = new ArrayList<>();
        for (int i = 0; i <= 20; i++) {
            pts.add(tp(60 + i * 30, 200 + (i % 2 == 0 ? -15 : 15), i * 19));
        }

        SwipeTrailGeometry.RibbonWorkspace ws = new SwipeTrailGeometry.RibbonWorkspace();
        float displayTime = 20 * 19; // 380ms == TRAIL_LIFETIME_MS
        assertTrue(SwipeTrailGeometry.buildRibbon(
                pts, displayTime, HEAD_R, TAIL_MIN_R, STEP_PX, ws));

        assertMonotonicRadii(ws);
        assertNoWindingHolesAndNoSpikes(ws);
        assertEquals(TAIL_MIN_R, ws.spineRadius[0], 0.1f);
        assertEquals(HEAD_R, ws.spineRadius[ws.spineCount - 1], 0.05f);
    }

    @Test
    public void testSharpCornersHairpinAndSelfIntersectingLoopHaveZeroHoles() {
        SwipeTrailGeometry.RibbonWorkspace ws = new SwipeTrailGeometry.RibbonWorkspace();

        // 1. Sharp 90-degree corner
        List<YandexT9ProtoModels.TouchPoint> corner90 = Arrays.asList(
                tp(50, 50, 0), tp(180, 50, 60), tp(180, 180, 120));
        assertTrue(SwipeTrailGeometry.buildRibbon(corner90, 120f, HEAD_R, TAIL_MIN_R, STEP_PX, ws));
        assertMonotonicRadii(ws);
        assertNoWindingHolesAndNoSpikes(ws);

        // 2. Exact 180-degree collinear hairpin reversal
        List<YandexT9ProtoModels.TouchPoint> hairpin = Arrays.asList(
                tp(50, 100, 0), tp(150, 100, 45), tp(240, 100, 90),
                tp(150, 100, 135), tp(50, 100, 180));
        assertTrue(SwipeTrailGeometry.buildRibbon(hairpin, 180f, HEAD_R, TAIL_MIN_R, STEP_PX, ws));
        assertMonotonicRadii(ws);
        assertNoWindingHolesAndNoSpikes(ws);

        // 3. Self-intersecting figure-8 loop
        List<YandexT9ProtoModels.TouchPoint> fig8 = Arrays.asList(
                tp(80, 140, 0), tp(180, 70, 50), tp(260, 140, 100),
                tp(180, 210, 150), tp(80, 140, 200), tp(200, 140, 250));
        assertTrue(SwipeTrailGeometry.buildRibbon(fig8, 250f, HEAD_R, TAIL_MIN_R, STEP_PX, ws));
        assertMonotonicRadii(ws);
        assertNoWindingHolesAndNoSpikes(ws);
    }

    @Test
    public void testDuplicateCoincidentSingleTwoPointAndDegenerateInputsProduceNoNaN() {
        SwipeTrailGeometry.RibbonWorkspace ws = new SwipeTrailGeometry.RibbonWorkspace();

        // Empty / null
        assertFalse(SwipeTrailGeometry.buildRibbon(null, 0f, HEAD_R, TAIL_MIN_R, STEP_PX, ws));
        assertFalse(ws.hasOutline());
        assertFalse(SwipeTrailGeometry.buildRibbon(
                Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                0f, HEAD_R, TAIL_MIN_R, STEP_PX, ws));

        // Coincident stationary points -> clean head circle, zero NaN
        List<YandexT9ProtoModels.TouchPoint> stationary = Arrays.asList(
                tp(120, 120, 0), tp(120, 120, 20), tp(120, 120, 50));
        assertTrue(SwipeTrailGeometry.buildRibbon(
                stationary, 50f, HEAD_R, TAIL_MIN_R, STEP_PX, ws));
        assertNoWindingHolesAndNoSpikes(ws);
        assertEquals(SwipeTrailGeometry.CAP_ARC_STEPS * 2, ws.outlineCount);

        // Single point -> clean circle
        assertTrue(SwipeTrailGeometry.buildRibbon(
                Collections.singletonList(tp(200, 150, 10)),
                10f, HEAD_R, TAIL_MIN_R, STEP_PX, ws));
        assertNoWindingHolesAndNoSpikes(ws);

        // Two-point short stroke where tail disk is engulfed by head disk
        assertTrue(SwipeTrailGeometry.buildRibbon(
                Arrays.asList(tp(100, 100, 0), tp(105, 100, 320)),
                320f, HEAD_R, TAIL_MIN_R, STEP_PX, ws));
        assertNoWindingHolesAndNoSpikes(ws);

        // Two-point normal stroke
        assertTrue(SwipeTrailGeometry.buildRibbon(
                Arrays.asList(tp(50, 100, 0), tp(250, 120, 100)),
                100f, HEAD_R, TAIL_MIN_R, STEP_PX, ws));
        assertMonotonicRadii(ws);
        assertNoWindingHolesAndNoSpikes(ws);

        // Identical timestamps on all points still taper monotonically with zero divide-by-zero
        List<YandexT9ProtoModels.TouchPoint> sameTs = Arrays.asList(
                tp(50, 100, 42), tp(150, 80, 42), tp(250, 120, 42), tp(350, 90, 42));
        assertTrue(SwipeTrailGeometry.buildRibbon(sameTs, 42f, HEAD_R, TAIL_MIN_R, STEP_PX, ws));
        assertMonotonicRadii(ws);
        assertTrue(ws.spineRadius[0] < ws.spineRadius[ws.spineCount - 1]);
        assertNoWindingHolesAndNoSpikes(ws);

        // Non-finite raw arrays are skipped safely without NaN/Inf
        float[] xs = new float[] {Float.NaN, 50f, Float.POSITIVE_INFINITY, 150f, 250f};
        float[] ys = new float[] {100f, 100f, 100f, 110f, 120f};
        float[] ts = new float[] {0f, 10f, 20f, 50f, 90f};
        assertTrue(SwipeTrailGeometry.buildRibbon(
                xs, ys, ts, xs.length, 90f, HEAD_R, TAIL_MIN_R, STEP_PX, ws));
        assertNoWindingHolesAndNoSpikes(ws);

        // Out-of-order timestamps are sanitized monotonically
        List<YandexT9ProtoModels.TouchPoint> jitterTs = Arrays.asList(
                tp(50, 100, 100), tp(140, 100, 80), tp(230, 100, 150));
        assertTrue(SwipeTrailGeometry.buildRibbon(jitterTs, 150f, HEAD_R, TAIL_MIN_R, STEP_PX, ws));
        assertMonotonicRadii(ws);
        assertNoWindingHolesAndNoSpikes(ws);
    }

    @Test
    public void testContinuousTailExpiryAndSmoothReleaseFade() {
        List<YandexT9ProtoModels.TouchPoint> pts = Arrays.asList(
                tp(0, 100, 0),
                tp(200, 100, 200),
                tp(400, 100, 400));

        SwipeTrailGeometry.RibbonWorkspace ws = new SwipeTrailGeometry.RibbonWorkspace();

        // At t = 480ms, cutoff = 100ms -> tail interpolates smoothly to x = 100 (midway between 0 & 200)
        assertTrue(SwipeTrailGeometry.buildRibbon(pts, 480f, HEAD_R, TAIL_MIN_R, STEP_PX, ws));
        assertEquals(100f, ws.spineX[0], 1.5f);
        assertEquals(400f, ws.spineX[ws.spineCount - 1], 0.5f);
        assertMonotonicRadii(ws);

        // At t = 530ms, cutoff = 150ms -> tail slides smoothly forward to x = 150 (no popping!)
        assertTrue(SwipeTrailGeometry.buildRibbon(pts, 530f, HEAD_R, TAIL_MIN_R, STEP_PX, ws));
        assertEquals(150f, ws.spineX[0], 1.5f);

        // Once displayTime > lastTs + TRAIL_LIFETIME_MS, ribbon expires cleanly
        assertFalse(SwipeTrailGeometry.buildRibbon(
                pts, 400f + SwipeTrailGeometry.TRAIL_LIFETIME_MS + 10f,
                HEAD_R, TAIL_MIN_R, STEP_PX, ws));
        assertFalse(ws.hasOutline());

        // Release fade alpha is smooth and monotonically decreasing from 255 -> 0
        int prevAlpha = SwipeTrailGeometry.computeReleaseFadeAlpha(0L);
        assertEquals(SwipeTrailGeometry.ACTIVE_TRAIL_ALPHA, prevAlpha);
        for (long dt = 10L; dt <= SwipeTrailGeometry.TRAIL_FADE_OUT_MS; dt += 10L) {
            int alpha = SwipeTrailGeometry.computeReleaseFadeAlpha(dt);
            assertTrue("Release fade alpha must decrease monotonically", alpha <= prevAlpha);
            assertTrue(alpha >= 0 && alpha <= 255);
            prevAlpha = alpha;
        }
        assertEquals(0, SwipeTrailGeometry.computeReleaseFadeAlpha(
                SwipeTrailGeometry.TRAIL_FADE_OUT_MS));
        assertEquals(0, SwipeTrailGeometry.computeReleaseFadeAlpha(
                SwipeTrailGeometry.TRAIL_FADE_OUT_MS + 500L));
    }

    @Test
    public void testSinglePassClosedContourAndWorkspaceReuseInvariant() {
        // Build a long swipe then a short swipe into the SAME workspace: verifies zero stale
        // vertices survive reuse and that the entire ribbon is emitted as ONE single closed loop.
        SwipeTrailGeometry.RibbonWorkspace ws = new SwipeTrailGeometry.RibbonWorkspace();

        List<YandexT9ProtoModels.TouchPoint> longSwipe = Arrays.asList(
                tp(40, 100, 0), tp(140, 70, 50), tp(240, 130, 100),
                tp(340, 80, 150), tp(440, 120, 200), tp(540, 90, 250));
        assertTrue(SwipeTrailGeometry.buildRibbon(longSwipe, 250f, HEAD_R, TAIL_MIN_R, STEP_PX, ws));
        int longVerts = ws.outlineCount;
        assertTrue(longVerts > 40);

        // Adjacent vertices around the closed contour (including closing edge last -> 0) stay tightly
        // spaced — proving a single continuous boundary without disconnected per-segment jumps.
        float maxEdgeStep = 0f;
        for (int i = 0; i < ws.outlineCount; i++) {
            int next = (i + 1) % ws.outlineCount;
            float edgeLen = (float) Math.hypot(
                    ws.outlineX[next] - ws.outlineX[i],
                    ws.outlineY[next] - ws.outlineY[i]);
            if (edgeLen > maxEdgeStep) {
                maxEdgeStep = edgeLen;
            }
        }
        assertTrue("Closed contour must have continuous perimeter without segment jumps (max="
                + maxEdgeStep + ")", maxEdgeStep <= HEAD_R * 2.1f);

        // Reusing the same workspace for a short stroke resets cleanly
        List<YandexT9ProtoModels.TouchPoint> shortSwipe = Arrays.asList(
                tp(50, 50, 0), tp(110, 50, 40));
        assertTrue(SwipeTrailGeometry.buildRibbon(shortSwipe, 40f, HEAD_R, TAIL_MIN_R, STEP_PX, ws));
        assertTrue(ws.outlineCount < longVerts);
        assertNoWindingHolesAndNoSpikes(ws);
    }

    @Test
    public void testResolveTrailColorMatchesMaterialYouAndCustomThemes() {
        int darkSurface = 0xFF1B1D22;
        int lightSurface = 0xFFECEFF4;
        int monetDarkBlue = 0xFFB0C5E8;
        int monetLightBlue = 0xFF3A5F94;

        // 1. Material You Dynamic Dark (Photo 1): muted slate-blue Enter key shares Monet hue ->
        //    selects exact Material You system_accent1_200 periwinkle-blue.
        int resolvedDynamicDark = SwipeTrailGeometry.resolveTrailColor(
                0xFF394457, monetDarkBlue, darkSurface, true);
        assertEquals(monetDarkBlue, resolvedDynamicDark);

        // 2. Material You Dynamic Light: pale blue container Enter key -> exact system_accent1_600.
        int resolvedDynamicLight = SwipeTrailGeometry.resolveTrailColor(
                0xFFD3E3FD, monetLightBlue, lightSurface, false);
        assertEquals(monetLightBlue, resolvedDynamicLight);

        // 3. Custom vivid green theme on a blue-wallpaper phone -> preserves vivid green directly.
        int vividGreen = 0xFF4CAF50;
        assertEquals(vividGreen, SwipeTrailGeometry.resolveTrailColor(
                vividGreen, monetDarkBlue, darkSurface, true));

        // 4. Custom dark tonal green theme -> lifts to legible green pastel, does NOT flip to blue.
        int darkTonalGreen = 0xFF264D28;
        int liftedGreen = SwipeTrailGeometry.resolveTrailColor(
                darkTonalGreen, monetDarkBlue, darkSurface, true);
        float[] hsv = new float[3];
        SwipeTrailGeometry.rgbToHsv(liftedGreen, hsv);
        assertTrue("Expected green hue ~120deg, got " + hsv[0],
                SwipeTrailGeometry.hueDistanceDegrees(hsv[0], 122f) < 20f);
        assertTrue("Lifted color must have strong contrast against dark surface",
                SwipeTrailGeometry.contrastRatio(liftedGreen, darkSurface) >= 3.0f);

        // 5. Neutral monochrome grey Enter key -> prefers Monet if available, else blue fallback.
        assertEquals(monetDarkBlue, SwipeTrailGeometry.resolveTrailColor(
                0xFF3C4043, monetDarkBlue, darkSurface, true));
        assertEquals(SwipeTrailGeometry.DEFAULT_DARK_TRAIL_COLOR,
                SwipeTrailGeometry.resolveTrailColor(0xFF3C4043, null, darkSurface, true));

        // 6. API 26-30 fallbacks (no Monet, no sampled action key): opaque & high contrast.
        int darkFallback = SwipeTrailGeometry.resolveTrailColor(null, null, darkSurface, true);
        int lightFallback = SwipeTrailGeometry.resolveTrailColor(null, null, lightSurface, false);
        assertEquals(SwipeTrailGeometry.DEFAULT_DARK_TRAIL_COLOR, darkFallback);
        assertEquals(SwipeTrailGeometry.DEFAULT_LIGHT_TRAIL_COLOR, lightFallback);
        assertEquals(0xFF, (darkFallback >>> 24) & 0xFF);
        assertEquals(0xFF, (lightFallback >>> 24) & 0xFF);
        assertTrue(SwipeTrailGeometry.contrastRatio(darkFallback, darkSurface) >= 3.0f);
        assertTrue(SwipeTrailGeometry.contrastRatio(lightFallback, lightSurface) >= 3.0f);
    }
}
