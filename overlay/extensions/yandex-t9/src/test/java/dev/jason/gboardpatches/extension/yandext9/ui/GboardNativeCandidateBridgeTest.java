package dev.jason.gboardpatches.extension.yandext9.ui;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import dev.jason.gboardpatches.extension.yandext9.engine.YandexT9ProtoModels;

/**
 * Pure-JVM JUnit 4 unit tests for {@link GboardNativeCandidateBridge} slot planning, selector
 * matching, stock-center capture guards, and header tap slop classification.
 */
public final class GboardNativeCandidateBridgeTest {

    private static YandexT9ProtoModels.SuggestionItem item(String text) {
        return new YandexT9ProtoModels.SuggestionItem(text, 0, "", null);
    }

    @Test
    public void testPlanSlotsThreeCardsVerbatimDiffersAutocorrectBold() {
        List<YandexT9ProtoModels.SuggestionItem> suggestions = Arrays.asList(
                item("привет"),
                item("привт"),
                item("пришлите"));

        GboardNativeCandidateBridge.SlotAssignment plan =
                GboardNativeCandidateBridge.planSlots(suggestions, "привт", true, 3);

        assertTrue(plan.hasContent);
        assertArrayEquals(new String[] {"привт", "привет", "пришлите"}, plan.texts);
        assertArrayEquals(new int[] {-1, 0, 2}, plan.suggestionIndices);
        assertArrayEquals(new boolean[] {false, true, false}, plan.boldFlags);
        assertEquals("привт | привет* | пришлите",
                GboardNativeCandidateBridge.formatSlotSummary(plan));
    }

    @Test
    public void testPlanSlotsThreeCardsVerbatimDiffersNoAutocorrectNotBold() {
        List<YandexT9ProtoModels.SuggestionItem> suggestions = Arrays.asList(
                item("привет"),
                item("пришлите"));

        GboardNativeCandidateBridge.SlotAssignment plan =
                GboardNativeCandidateBridge.planSlots(suggestions, "при", false, 3);

        assertTrue(plan.hasContent);
        assertArrayEquals(new String[] {"при", "привет", "пришлите"}, plan.texts);
        assertArrayEquals(new int[] {-1, 0, 1}, plan.suggestionIndices);
        assertArrayEquals(new boolean[] {false, false, false}, plan.boldFlags);
    }

    @Test
    public void testPlanSlotsThreeCardsVerbatimEqualsTop0NeverBold() {
        List<YandexT9ProtoModels.SuggestionItem> suggestions = Arrays.asList(
                item("привет"),
                item("приветствие"),
                item("приветик"));

        GboardNativeCandidateBridge.SlotAssignment plan =
                GboardNativeCandidateBridge.planSlots(suggestions, "привет", true, 3);

        assertTrue(plan.hasContent);
        assertArrayEquals(new String[] {"приветствие", "привет", "приветик"}, plan.texts);
        assertArrayEquals(new int[] {1, 0, 2}, plan.suggestionIndices);
        assertArrayEquals(new boolean[] {false, false, false}, plan.boldFlags);
    }

    @Test
    public void testPlanSlotsThreeCardsNextWordEmptyVerbatim() {
        List<YandexT9ProtoModels.SuggestionItem> suggestions = Arrays.asList(
                item("как"),
                item("что"),
                item("дела"));

        GboardNativeCandidateBridge.SlotAssignment plan =
                GboardNativeCandidateBridge.planSlots(suggestions, "", false, 3);

        assertTrue(plan.hasContent);
        assertArrayEquals(new String[] {"что", "как", "дела"}, plan.texts);
        assertArrayEquals(new int[] {1, 0, 2}, plan.suggestionIndices);
        assertArrayEquals(new boolean[] {false, false, false}, plan.boldFlags);
    }

    @Test
    public void testPlanSlotsThreeCardsSingleSuggestionClearsSideSlots() {
        List<YandexT9ProtoModels.SuggestionItem> suggestions =
                Collections.singletonList(item("привет"));

        GboardNativeCandidateBridge.SlotAssignment plan =
                GboardNativeCandidateBridge.planSlots(suggestions, "привет", false, 3);

        assertTrue(plan.hasContent);
        assertArrayEquals(new String[] {"", "привет", ""}, plan.texts);
        assertArrayEquals(new int[] {-1, 0, -1}, plan.suggestionIndices);
        assertArrayEquals(new boolean[] {false, false, false}, plan.boldFlags);
    }

    @Test
    public void testPlanSlotsBeyondThreeClearedToEmpty() {
        List<YandexT9ProtoModels.SuggestionItem> suggestions = Arrays.asList(
                item("привет"),
                item("пришлите"),
                item("привык"),
                item("приём"),
                item("приз"));

        GboardNativeCandidateBridge.SlotAssignment plan =
                GboardNativeCandidateBridge.planSlots(suggestions, "при", true, 5);

        assertTrue(plan.hasContent);
        assertEquals(5, plan.size());
        assertArrayEquals(new String[] {"при", "привет", "пришлите", "", ""}, plan.texts);
        assertArrayEquals(new int[] {-1, 0, 1, -1, -1}, plan.suggestionIndices);
        assertArrayEquals(new boolean[] {false, true, false, false, false}, plan.boldFlags);
    }

    @Test
    public void testPlanSlotsDeduplicatesPreservingOriginalIndices() {
        List<YandexT9ProtoModels.SuggestionItem> suggestions = Arrays.asList(
                item("привет"),
                item("привет"),
                item("при"),
                item("пришлите"));

        GboardNativeCandidateBridge.SlotAssignment plan =
                GboardNativeCandidateBridge.planSlots(suggestions, "при", true, 3);

        assertArrayEquals(new String[] {"при", "привет", "пришлите"}, plan.texts);
        assertArrayEquals(new int[] {-1, 0, 3}, plan.suggestionIndices);
        assertArrayEquals(new boolean[] {false, true, false}, plan.boldFlags);
    }

    @Test
    public void testPlanSlotsTwoCardsAutocorrectShowsVerbatimInSecondSlot() {
        List<YandexT9ProtoModels.SuggestionItem> suggestions = Arrays.asList(
                item("привет"),
                item("пришлите"));

        GboardNativeCandidateBridge.SlotAssignment plan =
                GboardNativeCandidateBridge.planSlots(suggestions, "привкт", true, 2);

        assertTrue(plan.hasContent);
        assertArrayEquals(new String[] {"привет", "привкт"}, plan.texts);
        assertArrayEquals(new int[] {0, -1}, plan.suggestionIndices);
        assertArrayEquals(new boolean[] {true, false}, plan.boldFlags);
    }

    @Test
    public void testPlanSlotsTwoCardsWithoutAutocorrectShowsTop0AndTop1() {
        List<YandexT9ProtoModels.SuggestionItem> suggestions = Arrays.asList(
                item("привет"),
                item("пришлите"));

        GboardNativeCandidateBridge.SlotAssignment plan =
                GboardNativeCandidateBridge.planSlots(suggestions, "при", false, 2);

        assertTrue(plan.hasContent);
        assertArrayEquals(new String[] {"привет", "пришлите"}, plan.texts);
        assertArrayEquals(new int[] {0, 1}, plan.suggestionIndices);
        assertArrayEquals(new boolean[] {false, false}, plan.boldFlags);
    }

    @Test
    public void testPlanSlotsOneCardRespectsAutocorrectBold() {
        List<YandexT9ProtoModels.SuggestionItem> suggestions = Arrays.asList(
                item("привет"),
                item("пришлите"));

        GboardNativeCandidateBridge.SlotAssignment boldPlan =
                GboardNativeCandidateBridge.planSlots(suggestions, "привкт", true, 1);
        assertArrayEquals(new String[] {"привет"}, boldPlan.texts);
        assertArrayEquals(new int[] {0}, boldPlan.suggestionIndices);
        assertArrayEquals(new boolean[] {true}, boldPlan.boldFlags);

        GboardNativeCandidateBridge.SlotAssignment plainPlan =
                GboardNativeCandidateBridge.planSlots(suggestions, "привкт", false, 1);
        assertArrayEquals(new String[] {"привет"}, plainPlan.texts);
        assertArrayEquals(new boolean[] {false}, plainPlan.boldFlags);
    }

    @Test
    public void testPlanSlotsHandlesEmptyOrInvalidInputs() {
        GboardNativeCandidateBridge.SlotAssignment zero =
                GboardNativeCandidateBridge.planSlots(
                        Collections.singletonList(item("hello")), "he", true, 0);
        assertFalse(zero.hasContent);
        assertEquals(0, zero.size());

        GboardNativeCandidateBridge.SlotAssignment empty =
                GboardNativeCandidateBridge.planSlots(
                        Arrays.asList(null, item("")), "he", true, 3);
        assertFalse(empty.hasContent);
        assertArrayEquals(new String[] {"", "", ""}, empty.texts);
        assertArrayEquals(new int[] {-1, -1, -1}, empty.suggestionIndices);
    }

    @Test
    public void testSelectorTokenRespectsCompleteBoundaries() {
        assertTrue(GboardNativeCandidateBridge.hasSelectorToken(
                ".keytop.for-candidate-key", ".for-candidate-key"));
        assertTrue(GboardNativeCandidateBridge.hasSelectorToken(
                ".for-candidate-key.with-popup", ".for-candidate-key"));
        assertTrue(GboardNativeCandidateBridge.hasSelectorToken(
                ".bg-chip-item-suggestion.for-candidate-key", ".for-candidate-key"));
        assertFalse(GboardNativeCandidateBridge.hasSelectorToken(
                ".keytop.for-candidate-keyboard", ".for-candidate-key"));
        assertFalse(GboardNativeCandidateBridge.hasSelectorToken(
                ".keytop.with-popup", ".for-candidate-key"));
    }

    @Test
    public void testHeaderIconAndCandidatesAreaClassifiers() {
        assertTrue(GboardNativeCandidateBridge.isExcludedHeaderIconTag(".icon.for-access-point-icon"));
        assertTrue(GboardNativeCandidateBridge.isExcludedHeaderIconTag(".background-icon.for-mic"));
        assertTrue(GboardNativeCandidateBridge.isExcludedHeaderIconTag(".entry"));
        assertFalse(GboardNativeCandidateBridge.isExcludedHeaderIconTag(".keytop.for-candidate-key"));

        assertTrue(GboardNativeCandidateBridge.isCandidatesAreaTagOrName(".candidates-area", ""));
        assertTrue(GboardNativeCandidateBridge.isCandidatesAreaTagOrName("", "suggestion_strip_view"));
        assertFalse(GboardNativeCandidateBridge.isCandidatesAreaTagOrName(".toolbar-area", "access_points"));
    }

    @Test
    public void testStockCenterCaptureGuardIgnoresOwnWritesAndCapturesFreshDelight5() {
        // First observation before we have injected anything -> capture stock text.
        assertTrue(GboardNativeCandidateBridge.shouldCaptureStockCenterText(
                "garden", null, false, false));
        // Reading back our own injected text -> do NOT overwrite captured stock text.
        assertFalse(GboardNativeCandidateBridge.shouldCaptureStockCenterText(
                "привет", "привет", true, false));
        // Gboard Delight5 wrote a new stock text different from our injection -> capture it!
        assertTrue(GboardNativeCandidateBridge.shouldCaptureStockCenterText(
                "garden", "привет", true, false));
        // Re-entrant mutation guard active -> NEVER capture.
        assertFalse(GboardNativeCandidateBridge.shouldCaptureStockCenterText(
                "garden", null, false, true));
    }

    @Test
    public void testStockCenterCaptureIgnoresNextWordModeAndResetsOnVerbatimChange() {
        // Next-word bar mode (empty/null verbatim) must NEVER capture Gboard next-word text.
        assertFalse(GboardNativeCandidateBridge.shouldCaptureStockCenterText(
                "как", null, false, false, ""));
        assertFalse(GboardNativeCandidateBridge.shouldCaptureStockCenterText(
                "как", "дела", true, false, null));

        // Active composing mode captures differing stock text and ignores own injected text.
        assertTrue(GboardNativeCandidateBridge.shouldCaptureStockCenterText(
                "как", "кек", true, false, "кек"));
        assertFalse(GboardNativeCandidateBridge.shouldCaptureStockCenterText(
                "привет", "привет", true, false, "привет"));

        // Reference-identity change captures fresh Gboard setText() even when characters match
        // lastInjectedText (e.g. Gboard keeping "как" across "ка" -> "кап" after we injected "как").
        assertTrue(GboardNativeCandidateBridge.shouldCaptureStockCenterText(
                "как", "как", true, true, false, "кап"));
        assertFalse(GboardNativeCandidateBridge.shouldCaptureStockCenterText(
                "как", "как", false, true, false, "кап"));
        assertFalse(GboardNativeCandidateBridge.shouldCaptureStockCenterText(
                "как", "как", true, true, false, ""));

        // Synchronous UI-thread composing update clears stale captured text BEFORE Gboard receives
        // ACTION_UP, and ignores repeated notifications for the same composing word.
        assertTrue(GboardNativeCandidateBridge.shouldResetCapturedStockCenter("П", "Пр"));
        assertTrue(GboardNativeCandidateBridge.shouldResetCapturedStockCenter("Привет", ""));
        assertTrue(GboardNativeCandidateBridge.shouldResetCapturedStockCenter("", "как"));
        assertTrue(GboardNativeCandidateBridge.shouldResetCapturedStockCenter("", ""));
        assertFalse(GboardNativeCandidateBridge.shouldResetCapturedStockCenter("кек", "кек"));

        // bindCandidates() syncs liveComposingVerbatim when empty (swipe) or when async prefix
        // reconciliation expanded it into a longer word ending with liveComposingVerbatim, while
        // ignoring stale shorter or Backspace-prefix binds so VSYNC capture never regresses.
        assertTrue(GboardNativeCandidateBridge.shouldSyncLiveComposingFromBind("", "привет"));
        assertTrue(GboardNativeCandidateBridge.shouldSyncLiveComposingFromBind("ление", "посление"));
        assertTrue(GboardNativeCandidateBridge.shouldSyncLiveComposingFromBind("л", "посл"));
        assertTrue(GboardNativeCandidateBridge.shouldSyncLiveComposingFromBind("Ление", "посление"));
        assertFalse(GboardNativeCandidateBridge.shouldSyncLiveComposingFromBind("посление", "посление"));
        assertFalse(GboardNativeCandidateBridge.shouldSyncLiveComposingFromBind("ке", "к"));
        assertFalse(GboardNativeCandidateBridge.shouldSyncLiveComposingFromBind("рос", "роси"));
        assertFalse(GboardNativeCandidateBridge.shouldSyncLiveComposingFromBind("посление", ""));
    }

    @Test
    public void testTouchSlopThreshold() {
        assertTrue(GboardNativeCandidateBridge.isWithinTouchSlop(3f, 4f, 16f));
        assertTrue(GboardNativeCandidateBridge.isWithinTouchSlop(16f, 0f, 16f));
        assertFalse(GboardNativeCandidateBridge.isWithinTouchSlop(12f, 12f, 16f));
    }

    @Test
    public void testEmptyRediscoveryThrottleBypassesImmediatelyOnHeaderChildChange() {
        // Same header children within 32ms window -> throttle (caller schedules coalesced retry).
        assertTrue(GboardNativeCandidateBridge.shouldThrottleEmptyRediscovery(10L, false, 32L));
        // Header children swapped (Toolbar -> Candidates) at 10ms -> NEVER throttle!
        assertFalse(GboardNativeCandidateBridge.shouldThrottleEmptyRediscovery(10L, true, 32L));
        // Throttle window elapsed -> proceed immediately.
        assertFalse(GboardNativeCandidateBridge.shouldThrottleEmptyRediscovery(32L, false, 32L));
        assertFalse(GboardNativeCandidateBridge.shouldThrottleEmptyRediscovery(50L, false, 32L));
    }

    @Test
    public void testMiddleSuppressionProtectsFullWidthAndEdgeOverlappingViews() {
        // Header spans [0..1080], [⊞] ends at 144, [🎙] starts at 936 -> middle is [144..936].
        int headerW = 1080;
        int minX = 144;
        int maxX = 936;

        // Untagged full-width leaf background / blur / divider spanning [0..1080] -> PROTECTED.
        assertFalse(GboardNativeCandidateBridge.isEligibleForMiddleSuppression(
                0, 1080, minX, maxX, headerW));
        // Near-full-width (>= 85%) container spanning [70..1010] -> PROTECTED (recurse into kids).
        assertFalse(GboardNativeCandidateBridge.isEligibleForMiddleSuppression(
                70, 1010, minX, maxX, headerW));
        // View overlapping left [⊞] edge [100..260] -> PROTECTED.
        assertFalse(GboardNativeCandidateBridge.isEligibleForMiddleSuppression(
                100, 260, minX, maxX, headerW));
        // View overlapping right [🎙] edge [840..980] -> PROTECTED.
        assertFalse(GboardNativeCandidateBridge.isEligibleForMiddleSuppression(
                840, 980, minX, maxX, headerW));
        // Middle toolbar icon [200..320] strictly inside [144..936] -> SUPPRESSED.
        assertTrue(GboardNativeCandidateBridge.isEligibleForMiddleSuppression(
                200, 320, minX, maxX, headerW));
        // Middle candidates strip [150..930] (72% < 85%) strictly inside [144..936] -> SUPPRESSED.
        assertTrue(GboardNativeCandidateBridge.isEligibleForMiddleSuppression(
                150, 930, minX, maxX, headerW));
        // Wide tablet container [144..936] on 900px header where 792/900 = 88% >= 85% -> PROTECTED.
        assertFalse(GboardNativeCandidateBridge.isEligibleForMiddleSuppression(
                54, 846, 54, 846, 900));
    }

    @Test
    public void testChildStateFlagsDetectLaidOutTransitionForSiblingCards() {
        int hiddenUnlaidOut = GboardNativeCandidateBridge.computeChildStateFlags(false, 0, 0);
        int visibleUnlaidOut = GboardNativeCandidateBridge.computeChildStateFlags(true, 0, 0);
        int visibleZeroHeight = GboardNativeCandidateBridge.computeChildStateFlags(true, 280, 0);
        int visibleLaidOut = GboardNativeCandidateBridge.computeChildStateFlags(true, 280, 96);

        assertEquals(0, hiddenUnlaidOut);
        assertEquals(1, visibleUnlaidOut);
        assertEquals(1, visibleZeroHeight);
        assertEquals(3, visibleLaidOut);
        assertTrue(visibleUnlaidOut != visibleLaidOut);
    }
}
