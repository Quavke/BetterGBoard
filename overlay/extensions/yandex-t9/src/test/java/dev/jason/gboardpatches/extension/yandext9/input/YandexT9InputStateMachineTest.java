package dev.jason.gboardpatches.extension.yandext9.input;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import dev.jason.gboardpatches.extension.yandext9.diagnostics.YandexT9Diagnostics;
import dev.jason.gboardpatches.extension.yandext9.engine.YandexNeurocorrectEngine;
import dev.jason.gboardpatches.extension.yandext9.engine.YandexT9Engine;
import dev.jason.gboardpatches.extension.yandext9.engine.YandexT9ProtoModels;

/**
 * Pure-JVM JUnit 4 unit tests for {@link YandexT9InputController} and
 * {@link GboardKeyLayoutInspector}.
 */
public final class YandexT9InputStateMachineTest {
    private static final long LONG_PRESS_MS = 400L;
    private static final float TOUCH_SLOP_PX = 16f;
    private static final Executor DIRECT_EXECUTOR = new Executor() {
        @Override
        public void execute(Runnable command) {
            command.run();
        }
    };

    private static YandexT9InputController newController(
            YandexT9InputController.EnginePort engine,
            YandexT9InputController.NeurocorrectPort neuro,
            YandexT9InputController.SettingsPort settings,
            YandexT9InputController.UiPort ui) {
        return new YandexT9InputController(
                engine, neuro, settings, ui, LONG_PRESS_MS, TOUCH_SLOP_PX,
                DIRECT_EXECUTOR, YandexT9InputController.FAST_SPACE_WAIT_MS);
    }

    /**
     * Simulates stock Gboard committing a key natively whenever {@code controller.onTouchEvent}
     * returns {@code false} (pass-through).
     */
    private static boolean tapLetterPassThrough(
            YandexT9InputController controller,
            GboardKeyLayoutInspector.LayoutSnapshot layout,
            YandexT9InputController.TextEditorPort editor,
            String keyLabel,
            String expectedNativeCommit,
            long downTimeMs) {
        GboardKeyLayoutInspector.KeyInfo key = findKeyByText(layout, keyLabel);
        assertNotNull("Missing test key: " + keyLabel, key);
        assertFalse(controller.onTouchEvent(
                layout, editor, YandexT9InputController.ACTION_DOWN,
                0, key.centerX(), key.centerY(), downTimeMs));
        boolean consumed = controller.onTouchEvent(
                layout, editor, YandexT9InputController.ACTION_UP,
                0, key.centerX(), key.centerY(), downTimeMs + 30L);
        if (!consumed) {
            editor.commitText(expectedNativeCommit, 1);
        }
        return consumed;
    }

    @Test
    public void testTypingSpacebarAutocorrectAndBackspaceUndo() {
        FakeEngine engine = new FakeEngine("ru");
        FakeNeurocorrect neuro = new FakeNeurocorrect();
        FakeSettings settings = new FakeSettings();
        FakeUi ui = new FakeUi();
        FakeTextEditor editor = new FakeTextEditor();
        GboardKeyLayoutInspector.LayoutSnapshot ruLayout = buildRussianLayout();

        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Arrays.asList(
                        new YandexT9ProtoModels.SuggestionItem("привет", 0, "", null),
                        new YandexT9ProtoModels.SuggestionItem("привт", 0, "", null)),
                true,
                Collections.<String>emptyList(),
                false);

        YandexT9InputController controller = newController(engine, neuro, settings, ui);
        controller.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "org.telegram.messenger"),
                false);

        // Type "привт" -> ordinary letter taps PASS THROUGH natively (return false, ZERO ACTION_CANCEL!)
        long t = 1000L;
        for (String ch : new String[] {"п", "р", "и", "в", "т"}) {
            assertFalse("Ordinary letter tap must pass through natively to Gboard",
                    tapLetterPassThrough(controller, ruLayout, editor, ch, ch, t));
            t += 90L;
        }

        assertEquals("привт", editor.getFullText());
        assertEquals("привт", controller.getComposingWord());
        assertTrue(ui.lastWillAutocorrect);
        assertEquals("Ordinary letter taps must emit 0 synthetic cancels", 0, ui.syntheticCancelCount);
        assertEquals(1, engine.layoutUpdateCount);

        // Tap spacebar -> autocorrects to "привет " (intercepted!)
        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Collections.singletonList(
                        new YandexT9ProtoModels.SuggestionItem("как", 0, "", null)),
                false,
                Collections.<String>emptyList(),
                false);
        GboardKeyLayoutInspector.KeyInfo spaceKey = findKeyByKind(
                ruLayout, GboardKeyLayoutInspector.KeyKind.SPACE);
        assertNotNull(spaceKey);
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, spaceKey.centerX(), spaceKey.centerY(), t));
        assertTrue(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, spaceKey.centerX(), spaceKey.centerY(), t + 35L));
        t += 100L;

        assertEquals("привет ", editor.getFullText());
        assertEquals("", controller.getComposingWord());
        assertEquals("привт->привет", engine.lastAcceptedRecord);
        assertEquals(1, ui.syntheticCancelCount);

        // 1-tap Backspace -> undoes autocorrection and restores literal "привт" as composing
        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Arrays.asList(
                        new YandexT9ProtoModels.SuggestionItem("привет", 0, "", null),
                        new YandexT9ProtoModels.SuggestionItem("привт", 0, "", null)),
                true,
                Collections.<String>emptyList(),
                false);
        GboardKeyLayoutInspector.KeyInfo backspaceKey = findKeyByKind(
                ruLayout, GboardKeyLayoutInspector.KeyKind.BACKSPACE);
        assertNotNull(backspaceKey);
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, backspaceKey.centerX(), backspaceKey.centerY(), t));
        assertTrue(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, backspaceKey.centerX(), backspaceKey.centerY(), t + 35L));
        t += 100L;

        assertEquals("привт", editor.getFullText());
        assertEquals("привт", controller.getComposingWord());
        assertFalse("Undone word must not immediately highlight autocorrect again",
                ui.lastWillAutocorrect);

        // Tapping spacebar again (no autocorrect, stock center null) passes Space through natively!
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, spaceKey.centerX(), spaceKey.centerY(), t));
        assertFalse("Non-autocorrect Space with safe stock center must pass through natively",
                controller.onTouchEvent(
                        ruLayout, editor, YandexT9InputController.ACTION_UP,
                        0, spaceKey.centerX(), spaceKey.centerY(), t + 35L));
        editor.commitText(" ", 1);

        assertEquals("привт ", editor.getFullText());
    }

    @Test
    public void testSwipeTypingAndCandidateReplacement() {
        FakeEngine engine = new FakeEngine("ru");
        FakeNeurocorrect neuro = new FakeNeurocorrect();
        FakeSettings settings = new FakeSettings();
        FakeUi ui = new FakeUi();
        FakeTextEditor editor = new FakeTextEditor();
        GboardKeyLayoutInspector.LayoutSnapshot ruLayout = buildRussianLayout();

        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Arrays.asList(
                        new YandexT9ProtoModels.SuggestionItem("привет", 0, "", null),
                        new YandexT9ProtoModels.SuggestionItem("приветик", 0, "", null)),
                false,
                Collections.<String>emptyList(),
                false);

        YandexT9InputController controller = newController(engine, neuro, settings, ui);
        controller.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "com.example.chat"),
                false);

        GboardKeyLayoutInspector.KeyInfo k1 = findKeyByText(ruLayout, "п");
        GboardKeyLayoutInspector.KeyInfo k2 = findKeyByText(ruLayout, "р");
        GboardKeyLayoutInspector.KeyInfo k3 = findKeyByText(ruLayout, "т");
        assertNotNull(k1);
        assertNotNull(k2);
        assertNotNull(k3);

        // ACTION_DOWN passes through; ACTION_MOVE past threshold triggers synthetic cancel + trail
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, k1.centerX(), k1.centerY(), 1000L));
        assertTrue(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_MOVE,
                0, k2.centerX(), k2.centerY(), 1040L));
        assertTrue(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_MOVE,
                0, k3.centerX(), k3.centerY(), 1090L));
        assertTrue(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, k3.centerX(), k3.centerY(), 1130L));

        assertEquals(1, ui.syntheticCancelCount);
        assertTrue(ui.swipeTrailUpdateCount >= 2);
        assertTrue(ui.swipeTrailClearCount >= 1);
        assertTrue(ui.runOnUiThreadCount >= 1);
        assertTrue(engine.lastQueryWasSwipe);
        assertTrue(engine.lastQueryPointCount >= 3);
        assertEquals("привет", editor.getFullText());
        assertEquals("привет", controller.getComposingWord());

        // Tap alternative candidate #1 -> replaces composing swiped word + space
        engine.nextQueryResult = YandexT9ProtoModels.SuggestionsResult.empty();
        controller.onCandidateClicked(1, "приветик", editor);
        assertEquals("приветик ", editor.getFullText());
        assertEquals("привет->приветик", engine.lastAcceptedRecord);

        // Verify leading space insertion when swiping directly after non-whitespace text
        FakeTextEditor editorNoSpace = new FakeTextEditor();
        editorNoSpace.commitText("привет", 1);
        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Collections.singletonList(
                        new YandexT9ProtoModels.SuggestionItem("мир", 0, "", null)),
                false,
                Collections.<String>emptyList(),
                false);
        assertFalse(controller.onTouchEvent(
                ruLayout, editorNoSpace, YandexT9InputController.ACTION_DOWN,
                0, k1.centerX(), k1.centerY(), 2000L));
        assertTrue(controller.onTouchEvent(
                ruLayout, editorNoSpace, YandexT9InputController.ACTION_MOVE,
                0, k3.centerX(), k3.centerY(), 2060L));
        assertTrue(controller.onTouchEvent(
                ruLayout, editorNoSpace, YandexT9InputController.ACTION_UP,
                0, k3.centerX(), k3.centerY(), 2110L));
        assertEquals("привет мир", editorNoSpace.getFullText());
    }

    @Test
    public void testPasswordAndNumericFieldPassThrough() {
        int[] ineligibleInputTypes = new int[] {
                0,
                YandexT9InputController.TYPE_CLASS_NUMBER,
                YandexT9InputController.TYPE_CLASS_TEXT
                        | YandexT9InputController.TYPE_TEXT_VARIATION_PASSWORD,
                YandexT9InputController.TYPE_CLASS_TEXT
                        | YandexT9InputController.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
                YandexT9InputController.TYPE_CLASS_TEXT
                        | YandexT9InputController.TYPE_TEXT_VARIATION_WEB_PASSWORD,
                YandexT9InputController.TYPE_CLASS_TEXT
                        | YandexT9InputController.TYPE_TEXT_VARIATION_URI,
                YandexT9InputController.TYPE_CLASS_TEXT
                        | YandexT9InputController.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
                YandexT9InputController.TYPE_CLASS_TEXT
                        | YandexT9InputController.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS,
                YandexT9InputController.TYPE_CLASS_TEXT
                        | YandexT9InputController.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        };

        GboardKeyLayoutInspector.LayoutSnapshot enLayout = buildEnglishLayout();
        GboardKeyLayoutInspector.KeyInfo keyQ = findKeyByText(enLayout, "q");
        assertNotNull(keyQ);

        for (int inputType : ineligibleInputTypes) {
            FakeEngine engine = new FakeEngine("en");
            FakeNeurocorrect neuro = new FakeNeurocorrect();
            FakeSettings settings = new FakeSettings();
            FakeUi ui = new FakeUi();
            FakeTextEditor editor = new FakeTextEditor();

            YandexT9InputController controller = new YandexT9InputController(
                    engine, neuro, settings, ui, LONG_PRESS_MS, TOUCH_SLOP_PX);
            YandexT9InputController.EditorFieldInfo field =
                    new YandexT9InputController.EditorFieldInfo(inputType, "com.android.chrome");
            assertFalse("Expected ineligible inputType=0x" + Integer.toHexString(inputType),
                    field.isEligibleForT9());

            controller.onInputViewStarted(field, false);
            assertFalse(controller.onTouchEvent(
                    enLayout, editor, YandexT9InputController.ACTION_DOWN,
                    0, keyQ.centerX(), keyQ.centerY(), 100L));
            assertFalse(controller.onTouchEvent(
                    enLayout, editor, YandexT9InputController.ACTION_UP,
                    0, keyQ.centerX(), keyQ.centerY(), 140L));
            assertEquals(0, ui.syntheticCancelCount);
            assertEquals("", editor.getFullText());
            assertEquals(0, engine.queryCount);
        }
    }

    @Test
    public void testMissingDictionaryFallbackToStockGboard() {
        FakeEngine engine = new FakeEngine(); // No dictionaries loaded!
        FakeNeurocorrect neuro = new FakeNeurocorrect();
        FakeSettings settings = new FakeSettings();
        settings.coreEngineReady = false;
        FakeUi ui = new FakeUi();
        FakeTextEditor editor = new FakeTextEditor();
        GboardKeyLayoutInspector.LayoutSnapshot ruLayout = buildRussianLayout();

        YandexT9InputController controller = newController(engine, neuro, settings, ui);
        controller.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "com.example.notes"),
                false);
        assertTrue("First-run setup banner should appear when core engine is missing",
                ui.setupBannerShown);

        GboardKeyLayoutInspector.KeyInfo keyP = findKeyByText(ruLayout, "п");
        assertNotNull(keyP);
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, keyP.centerX(), keyP.centerY(), 100L));
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, keyP.centerX(), keyP.centerY(), 140L));

        assertEquals(0, ui.syntheticCancelCount);
        assertEquals("", editor.getFullText());

        // Dismissing setup banner hides bar and persists flag
        controller.onSetupBannerDismissed();
        assertTrue(settings.setupBannerDismissed);
        assertTrue(ui.barHidden);

        // Symbols/numeric keyboard (<15 letter keys) also falls through transparently
        FakeEngine loadedEngine = new FakeEngine("en");
        settings.coreEngineReady = true;
        YandexT9InputController loadedController = newController(
                loadedEngine, neuro, settings, ui);
        loadedController.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "com.example.notes"),
                false);
        GboardKeyLayoutInspector.LayoutSnapshot symbolsLayout = buildSymbolsLayout();
        assertFalse(symbolsLayout.isAlphabeticKeyboard());
        assertFalse(loadedController.onTouchEvent(
                symbolsLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, 50f, 50f, 200L));
        assertFalse(loadedController.onTouchEvent(
                symbolsLayout, editor, YandexT9InputController.ACTION_UP,
                0, 50f, 50f, 240L));
        assertEquals(0, loadedEngine.queryCount);
    }

    @Test
    public void testLongPressAndSpacebarTrackpadDelegation() {
        FakeEngine engine = new FakeEngine("en");
        FakeNeurocorrect neuro = new FakeNeurocorrect();
        FakeSettings settings = new FakeSettings();
        FakeUi ui = new FakeUi();
        FakeTextEditor editor = new FakeTextEditor();
        GboardKeyLayoutInspector.LayoutSnapshot enLayout = buildEnglishLayout();

        YandexT9InputController controller = newController(engine, neuro, settings, ui);
        controller.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "com.example.editor"),
                false);

        // 1. Long-press on letter key delegates to stock Gboard (no synthetic cancel)
        GboardKeyLayoutInspector.KeyInfo keyA = findKeyByText(enLayout, "a");
        assertNotNull(keyA);
        assertFalse(controller.onTouchEvent(
                enLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, keyA.centerX(), keyA.centerY(), 1000L));
        assertFalse(controller.onTouchEvent(
                enLayout, editor, YandexT9InputController.ACTION_MOVE,
                0, keyA.centerX() + 2f, keyA.centerY(), 1450L));
        assertFalse(controller.onTouchEvent(
                enLayout, editor, YandexT9InputController.ACTION_UP,
                0, keyA.centerX() + 2f, keyA.centerY(), 1500L));
        assertEquals(0, ui.syntheticCancelCount);
        assertEquals("", editor.getFullText());

        // 2. Horizontal drag on spacebar while composing delegates to stock Cursor Trackpad
        assertFalse(tapLetterPassThrough(controller, enLayout, editor, "a", "a", 2000L));
        assertEquals("a", controller.getComposingWord());
        int cancelsAfterTap = ui.syntheticCancelCount;

        GboardKeyLayoutInspector.KeyInfo spaceKey = findKeyByKind(
                enLayout, GboardKeyLayoutInspector.KeyKind.SPACE);
        assertNotNull(spaceKey);
        assertFalse(controller.onTouchEvent(
                enLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, spaceKey.centerX(), spaceKey.centerY(), 2100L));
        assertFalse(controller.onTouchEvent(
                enLayout, editor, YandexT9InputController.ACTION_MOVE,
                0, spaceKey.centerX() + 40f, spaceKey.centerY(), 2150L));
        assertFalse(controller.onTouchEvent(
                enLayout, editor, YandexT9InputController.ACTION_UP,
                0, spaceKey.centerX() + 60f, spaceKey.centerY(), 2200L));
        assertEquals("Spacebar drag must not emit synthetic cancel",
                cancelsAfterTap, ui.syntheticCancelCount);
        assertEquals("a", editor.getFullText());
        assertEquals("Spacebar trackpad delegation must reset composing state",
                "", controller.getComposingWord());
    }

    @Test
    public void testNeurocorrectChipReplacesSentenceInBatchEdit() {
        FakeEngine engine = new FakeEngine("ru");
        FakeNeurocorrect neuro = new FakeNeurocorrect();
        neuro.available = true;
        FakeSettings settings = new FakeSettings();
        settings.neurocorrectEnabled = true;
        FakeUi ui = new FakeUi();
        FakeTextEditor editor = new FakeTextEditor();
        editor.commitText("привет как ", 1);
        GboardKeyLayoutInspector.LayoutSnapshot ruLayout = buildRussianLayout();

        YandexT9InputController controller = newController(engine, neuro, settings, ui);
        controller.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "org.telegram.messenger"),
                false);

        // Type "дела" and press space -> triggers neurocorrect on "привет как дела"
        long t = 100L;
        for (String ch : new String[] {"д", "е", "л", "а"}) {
            assertFalse(tapLetterPassThrough(controller, ruLayout, editor, ch, ch, t));
            t += 60L;
        }
        GboardKeyLayoutInspector.KeyInfo spaceKey = findKeyByKind(
                ruLayout, GboardKeyLayoutInspector.KeyKind.SPACE);
        assertNotNull(spaceKey);
        assertFalse(controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, spaceKey.centerX(), spaceKey.centerY(), t));
        assertFalse(controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, spaceKey.centerX(), spaceKey.centerY(), t + 30L));
        editor.commitText(" ", 1);

        assertEquals("привет как дела", neuro.lastRequestedSentence);
        assertNotNull(neuro.lastCallback);

        // Deliver async correction result
        neuro.lastCallback.onResult("привет как дела", "Привет, как дела?", 0.91f);
        assertEquals("привет как дела", ui.lastNeuroOriginal);
        assertEquals("Привет, как дела?", ui.lastNeuroCorrected);

        // User taps neurocorrect chip -> replaces sentence preserving trailing space in batch edit
        int batchCountBefore = editor.batchEditCount;
        controller.onNeurocorrectClicked("привет как дела", "Привет, как дела?", editor);
        assertEquals("Привет, как дела? ", editor.getFullText());
        assertEquals(batchCountBefore + 1, editor.batchEditCount);
        assertEquals(0, editor.activeBatchDepth);
    }

    @Test
    public void testLocaleDetectionFromAlphabetAndSubtype() {
        assertEquals("ru", GboardKeyLayoutInspector.detectLocale(
                codePointsOf("йцукенгшщзхъфывапролджэячсмитьбю"), "ru-RU"));
        assertEquals("uk", GboardKeyLayoutInspector.detectLocale(
                codePointsOf("йцукенгшщзхїфівапролджєячсмитьбю"), "ru-RU"));
        assertEquals("be", GboardKeyLayoutInspector.detectLocale(
                codePointsOf("йцукенгшўзхфывапролджэячсмітьбю"), "ru-RU"));
        assertEquals("kk", GboardKeyLayoutInspector.detectLocale(
                codePointsOf("әіңғүұқөһйцукенгшщзхфывапролджэячсмитьбю"), "ru-RU"));
        assertEquals("en", GboardKeyLayoutInspector.detectLocale(
                codePointsOf("qwertyuiopasdfghjklzxcvbnm"), "en_US"));
        assertEquals("de", GboardKeyLayoutInspector.detectLocale(
                codePointsOf("qwertzuiopüasdfghjklöäyxcvbnm"), null));
        assertEquals("tr", GboardKeyLayoutInspector.detectLocale(
                codePointsOf("qwertyuıopğüasdfghjklşizxcvbnmöç"), null));
        assertNull(GboardKeyLayoutInspector.normalizePrimaryLanguage("   "));
        assertEquals("he", GboardKeyLayoutInspector.normalizePrimaryLanguage("iw_IL"));
    }

    @Test
    public void testMultiTouchThirdTapAndPunctuationEnter() {
        FakeEngine engine = new FakeEngine("ru");
        FakeNeurocorrect neuro = new FakeNeurocorrect();
        FakeSettings settings = new FakeSettings();
        FakeUi ui = new FakeUi();
        FakeTextEditor editor = new FakeTextEditor();
        GboardKeyLayoutInspector.LayoutSnapshot ruLayout = buildRussianLayout();

        YandexT9InputController controller = newController(engine, neuro, settings, ui);
        controller.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "org.telegram.messenger"),
                false);

        GboardKeyLayoutInspector.KeyInfo kP = findKeyByText(ruLayout, "п");
        GboardKeyLayoutInspector.KeyInfo kR = findKeyByText(ruLayout, "р");
        GboardKeyLayoutInspector.KeyInfo kI = findKeyByText(ruLayout, "и");
        GboardKeyLayoutInspector.KeyInfo kDot = findKeyByText(ruLayout, ".");
        GboardKeyLayoutInspector.KeyInfo kEnter = findKeyByKind(
                ruLayout, GboardKeyLayoutInspector.KeyKind.ENTER);
        assertNotNull(kP);
        assertNotNull(kR);
        assertNotNull(kI);
        assertNotNull(kDot);
        assertNotNull(kEnter);

        // 1. Overlapping 3-tap sequence while ptr0 stays down: ptr0 DOWN 'п', ptr1 DOWN/UP 'р',
        //    ptr2 DOWN/UP 'и', ptr0 final UP -> all pass through natively with ZERO ACTION_CANCEL,
        //    and none of the 3 letters are dropped or reordered!
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, kP.centerX(), kP.centerY(), 1000L));
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_POINTER_DOWN,
                1, kR.centerX(), kR.centerY(), 1030L));
        editor.commitText("п", 1); // Gboard native rollover commit on ptr1 DOWN
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_POINTER_UP,
                1, kR.centerX(), kR.centerY(), 1060L));
        editor.commitText("р", 1);
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_POINTER_DOWN,
                2, kI.centerX(), kI.centerY(), 1090L));
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_POINTER_UP,
                2, kI.centerX(), kI.centerY(), 1120L));
        editor.commitText("и", 1);
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, kP.centerX(), kP.centerY(), 1150L));

        assertEquals("при", editor.getFullText());
        assertEquals("при", controller.getComposingWord());
        assertEquals("Multi-touch letter typing must emit 0 synthetic cancels",
                0, ui.syntheticCancelCount);

        // 2. Overlapping letter + punctuation '.' -> passes through cleanly and clears composing on '.' UP
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, kP.centerX(), kP.centerY(), 2000L));
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_POINTER_DOWN,
                1, kDot.centerX(), kDot.centerY(), 2030L));
        editor.commitText("п", 1);
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_POINTER_UP,
                1, kDot.centerX(), kDot.centerY(), 2060L));
        editor.commitText(".", 1);
        assertEquals("Composing must finalize on clause punctuation", "", controller.getComposingWord());
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, kP.centerX(), kP.centerY(), 2090L));
        assertEquals("прип.", editor.getFullText());

        // 3. Overlapping letter + ENTER -> passes through cleanly, finalizes composing, marks layout dirty
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, kR.centerX(), kR.centerY(), 3000L));
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_POINTER_DOWN,
                1, kEnter.centerX(), kEnter.centerY(), 3030L));
        editor.commitText("р", 1);
        assertEquals("", controller.getComposingWord());
        assertTrue(controller.isLayoutCacheDirtyForTest());
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_POINTER_UP,
                1, kEnter.centerX(), kEnter.centerY(), 3060L));
        editor.commitText("\n", 1);
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, kR.centerX(), kR.centerY(), 3090L));
        assertEquals("прип.р\n", editor.getFullText());
    }

    @Test
    public void testLayoutResyncAfterSessionEnd() {
        FakeEngine engine = new FakeEngine("ru");
        FakeNeurocorrect neuro = new FakeNeurocorrect();
        FakeSettings settings = new FakeSettings();
        FakeUi ui = new FakeUi();
        FakeTextEditor editor = new FakeTextEditor();
        GboardKeyLayoutInspector.LayoutSnapshot ruLayout = buildRussianLayout();
        GboardKeyLayoutInspector.KeyInfo kP = findKeyByText(ruLayout, "п");
        assertNotNull(kP);

        YandexT9InputController controller = newController(engine, neuro, settings, ui);
        YandexT9InputController.EditorFieldInfo field =
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "com.example.app");

        controller.onInputViewStarted(field, false);
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, kP.centerX(), kP.centerY(), 100L);
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, kP.centerX(), kP.centerY(), 140L);
        assertEquals(1, engine.layoutUpdateCount);

        // Session ends (e.g. user opens SetupActivity which calls YandexT9Engine.release())
        controller.onSessionEnded();
        controller.onInputViewStarted(field, false);

        // Returning with the exact same layout MUST re-sync ProximityInfo with the engine
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, kP.centerX(), kP.centerY(), 500L);
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, kP.centerX(), kP.centerY(), 540L);
        assertEquals(2, engine.layoutUpdateCount);
    }

    @Test
    public void testDivergedAutocorrectBackspacePassThrough() {
        FakeEngine engine = new FakeEngine("ru");
        FakeNeurocorrect neuro = new FakeNeurocorrect();
        FakeSettings settings = new FakeSettings();
        FakeUi ui = new FakeUi();
        FakeTextEditor editor = new FakeTextEditor();
        GboardKeyLayoutInspector.LayoutSnapshot ruLayout = buildRussianLayout();

        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Collections.singletonList(
                        new YandexT9ProtoModels.SuggestionItem("привет", 0, "", null)),
                true,
                Collections.<String>emptyList(),
                false);

        YandexT9InputController controller = newController(engine, neuro, settings, ui);
        controller.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "org.telegram.messenger"),
                false);

        GboardKeyLayoutInspector.KeyInfo kP = findKeyByText(ruLayout, "п");
        GboardKeyLayoutInspector.KeyInfo spaceKey = findKeyByKind(
                ruLayout, GboardKeyLayoutInspector.KeyKind.SPACE);
        GboardKeyLayoutInspector.KeyInfo backspaceKey = findKeyByKind(
                ruLayout, GboardKeyLayoutInspector.KeyKind.BACKSPACE);
        assertNotNull(kP);
        assertNotNull(spaceKey);
        assertNotNull(backspaceKey);

        // Type 'п' (native pass-through) and autocorrect to "привет " on space
        assertFalse(tapLetterPassThrough(controller, ruLayout, editor, "п", "п", 100L));
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, spaceKey.centerX(), spaceKey.centerY(), 200L);
        assertTrue(controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, spaceKey.centerX(), spaceKey.centerY(), 240L));
        assertEquals("привет ", editor.getFullText());
        int cancelsBefore = ui.syntheticCancelCount;

        // External app edit changes text before cursor so "привет " no longer matches
        editor.commitText("другое", 1);

        // Backspace must pass through cleanly to stock Gboard without cancelling or swallowing!
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, backspaceKey.centerX(), backspaceKey.centerY(), 400L));
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, backspaceKey.centerX(), backspaceKey.centerY(), 440L));
        assertEquals("Diverged autocorrect Backspace must not emit synthetic cancel",
                cancelsBefore, ui.syntheticCancelCount);
    }

    @Test
    public void testPlaceholderSubtypeAndSpacebarLocaleInference() {
        // Placeholder / undefined subtypes must be stripped so Latin never resolves to "zz".
        assertNull(GboardKeyLayoutInspector.normalizePrimaryLanguage("zz"));
        assertNull(GboardKeyLayoutInspector.normalizePrimaryLanguage("zz-ZZ"));
        assertNull(GboardKeyLayoutInspector.normalizePrimaryLanguage("zz_US"));
        assertNull(GboardKeyLayoutInspector.normalizePrimaryLanguage("und"));
        assertNull(GboardKeyLayoutInspector.normalizePrimaryLanguage("mul"));
        assertNull(GboardKeyLayoutInspector.normalizePrimaryLanguage("zxx"));
        assertNull(GboardKeyLayoutInspector.normalizePrimaryLanguage(""));

        List<Integer> enCodes = codePointsOf("qwertyuiopasdfghjklzxcvbnm");
        List<Integer> ruCodes = codePointsOf("йцукенгшщзхъфывапролджэячсмитьбю");

        assertEquals("en", GboardKeyLayoutInspector.detectLocale(enCodes, "zz"));
        assertEquals("en", GboardKeyLayoutInspector.detectLocale(enCodes, "und"));
        assertEquals("ru", GboardKeyLayoutInspector.detectLocale(ruCodes, "zz"));
        assertEquals("ru", GboardKeyLayoutInspector.detectLocale(ruCodes, "zxx"));

        // Spacebar label inference overrides placeholder subtype and respects active script.
        assertEquals("ru", GboardKeyLayoutInspector.inferLocaleFromSpacebarLabel("Русский"));
        assertEquals("en", GboardKeyLayoutInspector.inferLocaleFromSpacebarLabel("QWERTY"));
        assertEquals("en", GboardKeyLayoutInspector.inferLocaleFromSpacebarLabel("English (US)"));
        assertEquals("uk", GboardKeyLayoutInspector.inferLocaleFromSpacebarLabel("Українська"));
        assertEquals("be", GboardKeyLayoutInspector.inferLocaleFromSpacebarLabel("Беларуская"));
        assertEquals("kk", GboardKeyLayoutInspector.inferLocaleFromSpacebarLabel("Қазақша"));
        assertEquals("de", GboardKeyLayoutInspector.inferLocaleFromSpacebarLabel("Deutsch (QWERTY)"));
        assertEquals("fr", GboardKeyLayoutInspector.inferLocaleFromSpacebarLabel("Français"));
        assertEquals("es", GboardKeyLayoutInspector.inferLocaleFromSpacebarLabel("Español"));
        assertEquals("tr", GboardKeyLayoutInspector.inferLocaleFromSpacebarLabel("Türkçe"));
        assertNull(GboardKeyLayoutInspector.inferLocaleFromSpacebarLabel("Пробел"));

        assertEquals("ru", GboardKeyLayoutInspector.detectLocale(ruCodes, "zz", "Русский"));
        assertEquals("en", GboardKeyLayoutInspector.detectLocale(enCodes, "zz", "QWERTY"));
        assertEquals("de", GboardKeyLayoutInspector.detectLocale(enCodes, "zz", "Deutsch"));
        assertEquals("uk", GboardKeyLayoutInspector.detectLocale(ruCodes, "zz", "Українська"));

        // Bilingual spacebar labels pick the earliest script-compatible language name.
        assertEquals("ru", GboardKeyLayoutInspector.detectLocale(ruCodes, "zz", "Русский • English"));
        assertEquals("en", GboardKeyLayoutInspector.detectLocale(enCodes, "zz", "Русский • English"));
        assertEquals("ru", GboardKeyLayoutInspector.detectLocale(ruCodes, "zz", "Русский • Українська"));
        assertEquals("uk", GboardKeyLayoutInspector.detectLocale(ruCodes, "zz", "Українська • Русский"));
        assertEquals("de", GboardKeyLayoutInspector.detectLocale(enCodes, "zz", "Deutsch • English"));
        assertEquals("en", GboardKeyLayoutInspector.detectLocale(enCodes, "zz", "English • Deutsch"));
    }

    @Test
    public void testStructuralSoftKeyDefReflectionExtraction() {
        MockKeyData pressData = new MockKeyData("П");
        MockActionDef pressAction = new MockActionDef(
                MockActionType.PRESS,
                Collections.singletonList(pressData),
                Collections.singletonList("popup_ignored"));
        MockActionDef longPressAction = new MockActionDef(
                MockActionType.LONG_PRESS,
                Collections.singletonList(new MockKeyData("Ё")),
                Collections.singletonList("Ё"));
        MockSoftKeyDef letterDef = new MockSoftKeyDef(
                Arrays.asList(longPressAction, pressAction),
                Arrays.<CharSequence>asList("1", "П"),
                "П");

        GboardKeyLayoutInspector.SoftKeyDefInfo letterInfo =
                GboardKeyLayoutInspector.extractSoftKeyDefInfo(letterDef);
        assertNotNull(letterInfo);
        assertEquals("П", letterInfo.pressPayload);
        assertEquals("П", letterInfo.pickPrimaryLetter());
        assertEquals(2, letterInfo.labels.size());

        // Spacebar def: labels has language hint, PRESS payload has single space " ".
        MockSoftKeyDef spaceDef = new MockSoftKeyDef(
                Collections.singletonList(new MockActionDef(
                        MockActionType.PRESS,
                        Collections.singletonList(new MockKeyData(" ")),
                        Collections.<String>emptyList())),
                Collections.<CharSequence>singletonList("Русский"),
                "Пробел");
        GboardKeyLayoutInspector.SoftKeyDefInfo spaceInfo =
                GboardKeyLayoutInspector.extractSoftKeyDefInfo(spaceDef);
        assertNotNull(spaceInfo);
        assertEquals(" ", spaceInfo.pressPayload);
        assertEquals("Русский", spaceInfo.pickPrimaryDisplayLabel());
        assertNull(spaceInfo.pickPrimaryLetter());
    }

    @Test
    public void testAsyncStaleSelectionUpdatedPrefixDoesNotWipeComposing() {
        FakeEngine engine = new FakeEngine("ru");
        FakeNeurocorrect neuro = new FakeNeurocorrect();
        FakeSettings settings = new FakeSettings();
        FakeUi ui = new FakeUi();
        FakeTextEditor editor = new FakeTextEditor();
        FakeClock clock = new FakeClock(10_000L);
        GboardKeyLayoutInspector.LayoutSnapshot ruLayout = buildRussianLayout();

        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Collections.singletonList(
                        new YandexT9ProtoModels.SuggestionItem("привет", 0, "", null)),
                true,
                Collections.<String>emptyList(),
                false);

        YandexT9InputController controller = newController(engine, neuro, settings, ui);
        controller.setMonotonicClockForTest(clock);
        controller.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "org.telegram.messenger"),
                false);

        long t = 1000L;
        for (String ch : new String[] {"п", "р", "и", "в", "т"}) {
            assertFalse(tapLetterPassThrough(controller, ruLayout, editor, ch, ch, t));
            t += 50L;
            clock.advance(50L);
        }
        assertEquals("привт", controller.getComposingWord());
        assertFalse(ui.barHidden);

        // 1. Stale Binder callback within 250ms grace window skips Binder IPC & keeps state.
        clock.advance(100L);
        FakeTextEditor laggingEmptyEditor = new FakeTextEditor();
        controller.onSelectionUpdated(0, 0, laggingEmptyEditor);
        assertEquals("Typing grace window must skip getTextBeforeCursor Binder IPC",
                0, laggingEmptyEditor.textBeforeCursorCalls);
        assertEquals("привт", controller.getComposingWord());
        assertFalse(ui.barHidden);

        // 2. Stale Binder prefix ("при") AFTER 250ms grace but within 1000ms lag window keeps state.
        clock.advance(500L);
        FakeTextEditor stalePrefixEditor = new FakeTextEditor();
        stalePrefixEditor.setComposingText("при", 1);
        controller.onSelectionUpdated(3, 3, stalePrefixEditor);
        assertEquals("Stale prefix within lag window must not wipe composingWord",
                "привт", controller.getComposingWord());
        assertFalse("Stale prefix within lag window must not hide candidate bar", ui.barHidden);

        // 3. Mid-word cursor move to prefix ("при") AFTER >1000ms lag window DOES reset composing state.
        clock.advance(600L);
        controller.onSelectionUpdated(3, 3, stalePrefixEditor);
        assertEquals("Mid-word cursor move after lag window must reset composingWord",
                "", controller.getComposingWord());
        assertTrue("Mid-word cursor move after lag window must hide candidate bar", ui.barHidden);

        // 4. Genuine external cursor jump to unrelated text after grace window DOES reset state.
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, findKeyByText(ruLayout, "п").centerX(), findKeyByText(ruLayout, "п").centerY(), t);
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, findKeyByText(ruLayout, "п").centerX(), findKeyByText(ruLayout, "п").centerY(), t + 25L);
        clock.advance(400L);
        FakeTextEditor movedEditor = new FakeTextEditor();
        movedEditor.commitText("другое", 1);
        controller.onSelectionUpdated(6, 6, movedEditor);
        assertEquals("", controller.getComposingWord());
        assertTrue(ui.barHidden);
    }

    @Test
    public void testSingleShotAutoShiftAndCapsLockCapMode() {
        FakeEngine engine = new FakeEngine("ru");
        FakeNeurocorrect neuro = new FakeNeurocorrect();
        FakeSettings settings = new FakeSettings();
        FakeUi ui = new FakeUi();
        FakeTextEditor editor = new FakeTextEditor();
        GboardKeyLayoutInspector.LayoutSnapshot shiftedRuLayout = buildShiftedRussianLayout();
        assertTrue("Shifted layout must report shifted=true", shiftedRuLayout.shifted);

        YandexT9InputController controller = newController(engine, neuro, settings, ui);
        controller.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "org.telegram.messenger"),
                false);

        // 1. Single-shot auto-shift: 1st letter uppercase, 2nd+ lowercased ("Привет"), capMode=1.
        long t = 1000L;
        String[] word1Keys = new String[] {"П", "Р", "И", "В", "Е", "Т"};
        String[] word1Expected = new String[] {"П", "р", "и", "в", "е", "т"};
        for (int i = 0; i < word1Keys.length; i++) {
            assertFalse(tapLetterPassThrough(
                    controller, shiftedRuLayout, editor, word1Keys[i], word1Expected[i], t));
            t += 70L;
        }
        assertEquals("Привет", editor.getFullText());
        assertEquals("Привет", controller.getComposingWord());
        assertEquals(YandexT9InputController.CAP_MODE_FIRST_UPPER, engine.lastCapMode);
        assertTrue(engine.lastAutocorrectEnabled);

        // Commit word with Space -> next mid-sentence word stays lowercase even if Gboard stayed shifted.
        GboardKeyLayoutInspector.KeyInfo spaceKey = findKeyByKind(
                shiftedRuLayout, GboardKeyLayoutInspector.KeyKind.SPACE);
        assertNotNull(spaceKey);
        controller.onTouchEvent(shiftedRuLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, spaceKey.centerX(), spaceKey.centerY(), t);
        assertFalse(controller.onTouchEvent(shiftedRuLayout, editor, YandexT9InputController.ACTION_UP,
                0, spaceKey.centerX(), spaceKey.centerY(), t + 30L));
        editor.commitText(" ", 1);
        t += 100L;

        String[] word2Keys = new String[] {"К", "А", "К"};
        String[] word2Expected = new String[] {"к", "а", "к"};
        for (int i = 0; i < word2Keys.length; i++) {
            assertFalse(tapLetterPassThrough(
                    controller, shiftedRuLayout, editor, word2Keys[i], word2Expected[i], t));
            t += 70L;
        }
        assertEquals("Привет как", editor.getFullText());
        assertEquals("как", controller.getComposingWord());
        assertEquals(YandexT9InputController.CAP_MODE_LOWER, engine.lastCapMode);

        // Space before Caps Lock word.
        controller.onTouchEvent(shiftedRuLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, spaceKey.centerX(), spaceKey.centerY(), t);
        assertFalse(controller.onTouchEvent(shiftedRuLayout, editor, YandexT9InputController.ACTION_UP,
                0, spaceKey.centerX(), spaceKey.centerY(), t + 30L));
        editor.commitText(" ", 1);
        t += 100L;

        // 2. Double-tap Shift -> Caps Lock keeps all letters uppercase and passes capMode=2.
        GboardKeyLayoutInspector.KeyInfo shiftKey = findKeyByKind(
                shiftedRuLayout, GboardKeyLayoutInspector.KeyKind.SHIFT);
        assertNotNull(shiftKey);
        controller.onTouchEvent(shiftedRuLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, shiftKey.centerX(), shiftKey.centerY(), t);
        controller.onTouchEvent(shiftedRuLayout, editor, YandexT9InputController.ACTION_UP,
                0, shiftKey.centerX(), shiftKey.centerY(), t + 30L);
        t += 150L;
        controller.onTouchEvent(shiftedRuLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, shiftKey.centerX(), shiftKey.centerY(), t);
        controller.onTouchEvent(shiftedRuLayout, editor, YandexT9InputController.ACTION_UP,
                0, shiftKey.centerX(), shiftKey.centerY(), t + 30L);
        t += 100L;

        settings.autocorrectEnabled = false;
        for (String ch : new String[] {"Д", "Е", "Л", "А"}) {
            assertFalse(tapLetterPassThrough(controller, shiftedRuLayout, editor, ch, ch, t));
            t += 70L;
        }
        assertEquals("Привет как ДЕЛА", editor.getFullText());
        assertEquals("ДЕЛА", controller.getComposingWord());
        assertEquals(YandexT9InputController.CAP_MODE_ALL_CAPS, engine.lastCapMode);
        assertFalse("Autocorrect setting must flow to engine query", engine.lastAutocorrectEnabled);
    }

    @Test
    public void testCachedGestureLayoutPreservedAcrossGesture() {
        FakeEngine engine = new FakeEngine("ru");
        FakeNeurocorrect neuro = new FakeNeurocorrect();
        FakeSettings settings = new FakeSettings();
        FakeUi ui = new FakeUi();
        FakeTextEditor editor = new FakeTextEditor();
        GboardKeyLayoutInspector.LayoutSnapshot ruLayout = buildRussianLayout();
        GboardKeyLayoutInspector.KeyInfo keyP = findKeyByText(ruLayout, "п");
        assertNotNull(keyP);

        YandexT9InputController controller = newController(engine, neuro, settings, ui);
        controller.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "org.telegram.messenger"),
                false);

        controller.setCachedGestureLayoutForTest(ruLayout);
        assertFalse(controller.isLayoutCacheDirtyForTest());
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, keyP.centerX(), keyP.centerY(), 1000L));
        assertSame("cachedGestureLayout must stay valid after ACTION_DOWN",
                ruLayout, controller.getCachedGestureLayout());

        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_MOVE,
                0, keyP.centerX() + 2f, keyP.centerY(), 1020L));
        assertSame("cachedGestureLayout must stay valid during ACTION_MOVE",
                ruLayout, controller.getCachedGestureLayout());

        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, keyP.centerX() + 2f, keyP.centerY(), 1045L));
        assertSame("cachedGestureLayout must remain cached across consecutive taps",
                ruLayout, controller.getCachedGestureLayout());
        assertFalse("Ordinary letter tap must not dirty layout cache",
                controller.isLayoutCacheDirtyForTest());

        // Shift tap marks layout cache dirty so next ACTION_DOWN refreshes layout once
        GboardKeyLayoutInspector.KeyInfo shiftKey = findKeyByKind(
                ruLayout, GboardKeyLayoutInspector.KeyKind.SHIFT);
        assertNotNull(shiftKey);
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, shiftKey.centerX(), shiftKey.centerY(), 1100L);
        assertTrue("SHIFT tap must mark layout cache dirty", controller.isLayoutCacheDirtyForTest());

        // invalidateCachedLayout() marks cache dirty explicitly
        controller.setCachedGestureLayoutForTest(ruLayout);
        assertFalse(controller.isLayoutCacheDirtyForTest());
        controller.invalidateCachedLayout();
        assertTrue(controller.isLayoutCacheDirtyForTest());

        // ACTION_CANCEL clears cachedGestureLayout and marks dirty
        controller.setCachedGestureLayoutForTest(ruLayout);
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, keyP.centerX(), keyP.centerY(), 2000L);
        assertSame(ruLayout, controller.getCachedGestureLayout());
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_CANCEL,
                0, keyP.centerX(), keyP.centerY(), 2020L);
        assertNull(controller.getCachedGestureLayout());
        assertTrue(controller.isLayoutCacheDirtyForTest());

        // Fast 2-anchor snapshot validation guards: null safety + Shift / ?123 / language switch checks
        assertFalse(GboardKeyLayoutInspector.isSnapshotStillValid(null, null));
        assertFalse(GboardKeyLayoutInspector.isSnapshotStillValid(ruLayout, null));
        assertTrue(GboardKeyLayoutInspector.matchesAnchorLabels(
                "й", "й", true, true, "Русский", "Русский", "Пробел", "Пробел"));
        assertFalse("Shift change must invalidate anchor match",
                GboardKeyLayoutInspector.matchesAnchorLabels(
                        "й", "Й", true, true, "Русский", "Русский", "Пробел", "Пробел"));
        assertFalse("Symbols (?123) change must invalidate anchor match",
                GboardKeyLayoutInspector.matchesAnchorLabels(
                        "й", "1", true, true, "Русский", "Русский", "Пробел", "Пробел"));
        assertFalse("Language switch on letter key must invalidate anchor match",
                GboardKeyLayoutInspector.matchesAnchorLabels(
                        "й", "q", true, true, "Русский", "English", "Пробел", "Space"));
        assertFalse("Same-script spacebar language switch must invalidate anchor match",
                GboardKeyLayoutInspector.matchesAnchorLabels(
                        "й", "й", true, true, "Русский", "Українська", "Пробел", "Пробіл"));
    }

    @Test
    public void testArmSecondaryPointerPreservesGestureDownTimeForSyntheticCancel() {
        YandexT9Diagnostics.resetForTests();
        FakeEngine engine = new FakeEngine("ru");
        FakeNeurocorrect neuro = new FakeNeurocorrect();
        FakeSettings settings = new FakeSettings();
        FakeUi ui = new FakeUi();
        FakeTextEditor editor = new FakeTextEditor();
        GboardKeyLayoutInspector.LayoutSnapshot ruLayout = buildRussianLayout();
        GboardKeyLayoutInspector.KeyInfo keyP = findKeyByText(ruLayout, "п");
        GboardKeyLayoutInspector.KeyInfo keyR = findKeyByText(ruLayout, "р");
        GboardKeyLayoutInspector.KeyInfo spaceKey = findKeyByKind(
                ruLayout, GboardKeyLayoutInspector.KeyKind.SPACE);
        assertNotNull(keyP);
        assertNotNull(keyR);
        assertNotNull(spaceKey);

        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Collections.singletonList(
                        new YandexT9ProtoModels.SuggestionItem("привет", 0, "", null)),
                true, Collections.<String>emptyList(), false);

        YandexT9InputController controller = newController(engine, neuro, settings, ui);
        controller.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "org.telegram.messenger"),
                false);

        // Two-thumb letter rollover passes through natively without emitting synthetic cancel
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, keyP.centerX(), keyP.centerY(), 1000L));
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_POINTER_DOWN,
                1, keyR.centerX(), keyR.centerY(), 1035L));
        editor.commitText("п", 1);

        assertEquals("Secondary pointer must NOT overwrite gestureDownTimeMs",
                1000L, controller.getLastDownTimeMs());
        assertEquals(0, ui.syntheticCancelCount);

        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_POINTER_UP,
                1, keyR.centerX(), keyR.centerY(), 1065L));
        editor.commitText("р", 1);

        // Overlapping Space tap while ptr0 is still down -> synthetic cancel carries original downTime 1000L!
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_POINTER_DOWN,
                2, spaceKey.centerX(), spaceKey.centerY(), 1080L));
        assertTrue(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_POINTER_UP,
                2, spaceKey.centerX(), spaceKey.centerY(), 1095L));
        assertEquals("Synthetic cancel must carry original gestureDownTimeMs",
                1000L, ui.lastSyntheticCancelDownTimeMs);
        assertTrue(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, keyP.centerX(), keyP.centerY(), 1120L));
        assertEquals("привет ", editor.getFullText());
    }

    @Test
    public void testHostStripsComposingTapCandidateSpaceBackspaceSwipeZeroDuplication() {
        FakeEngine engine = new FakeEngine("ru", "en");
        FakeNeurocorrect neuro = new FakeNeurocorrect();
        FakeSettings settings = new FakeSettings();
        FakeUi ui = new FakeUi();
        HostStripsComposingEditor editor = new HostStripsComposingEditor();
        GboardKeyLayoutInspector.LayoutSnapshot ruLayout = buildRussianLayout();
        GboardKeyLayoutInspector.LayoutSnapshot shiftedRuLayout = buildShiftedRussianLayout();

        YandexT9InputController controller = newController(engine, neuro, settings, ui);
        controller.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "org.telegram.messenger"),
                false);

        // 1. Tap typing "Привкт" when host strips composing spans after EVERY edit -> ZERO duplication!
        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Arrays.asList(
                        new YandexT9ProtoModels.SuggestionItem("Привет", 0, "", null),
                        new YandexT9ProtoModels.SuggestionItem("Приветик", 0, "", null)),
                true,
                Collections.<String>emptyList(),
                false);
        long t = 1000L;
        String[] privktKeys = new String[] {"П", "Р", "И", "В", "К", "Т"};
        String[] privktExpected = new String[] {"П", "р", "и", "в", "к", "т"};
        for (int i = 0; i < privktKeys.length; i++) {
            assertFalse(tapLetterPassThrough(
                    controller, shiftedRuLayout, editor, privktKeys[i], privktExpected[i], t));
            t += 70L;
        }
        assertEquals("Привкт", editor.getFullText());
        assertEquals("Привкт", controller.getComposingWord());
        assertEquals("Привкт", ui.lastVerbatimTyped);
        assertEquals("Controller must never rely on setComposingText", 0, editor.setComposingCount);

        // 2. Candidate tap replaces "Привкт" -> "Привет " (never appends "ПривктПривет ").
        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Collections.singletonList(
                        new YandexT9ProtoModels.SuggestionItem("как", 0, "", null)),
                false, Collections.<String>emptyList(), false);
        controller.onCandidateClicked(0, "Привет", editor);
        assertEquals("Привет ", editor.getFullText());
        assertEquals("", ui.lastVerbatimTyped);

        // 3. Verbatim left-slot tap appends only space with zero delete/re-insert flash.
        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Collections.singletonList(
                        new YandexT9ProtoModels.SuggestionItem("другой", 0, "", null)),
                false, Collections.<String>emptyList(), false);
        for (String ch : new String[] {"р", "у", "д"}) {
            assertFalse(tapLetterPassThrough(controller, ruLayout, editor, ch, ch, t));
            t += 70L;
        }
        assertEquals("Привет руд", editor.getFullText());
        int deletesBeforeVerbatim = editor.deleteCount;
        controller.onCandidateClicked(0, "руд", editor);
        assertEquals("Привет руд ", editor.getFullText());
        assertEquals("Verbatim tap must not delete/re-insert existing text",
                deletesBeforeVerbatim, editor.deleteCount);

        // 4. Space autocorrect -> Backspace undo -> normal Backspace pass-through -> Space pass-through.
        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Collections.singletonList(
                        new YandexT9ProtoModels.SuggestionItem("мир", 0, "", null)),
                true, Collections.<String>emptyList(), false);
        for (String ch : new String[] {"м", "и", "т"}) {
            assertFalse(tapLetterPassThrough(controller, ruLayout, editor, ch, ch, t));
            t += 70L;
        }
        assertEquals("Привет руд мит", editor.getFullText());

        GboardKeyLayoutInspector.KeyInfo spaceKey = findKeyByKind(
                ruLayout, GboardKeyLayoutInspector.KeyKind.SPACE);
        GboardKeyLayoutInspector.KeyInfo bsKey = findKeyByKind(
                ruLayout, GboardKeyLayoutInspector.KeyKind.BACKSPACE);
        assertNotNull(spaceKey);
        assertNotNull(bsKey);

        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, spaceKey.centerX(), spaceKey.centerY(), t);
        assertTrue(controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, spaceKey.centerX(), spaceKey.centerY(), t + 30L));
        t += 80L;
        assertEquals("Привет руд мир ", editor.getFullText());

        // Undo autocorrect via Backspace (intercepted!)
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, bsKey.centerX(), bsKey.centerY(), t);
        assertTrue(controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, bsKey.centerX(), bsKey.centerY(), t + 30L));
        t += 80L;
        assertEquals("Привет руд мит", editor.getFullText());
        assertEquals("мит", controller.getComposingWord());
        assertEquals("мит", ui.lastVerbatimTyped);

        // Normal composing backspace passes through natively to Gboard (returns false!)
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, bsKey.centerX(), bsKey.centerY(), t);
        assertFalse("Ordinary composing Backspace must pass through natively",
                controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                        0, bsKey.centerX(), bsKey.centerY(), t + 30L));
        editor.deleteSurroundingText(1, 0);
        t += 80L;
        assertEquals("Привет руд ми", editor.getFullText());
        assertEquals("ми", controller.getComposingWord());

        // Non-autocorrect Space passes through natively (never duplicates "ми")
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, spaceKey.centerX(), spaceKey.centerY(), t);
        assertFalse(controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, spaceKey.centerX(), spaceKey.centerY(), t + 30L));
        editor.commitText(" ", 1);
        t += 80L;
        assertEquals("Привет руд ми ", editor.getFullText());

        // 5. Consecutive swipes + swipe-then-tap + swipe Backspace delete
        HostStripsComposingEditor swipeEditor = new HostStripsComposingEditor();
        GboardKeyLayoutInspector.KeyInfo kP = findKeyByText(ruLayout, "п");
        GboardKeyLayoutInspector.KeyInfo kT = findKeyByText(ruLayout, "т");
        GboardKeyLayoutInspector.KeyInfo kK = findKeyByText(ruLayout, "к");
        assertNotNull(kP);
        assertNotNull(kT);
        assertNotNull(kK);

        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Collections.singletonList(
                        new YandexT9ProtoModels.SuggestionItem("привет", 0, "", null)),
                false, Collections.<String>emptyList(), false);
        controller.onTouchEvent(ruLayout, swipeEditor, YandexT9InputController.ACTION_DOWN,
                0, kP.centerX(), kP.centerY(), t);
        controller.onTouchEvent(ruLayout, swipeEditor, YandexT9InputController.ACTION_MOVE,
                0, kT.centerX(), kT.centerY(), t + 40L);
        controller.onTouchEvent(ruLayout, swipeEditor, YandexT9InputController.ACTION_UP,
                0, kT.centerX(), kT.centerY(), t + 80L);
        t += 120L;
        assertEquals("привет", swipeEditor.getFullText());

        // Consecutive swipe "мир" inserts clean single space, ZERO duplication of "привет"
        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Collections.singletonList(
                        new YandexT9ProtoModels.SuggestionItem("мир", 0, "", null)),
                false, Collections.<String>emptyList(), false);
        controller.onTouchEvent(ruLayout, swipeEditor, YandexT9InputController.ACTION_DOWN,
                0, kP.centerX(), kP.centerY(), t);
        controller.onTouchEvent(ruLayout, swipeEditor, YandexT9InputController.ACTION_MOVE,
                0, kT.centerX(), kT.centerY(), t + 40L);
        controller.onTouchEvent(ruLayout, swipeEditor, YandexT9InputController.ACTION_UP,
                0, kT.centerX(), kT.centerY(), t + 80L);
        t += 120L;
        assertEquals("привет мир", swipeEditor.getFullText());

        // 1-tap Backspace deletes entire swiped word "мир" leaving "привет "
        controller.onTouchEvent(ruLayout, swipeEditor, YandexT9InputController.ACTION_DOWN,
                0, bsKey.centerX(), bsKey.centerY(), t);
        controller.onTouchEvent(ruLayout, swipeEditor, YandexT9InputController.ACTION_UP,
                0, bsKey.centerX(), bsKey.centerY(), t + 30L);
        t += 100L;
        assertEquals("привет ", swipeEditor.getFullText());

        // Swipe "дела" then immediately tap letter 'к' -> controller inserts space, Gboard commits 'к'
        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Collections.singletonList(
                        new YandexT9ProtoModels.SuggestionItem("дела", 0, "", null)),
                false, Collections.<String>emptyList(), false);
        controller.onTouchEvent(ruLayout, swipeEditor, YandexT9InputController.ACTION_DOWN,
                0, kP.centerX(), kP.centerY(), t);
        controller.onTouchEvent(ruLayout, swipeEditor, YandexT9InputController.ACTION_MOVE,
                0, kT.centerX(), kT.centerY(), t + 40L);
        controller.onTouchEvent(ruLayout, swipeEditor, YandexT9InputController.ACTION_UP,
                0, kT.centerX(), kT.centerY(), t + 80L);
        t += 120L;
        assertEquals("привет дела", swipeEditor.getFullText());

        assertFalse(tapLetterPassThrough(controller, ruLayout, swipeEditor, "к", "к", t));
        assertEquals("привет дела к", swipeEditor.getFullText());
    }

    @Test
    public void testStaleCandidateBarHiddenOnEmptySwitchSymbolsHoldHeaderAndNeuroDismiss() {
        FakeEngine engine = new FakeEngine("ru", "en");
        FakeNeurocorrect neuro = new FakeNeurocorrect();
        neuro.available = true;
        FakeSettings settings = new FakeSettings();
        settings.neurocorrectEnabled = true;
        FakeUi ui = new FakeUi();
        HostStripsComposingEditor editor = new HostStripsComposingEditor();
        FakeClock clock = new FakeClock(10_000L);
        GboardKeyLayoutInspector.LayoutSnapshot ruLayout = buildRussianLayout();
        GboardKeyLayoutInspector.LayoutSnapshot enLayout = buildEnglishLayout();
        GboardKeyLayoutInspector.LayoutSnapshot symbolsLayout = buildSymbolsLayout();

        YandexT9InputController controller = newController(engine, neuro, settings, ui);
        controller.setMonotonicClockForTest(clock);
        YandexT9InputController.EditorFieldInfo field =
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "org.telegram.messenger");
        controller.onInputViewStarted(field, false);

        // Enter next-word mode via Spacebar autocorrect
        GboardKeyLayoutInspector.KeyInfo kP = findKeyByText(ruLayout, "п");
        GboardKeyLayoutInspector.KeyInfo spaceKey = findKeyByKind(
                ruLayout, GboardKeyLayoutInspector.KeyKind.SPACE);
        GboardKeyLayoutInspector.KeyInfo bsKey = findKeyByKind(
                ruLayout, GboardKeyLayoutInspector.KeyKind.BACKSPACE);
        assertNotNull(kP);
        assertNotNull(spaceKey);
        assertNotNull(bsKey);

        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Collections.singletonList(
                        new YandexT9ProtoModels.SuggestionItem("привет", 0, "", null)),
                true, Collections.<String>emptyList(), false);
        assertFalse(tapLetterPassThrough(controller, ruLayout, editor, "п", "п", 1000L));

        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Collections.singletonList(
                        new YandexT9ProtoModels.SuggestionItem("как", 0, "", null)),
                false, Collections.<String>emptyList(), false);
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, spaceKey.centerX(), spaceKey.centerY(), 1100L);
        assertTrue(controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, spaceKey.centerX(), spaceKey.centerY(), 1130L));
        assertFalse("Next-word bar should be visible", ui.barHidden);
        assertEquals("привет ", editor.getFullText());

        // P1 #5: Stale onSelectionUpdated within 250ms grace must NOT clear lastAutocorrection!
        clock.advance(50L);
        HostStripsComposingEditor laggingEditor = new HostStripsComposingEditor();
        laggingEditor.commitText("п", 1);
        controller.onSelectionUpdated(1, 1, laggingEditor);
        assertFalse("Next-word bar must stay visible during grace for non-empty lag", ui.barHidden);

        // Undo must still work right after the stale selection event!
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, bsKey.centerX(), bsKey.centerY(), 1200L);
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, bsKey.centerX(), bsKey.centerY(), 1230L);
        assertEquals("п", editor.getFullText());

        // Re-commit via candidate click to re-enter next-word mode
        controller.onCandidateClicked(0, "привет", editor);
        assertFalse(ui.barHidden);

        // 1. Delete-to-empty hides next-word bar IMMEDIATELY with zero grace delay!
        HostStripsComposingEditor emptyEditor = new HostStripsComposingEditor();
        controller.onSelectionUpdated(0, 0, emptyEditor);
        assertTrue("Empty input must hide next-word bar immediately", ui.barHidden);

        // 2. Language switch while empty composing hides stale next-word bar
        controller.onCandidateClicked(0, "привет", editor);
        assertFalse(ui.barHidden);
        GboardKeyLayoutInspector.KeyInfo enShift = findKeyByKind(
                enLayout, GboardKeyLayoutInspector.KeyKind.SHIFT);
        assertNotNull(enShift);
        controller.onTouchEvent(enLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, enShift.centerX(), enShift.centerY(), 2000L);
        assertTrue("Locale switch must hide stale next-word bar", ui.barHidden);

        // 3. Switching to ?123 symbols layout hides bar
        controller.onCandidateClicked(0, "привет", editor);
        assertFalse(ui.barHidden);
        controller.onTouchEvent(symbolsLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, 50f, 50f, 2100L);
        assertTrue("Non-alphabetic ?123 layout must hide bar", ui.barHidden);

        // 4. Backspace hold delegation while composing hides bar
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, kP.centerX(), kP.centerY(), 2200L);
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, kP.centerX(), kP.centerY(), 2230L);
        assertFalse(ui.barHidden);
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, bsKey.centerX(), bsKey.centerY(), 2300L);
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_MOVE,
                0, bsKey.centerX(), bsKey.centerY(), 2750L);
        assertTrue("Backspace hold delegation must hide bar", ui.barHidden);
        assertEquals("", controller.getComposingWord());

        // 5. onInputViewStarted(..., restarting=true) also hides bar
        controller.onCandidateClicked(0, "привет", editor);
        assertFalse(ui.barHidden);
        controller.onInputViewStarted(field, true);
        assertTrue("restarting=true must still hide stale bar", ui.barHidden);

        // 6. onHeaderToolButtonTapped hides bar & clears composing without altering editor text
        HostStripsComposingEditor hdrEditor = new HostStripsComposingEditor();
        assertFalse(tapLetterPassThrough(controller, ruLayout, hdrEditor, "п", "п", 3000L));
        assertEquals("п", hdrEditor.getFullText());
        assertFalse(ui.barHidden);
        controller.onHeaderToolButtonTapped();
        assertTrue(ui.barHidden);
        assertEquals("", controller.getComposingWord());
        assertEquals("Header tool tap must not mutate editor text", "п", hdrEditor.getFullText());

        // 7. onNeurocorrectDismissed clears neuro banner and restores next-word candidates
        HostStripsComposingEditor neuroEditor = new HostStripsComposingEditor();
        neuroEditor.commitText("привет как ", 1);
        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Collections.singletonList(
                        new YandexT9ProtoModels.SuggestionItem("сегодня", 0, "", null)),
                false, Collections.<String>emptyList(), false);
        controller.onCandidateClicked(0, "дела", neuroEditor);
        assertNotNull(neuro.lastCallback);
        neuro.lastCallback.onResult("привет как дела", "Привет, как дела?", 0.92f);
        assertEquals("Привет, как дела?", ui.lastNeuroCorrected);

        controller.onNeurocorrectDismissed();
        assertNull(ui.lastNeuroOriginal);
        assertNull(ui.lastNeuroCorrected);
        assertFalse("Existing next-word candidates should re-render after dismissing neuro", ui.barHidden);
        assertEquals(1, ui.lastSuggestions.size());
        assertEquals("сегодня", ui.lastSuggestions.get(0).text);
    }

    @Test
    public void testClausePunctuationAutocorrectAndEllipsisGuard() {
        FakeEngine engine = new FakeEngine("ru");
        FakeNeurocorrect neuro = new FakeNeurocorrect();
        FakeSettings settings = new FakeSettings();
        FakeUi ui = new FakeUi();
        HostStripsComposingEditor editor = new HostStripsComposingEditor();
        GboardKeyLayoutInspector.LayoutSnapshot ruLayout = buildRussianLayout();

        YandexT9InputController controller = newController(engine, neuro, settings, ui);
        controller.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "org.telegram.messenger"),
                false);

        GboardKeyLayoutInspector.KeyInfo kDot = findKeyByText(ruLayout, ".");
        GboardKeyLayoutInspector.KeyInfo bsKey = findKeyByKind(
                ruLayout, GboardKeyLayoutInspector.KeyKind.BACKSPACE);
        assertNotNull(kDot);
        assertNotNull(bsKey);

        // 1. Typing "привт" with willAutocorrect=true then tapping '.' -> autocorrects to "привет."
        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Collections.singletonList(
                        new YandexT9ProtoModels.SuggestionItem("привет", 0, "", null)),
                true, Collections.<String>emptyList(), false);
        long t = 1000L;
        for (String ch : new String[] {"п", "р", "и", "в", "т"}) {
            assertFalse(tapLetterPassThrough(controller, ruLayout, editor, ch, ch, t));
            t += 60L;
        }
        assertFalse(controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, kDot.centerX(), kDot.centerY(), t));
        assertTrue(controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, kDot.centerX(), kDot.centerY(), t + 30L));
        t += 100L;
        assertEquals("привет.", editor.getFullText());

        // Backspace immediately undoes punctuation autocorrect back to "привт"
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, bsKey.centerX(), bsKey.centerY(), t);
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, bsKey.centerX(), bsKey.centerY(), t + 30L);
        t += 100L;
        assertEquals("привт", editor.getFullText());
        assertEquals("привт", controller.getComposingWord());

        // 2. Candidate click auto-space -> '.' strips auto-space cleanly -> "..." works without spaces!
        HostStripsComposingEditor ellipsisEditor = new HostStripsComposingEditor();
        controller.onCandidateClicked(0, "Привет", ellipsisEditor);
        assertEquals("Привет ", ellipsisEditor.getFullText());

        // Dot #1 strips auto-space (intercepted, NO trailing space appended)
        assertFalse(controller.onTouchEvent(ruLayout, ellipsisEditor, YandexT9InputController.ACTION_DOWN,
                0, kDot.centerX(), kDot.centerY(), t));
        assertTrue(controller.onTouchEvent(ruLayout, ellipsisEditor, YandexT9InputController.ACTION_UP,
                0, kDot.centerX(), kDot.centerY(), t + 30L));
        t += 80L;
        assertEquals("Привет.", ellipsisEditor.getFullText());

        // Dot #2 & #3 pass through to stock Gboard cleanly (simulating stock Gboard inserting '.')
        assertFalse(controller.onTouchEvent(ruLayout, ellipsisEditor, YandexT9InputController.ACTION_DOWN,
                0, kDot.centerX(), kDot.centerY(), t));
        assertFalse(controller.onTouchEvent(ruLayout, ellipsisEditor, YandexT9InputController.ACTION_UP,
                0, kDot.centerX(), kDot.centerY(), t + 30L));
        ellipsisEditor.commitText(".", 1);
        t += 80L;
        assertFalse(controller.onTouchEvent(ruLayout, ellipsisEditor, YandexT9InputController.ACTION_DOWN,
                0, kDot.centerX(), kDot.centerY(), t));
        assertFalse(controller.onTouchEvent(ruLayout, ellipsisEditor, YandexT9InputController.ACTION_UP,
                0, kDot.centerX(), kDot.centerY(), t + 30L));
        ellipsisEditor.commitText(".", 1);
        assertEquals("Привет...", ellipsisEditor.getFullText());
    }

    @Test
    public void testShiftFastDoubleTapAtSentenceStartAndTwoThumbNonPrintableRollover() {
        FakeEngine engine = new FakeEngine("ru");
        FakeNeurocorrect neuro = new FakeNeurocorrect();
        FakeSettings settings = new FakeSettings();
        FakeUi ui = new FakeUi();
        HostStripsComposingEditor editor = new HostStripsComposingEditor();
        GboardKeyLayoutInspector.LayoutSnapshot shiftedRuLayout = buildShiftedRussianLayout();
        GboardKeyLayoutInspector.LayoutSnapshot lowerRuLayout = buildRussianLayout();

        YandexT9InputController controller = newController(engine, neuro, settings, ui);
        controller.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "org.telegram.messenger"),
                false);

        GboardKeyLayoutInspector.KeyInfo shiftKey = findKeyByKind(
                shiftedRuLayout, GboardKeyLayoutInspector.KeyKind.SHIFT);
        assertNotNull(shiftKey);

        // 1. At sentence start (Auto-Shift ON): fast double-tap Shift -> tap 1 turns Auto-Shift OFF,
        //    tap 2 turns single-shot Shift ON (must NOT enter CapsLock!).
        controller.onTouchEvent(shiftedRuLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, shiftKey.centerX(), shiftKey.centerY(), 1000L);
        controller.onTouchEvent(shiftedRuLayout, editor, YandexT9InputController.ACTION_UP,
                0, shiftKey.centerX(), shiftKey.centerY(), 1030L);
        controller.onTouchEvent(lowerRuLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, shiftKey.centerX(), shiftKey.centerY(), 1120L);
        controller.onTouchEvent(lowerRuLayout, editor, YandexT9InputController.ACTION_UP,
                0, shiftKey.centerX(), shiftKey.centerY(), 1150L);

        long t = 1220L;
        String[] priKeys = new String[] {"П", "Р", "И"};
        String[] priExpected = new String[] {"П", "р", "и"};
        for (int i = 0; i < priKeys.length; i++) {
            assertFalse(tapLetterPassThrough(
                    controller, shiftedRuLayout, editor, priKeys[i], priExpected[i], t));
            t += 70L;
        }
        assertEquals("Fast double-tap from Auto-Shift must stay single-shot, not CapsLock",
                "При", editor.getFullText());
        assertEquals("При", controller.getComposingWord());
        assertEquals(YandexT9InputController.CAP_MODE_FIRST_UPPER, engine.lastCapMode);

        // 2. Two-thumb rollover from letter onto non-printable "?123" must NOT swallow "?123"!
        List<GboardKeyLayoutInspector.KeyInfo> keysWithMode = new ArrayList<>(lowerRuLayout.keys);
        GboardKeyLayoutInspector.KeyInfo modeKey = new GboardKeyLayoutInspector.KeyInfo(
                145, 330, 50, 110, GboardKeyLayoutInspector.KeyKind.OTHER,
                "?123", 0, null, false);
        keysWithMode.add(modeKey);
        GboardKeyLayoutInspector.LayoutSnapshot modeLayout =
                new GboardKeyLayoutInspector.LayoutSnapshot(1020, 460, "ru", keysWithMode);

        GboardKeyLayoutInspector.KeyInfo kP = findKeyByText(modeLayout, "п");
        GboardKeyLayoutInspector.KeyInfo kShift = findKeyByKind(
                modeLayout, GboardKeyLayoutInspector.KeyKind.SHIFT);
        assertNotNull(kP);
        assertNotNull(kShift);

        HostStripsComposingEditor rollEditor = new HostStripsComposingEditor();
        assertFalse(controller.onTouchEvent(modeLayout, rollEditor, YandexT9InputController.ACTION_DOWN,
                0, kP.centerX(), kP.centerY(), 2000L));
        assertFalse("Rollover onto ?123 must return false (pass through to Gboard)",
                controller.onTouchEvent(modeLayout, rollEditor,
                        YandexT9InputController.ACTION_POINTER_DOWN,
                        1, modeKey.centerX(), modeKey.centerY(), 2030L));
        rollEditor.commitText("п", 1);
        assertEquals("п", rollEditor.getFullText());
        assertEquals("", controller.getComposingWord());
        assertTrue(ui.barHidden);
        assertTrue(controller.isLayoutCacheDirtyForTest());
        assertFalse(controller.onTouchEvent(modeLayout, rollEditor,
                YandexT9InputController.ACTION_POINTER_UP,
                1, modeKey.centerX(), modeKey.centerY(), 2060L));
        assertFalse(controller.onTouchEvent(modeLayout, rollEditor,
                YandexT9InputController.ACTION_UP,
                0, kP.centerX(), kP.centerY(), 2090L));

        // 3. Two-thumb rollover from letter onto SHIFT must also return false (not swallow SHIFT)
        assertFalse(controller.onTouchEvent(modeLayout, rollEditor, YandexT9InputController.ACTION_DOWN,
                0, kP.centerX(), kP.centerY(), 3000L));
        assertFalse("Rollover onto SHIFT must return false (pass through to Gboard)",
                controller.onTouchEvent(modeLayout, rollEditor,
                        YandexT9InputController.ACTION_POINTER_DOWN,
                        1, kShift.centerX(), kShift.centerY(), 3030L));
        assertFalse(controller.onTouchEvent(modeLayout, rollEditor,
                YandexT9InputController.ACTION_POINTER_UP,
                1, kShift.centerX(), kShift.centerY(), 3060L));
        assertFalse(controller.onTouchEvent(modeLayout, rollEditor,
                YandexT9InputController.ACTION_UP,
                0, kP.centerX(), kP.centerY(), 3090L));
    }

    @Test
    public void testSwipePolishesPersonalDictRoutingAndStaleNeuroDiscard() {
        FakeEngine engine = new FakeEngine("ru", "en");
        FakeNeurocorrect neuro = new FakeNeurocorrect();
        neuro.available = true;
        FakeSettings settings = new FakeSettings();
        settings.neurocorrectEnabled = true;
        FakeUi ui = new FakeUi();
        HostStripsComposingEditor editor = new HostStripsComposingEditor();
        GboardKeyLayoutInspector.LayoutSnapshot shiftedRuLayout = buildShiftedRussianLayout();

        YandexT9InputController controller = newController(engine, neuro, settings, ui);
        controller.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "org.telegram.messenger"),
                false);

        // 1. Short adjacent 2-letter swipe (~0.65 * keyWidth) activates swipe & capitalizes ALL displayed candidates
        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Arrays.asList(
                        new YandexT9ProtoModels.SuggestionItem("привет", 0, "", null),
                        new YandexT9ProtoModels.SuggestionItem("приветик", 0, "", null)),
                false, Collections.<String>emptyList(), false);
        GboardKeyLayoutInspector.KeyInfo kY = findKeyByText(shiftedRuLayout, "Й");
        GboardKeyLayoutInspector.KeyInfo kTs = findKeyByText(shiftedRuLayout, "Ц");
        assertNotNull(kY);
        assertNotNull(kTs);
        // Move ~55px (0.64 * 86px: below old 0.85 threshold, above new 0.55 threshold!)
        float startX = kY.x + kY.width - 10f;
        float endX = startX + 55f;
        assertFalse(controller.onTouchEvent(shiftedRuLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, startX, kY.centerY(), 1000L));
        assertTrue(controller.onTouchEvent(shiftedRuLayout, editor, YandexT9InputController.ACTION_MOVE,
                0, endX, kTs.centerY(), 1040L));
        assertTrue(controller.onTouchEvent(shiftedRuLayout, editor, YandexT9InputController.ACTION_UP,
                0, endX, kTs.centerY(), 1080L));

        assertEquals("Привет", editor.getFullText());
        assertEquals("Привет", ui.lastVerbatimTyped);
        assertEquals(2, ui.lastSuggestions.size());
        assertEquals("Привет", ui.lastSuggestions.get(0).text);
        assertEquals("ALL swipe candidates must inherit swipeCapMode",
                "Приветик", ui.lastSuggestions.get(1).text);

        // 2. Vertical slide on Spacebar must NOT trigger horizontal cursor trackpad delegation
        GboardKeyLayoutInspector.KeyInfo spaceKey = findKeyByKind(
                shiftedRuLayout, GboardKeyLayoutInspector.KeyKind.SPACE);
        assertNotNull(spaceKey);
        assertFalse(controller.onTouchEvent(shiftedRuLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, spaceKey.centerX(), spaceKey.centerY(), 1200L));
        assertFalse(controller.onTouchEvent(shiftedRuLayout, editor, YandexT9InputController.ACTION_MOVE,
                0, spaceKey.centerX() + 18f, spaceKey.centerY() + 45f, 1240L));
        assertFalse("Non-autocorrect Space after swipe passes through cleanly without trackpad abort",
                controller.onTouchEvent(shiftedRuLayout, editor, YandexT9InputController.ACTION_UP,
                        0, spaceKey.centerX() + 18f, spaceKey.centerY() + 45f, 1280L));
        editor.commitText(" ", 1);
        assertEquals("Привет ", editor.getFullText());
        assertEquals("Vertical Spacebar slip must still record accepted swipe word, not trackpad abort",
                "Привет->Привет", engine.lastAcceptedRecord);

        // 3. Personal dict script routing: Latin word accepted on RU layout goes to "en", not "ru"
        controller.onCandidateClicked(0, "Hello", editor);
        assertEquals("en", engine.lastAcceptedLocale);
        assertEquals("ru", YandexT9InputController.resolvePersonalDictLocale("en", "привет"));
        assertEquals("en", YandexT9InputController.resolvePersonalDictLocale("ru", "Hello"));
        assertEquals("uk", YandexT9InputController.resolvePersonalDictLocale("uk", "привіт"));

        // 4. Stale async neurocorrect callback discarded if user resumed typing
        HostStripsComposingEditor neuroEditor = new HostStripsComposingEditor();
        neuroEditor.commitText("привет как ", 1);
        controller.onCandidateClicked(0, "дела", neuroEditor);
        assertNotNull(neuro.lastCallback);
        GboardKeyLayoutInspector.KeyInfo kP = findKeyByText(shiftedRuLayout, "П");
        assertNotNull(kP);
        controller.onTouchEvent(shiftedRuLayout, neuroEditor, YandexT9InputController.ACTION_DOWN,
                0, kP.centerX(), kP.centerY(), 2000L);
        controller.onTouchEvent(shiftedRuLayout, neuroEditor, YandexT9InputController.ACTION_UP,
                0, kP.centerX(), kP.centerY(), 2030L);
        ui.lastNeuroCorrected = null;
        neuro.lastCallback.onResult("привет как дела", "Привет, как дела?", 0.93f);
        assertNull("Stale neuro callback must be discarded while composing a new word",
                ui.lastNeuroCorrected);
    }

    @Test
    public void testCrossLayoutRemapperAndInspectorControlClassification() {
        // Canonical mobile Gboard 11-11-9 RU <-> 10-9-7 EN remapping with exact case preservation
        assertEquals("Hello", YandexT9Engine.remapCrossLayout("Оужжз", "ru", "en"));
        assertEquals("HELLO", YandexT9Engine.remapCrossLayout("ОУЖЖЗ", "ru", "en"));
        assertEquals("hello", YandexT9Engine.remapCrossLayout("оужжз", "ru", "en"));
        assertEquals("привет", YandexT9Engine.remapCrossLayout("fgvstb", "en", "ru"));
        assertEquals("Привет", YandexT9Engine.remapCrossLayout("Fgvstb", "en", "ru"));
        assertEquals("ПРИВЕТ", YandexT9Engine.remapCrossLayout("FGVSTB", "en", "ru"));
        assertEquals("как", YandexT9Engine.remapCrossLayout("rdr", "en", "ru"));
        assertEquals("дела", YandexT9Engine.remapCrossLayout("ktjd", "en", "ru"));
        assertEquals("хорошо", YandexT9Engine.remapCrossLayout("phghuh", "en", "ru"));
        assertEquals("спасибо", YandexT9Engine.remapCrossLayout("xfdxvmh", "en", "ru"));
        assertEquals("пожалуйста", YandexT9Engine.remapCrossLayout("fhldjeqxbd", "en", "ru"));
        assertEquals("please", YandexT9Engine.remapCrossLayout("хжуыву", "ru", "en"));
        assertEquals("sorry", YandexT9Engine.remapCrossLayout("взккг", "ru", "en"));
        assertEquals("lvoyn", YandexT9Engine.remapCrossLayout("жизнь", "ru", "en"));
        assertEquals("tjrd", YandexT9Engine.remapCrossLayout("ёлка", "ru", "en"));

        // Fail-closed guard: digits, punctuation, wrong script, unsupported locales, empty -> null
        assertNull(YandexT9Engine.remapCrossLayout("привет!", "ru", "en"));
        assertNull(YandexT9Engine.remapCrossLayout("hello1", "en", "ru"));
        assertNull(YandexT9Engine.remapCrossLayout("hello", "ru", "en"));
        assertNull(YandexT9Engine.remapCrossLayout("привет", "en", "ru"));
        assertNull(YandexT9Engine.remapCrossLayout("hallo", "de", "en"));
        assertNull(YandexT9Engine.remapCrossLayout("привіт", "uk", "en"));
        assertNull(YandexT9Engine.remapCrossLayout("", "ru", "en"));

        // P2 #12: Wide bottom-row Enter and Shift must NOT be misclassified as Spacebar
        assertEquals(GboardKeyLayoutInspector.KeyKind.ENTER,
                GboardKeyLayoutInspector.classifyControlKey(
                        "↵", "\n", "send", "key_pos_ime_action", 360, 320, 1080, 480));
        assertEquals(GboardKeyLayoutInspector.KeyKind.SHIFT,
                GboardKeyLayoutInspector.classifyControlKey(
                        "⇧", null, "shift", "key_pos_shift", 360, 300, 1080, 480));
        assertEquals(GboardKeyLayoutInspector.KeyKind.SPACE,
                GboardKeyLayoutInspector.classifyControlKey(
                        "", null, "", "key_pos_bottom_center", 360, 450, 1080, 480));

        // P2 #12: Floating/one-handed scale normalization
        assertEquals(200, GboardKeyLayoutInspector.normalizeWindowDelta(160, 0.8f));
        assertEquals(160, GboardKeyLayoutInspector.normalizeWindowDelta(160, 1.0f));
        assertEquals(160, GboardKeyLayoutInspector.normalizeWindowDelta(160, 0.0f));
    }

    @Test
    public void testEmptySwipeSuggestionGuardAndExactVsCaseOnlyAutocorrect() {
        FakeEngine engine = new FakeEngine("ru");
        FakeNeurocorrect neuro = new FakeNeurocorrect();
        FakeSettings settings = new FakeSettings();
        FakeUi ui = new FakeUi();
        HostStripsComposingEditor editor = new HostStripsComposingEditor();
        GboardKeyLayoutInspector.LayoutSnapshot ruLayout = buildRussianLayout();
        GboardKeyLayoutInspector.LayoutSnapshot shiftedRuLayout = buildShiftedRussianLayout();

        YandexT9InputController controller = newController(engine, neuro, settings, ui);
        controller.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "org.telegram.messenger"),
                false);

        // 1. Finding #2: empty swipe suggestion under CAP_MODE_FIRST_UPPER and CAP_MODE_LOWER
        //    must hide bar cleanly without IndexOutOfBoundsException / NullPointerException.
        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Collections.singletonList(new YandexT9ProtoModels.SuggestionItem("", 0, "", null)),
                false, Collections.<String>emptyList(), false);
        GboardKeyLayoutInspector.KeyInfo kY = findKeyByText(shiftedRuLayout, "Й");
        GboardKeyLayoutInspector.KeyInfo kTs = findKeyByText(shiftedRuLayout, "Ц");
        assertNotNull(kY);
        assertNotNull(kTs);
        ui.barHidden = false;
        controller.onTouchEvent(shiftedRuLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, kY.centerX(), kY.centerY(), 1000L);
        controller.onTouchEvent(shiftedRuLayout, editor, YandexT9InputController.ACTION_MOVE,
                0, kTs.centerX(), kTs.centerY(), 1040L);
        controller.onTouchEvent(shiftedRuLayout, editor, YandexT9InputController.ACTION_UP,
                0, kTs.centerX(), kTs.centerY(), 1080L);
        assertTrue("Empty swipe suggestion under CAP_MODE_FIRST_UPPER must hide bar", ui.barHidden);
        assertEquals("", editor.getFullText());

        GboardKeyLayoutInspector.KeyInfo kLowerY = findKeyByText(ruLayout, "й");
        GboardKeyLayoutInspector.KeyInfo kLowerTs = findKeyByText(ruLayout, "ц");
        assertNotNull(kLowerY);
        assertNotNull(kLowerTs);
        ui.barHidden = false;
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, kLowerY.centerX(), kLowerY.centerY(), 1200L);
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_MOVE,
                0, kLowerTs.centerX(), kLowerTs.centerY(), 1240L);
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, kLowerTs.centerX(), kLowerTs.centerY(), 1280L);
        assertTrue("Empty swipe suggestion under CAP_MODE_LOWER must hide bar", ui.barHidden);
        assertEquals("", editor.getFullText());

        // 2. Finding #4a: exact match with engine willAutocorrect=true must report willAutocorrect=false!
        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Collections.singletonList(new YandexT9ProtoModels.SuggestionItem("дом", 0, "", null)),
                true, Collections.<String>emptyList(), false);
        long t = 1500L;
        for (String ch : new String[] {"д", "о", "м"}) {
            assertFalse(tapLetterPassThrough(controller, ruLayout, editor, ch, ch, t));
            t += 60L;
        }
        assertFalse("Exact match must not display a false autocorrect pill", ui.lastWillAutocorrect);
        assertEquals("дом", ui.lastVerbatimTyped);

        GboardKeyLayoutInspector.KeyInfo spaceKey = findKeyByKind(
                ruLayout, GboardKeyLayoutInspector.KeyKind.SPACE);
        assertNotNull(spaceKey);
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, spaceKey.centerX(), spaceKey.centerY(), t);
        assertFalse("Exact match Space must pass through natively",
                controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                        0, spaceKey.centerX(), spaceKey.centerY(), t + 30L));
        editor.commitText(" ", 1);
        t += 80L;
        assertEquals("дом ", editor.getFullText());

        // 3. Finding #4b: case-only autocorrect ("москва" -> "Москва") MUST keep willAutocorrect=true
        //    and replace on Spacebar!
        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Collections.singletonList(new YandexT9ProtoModels.SuggestionItem("Москва", 0, "", null)),
                true, Collections.<String>emptyList(), false);
        for (String ch : new String[] {"м", "о", "с", "к", "в", "а"}) {
            assertFalse(tapLetterPassThrough(controller, ruLayout, editor, ch, ch, t));
            t += 60L;
        }
        assertTrue("Case-only autocorrect must keep willAutocorrect=true", ui.lastWillAutocorrect);
        assertEquals("москва", ui.lastVerbatimTyped);

        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, spaceKey.centerX(), spaceKey.centerY(), t);
        assertTrue(controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, spaceKey.centerX(), spaceKey.centerY(), t + 30L));
        t += 80L;
        assertEquals("дом Москва ", editor.getFullText());

        // 4. Finding #7: undo diverging between Backspace DOWN and UP hides stale next-word bar!
        GboardKeyLayoutInspector.KeyInfo bsKey = findKeyByKind(
                ruLayout, GboardKeyLayoutInspector.KeyKind.BACKSPACE);
        assertNotNull(bsKey);
        assertFalse("Next-word bar should be visible before fallback Backspace", ui.barHidden);
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, bsKey.centerX(), bsKey.centerY(), t);
        editor.commitText("x", 1);
        assertFalse(controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, bsKey.centerX(), bsKey.centerY(), t + 30L));
        assertTrue("Fallback Backspace must hide stale next-word bar immediately", ui.barHidden);
    }

    @Test
    public void testCoalescingAsyncWorkerDropsIntermediateQueriesAndCachesPerWordContext() {
        YandexT9Diagnostics.resetForTests();
        FakeEngine engine = new FakeEngine("ru");
        FakeNeurocorrect neuro = new FakeNeurocorrect();
        FakeSettings settings = new FakeSettings();
        FakeUi ui = new FakeUi();
        FakeTextEditor editor = new FakeTextEditor();
        editor.commitText("привет ", 1);
        ManualQueuedExecutor manualExecutor = new ManualQueuedExecutor();
        GboardKeyLayoutInspector.LayoutSnapshot ruLayout = buildRussianLayout();

        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Collections.singletonList(
                        new YandexT9ProtoModels.SuggestionItem("оаоао", 0, "", null)),
                false, Collections.<String>emptyList(), false);

        YandexT9InputController controller = new YandexT9InputController(
                engine, neuro, settings, ui, LONG_PRESS_MS, TOUCH_SLOP_PX,
                manualExecutor, YandexT9InputController.FAST_SPACE_WAIT_MS);
        controller.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "org.telegram.messenger"),
                false);

        // Rapidly spam 5 taps before worker executes -> 0 JNI calls on UI thread!
        long t = 1000L;
        for (String ch : new String[] {"о", "а", "о", "а", "о"}) {
            assertFalse(tapLetterPassThrough(controller, ruLayout, editor, ch, ch, t));
            t += 20L;
        }
        assertEquals("UI thread must make 0 synchronous JNI calls", 0, engine.queryCount);
        assertEquals("UI thread must make 0 synchronous layout sync calls", 0, engine.layoutUpdateCount);
        assertEquals("UI thread must make 0 getTextBeforeCursor calls during letter taps",
                0, editor.textBeforeCursorCalls);
        assertEquals("оаоао", controller.getComposingWord());
        assertTrue("4 intermediate queries must be recorded as async drops",
                YandexT9Diagnostics.formatSummary().contains("asyncDrops=4"));

        // Drain worker queue -> layout syncs once and ONLY the latest word ("оаоао") is queried!
        manualExecutor.runAll();
        assertEquals(1, engine.layoutUpdateCount);
        assertEquals("Coalescing worker must execute only the latest query", 1, engine.queryCount);
        assertEquals(Collections.singletonList("оаоао"), engine.queriedInputs);
        assertEquals("оаоао", ui.lastVerbatimTyped);
        assertEquals("Word context must be fetched only once at word start",
                1, editor.textBeforeCursorCalls);

        // Additional sequential letters in the SAME word reuse cachedWordContext (0 extra Binder IPC!)
        assertFalse(tapLetterPassThrough(controller, ruLayout, editor, "а", "а", t + 20L));
        manualExecutor.runAll();
        assertFalse(tapLetterPassThrough(controller, ruLayout, editor, "о", "о", t + 40L));
        manualExecutor.runAll();
        assertEquals("Subsequent letters in same word must reuse cached context (0 extra IPC)",
                1, editor.textBeforeCursorCalls);
        assertEquals(3, engine.queryCount);
        assertEquals("оаоаоао", ui.lastVerbatimTyped);
    }

    @Test
    public void testBoundedSpaceWaitCatchesFastAutocorrectAndTimesOutWithoutBlockingSlowWorker()
            throws Exception {
        ExecutorService singleWorker = Executors.newSingleThreadExecutor();
        try {
            // Subtest A: worker finishes within micro-wait -> Space catches autocorrect!
            FakeEngine fastEngine = new FakeEngine("ru");
            FakeNeurocorrect neuro = new FakeNeurocorrect();
            FakeSettings settings = new FakeSettings();
            FakeUi fastUi = new FakeUi();
            FakeTextEditor fastEditor = new FakeTextEditor();
            GboardKeyLayoutInspector.LayoutSnapshot ruLayout = buildRussianLayout();
            GboardKeyLayoutInspector.KeyInfo spaceKey = findKeyByKind(
                    ruLayout, GboardKeyLayoutInspector.KeyKind.SPACE);
            assertNotNull(spaceKey);

            fastEngine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                    Collections.singletonList(
                            new YandexT9ProtoModels.SuggestionItem("привет", 0, "", null)),
                    true, Collections.<String>emptyList(), false);

            final CountDownLatch fastEntered = new CountDownLatch(1);
            final CountDownLatch fastRelease = new CountDownLatch(1);
            fastEngine.queryEnteredLatch = fastEntered;
            fastEngine.queryBlockLatch = fastRelease;

            YandexT9InputController fastController = new YandexT9InputController(
                    fastEngine, neuro, settings, fastUi, LONG_PRESS_MS, TOUCH_SLOP_PX,
                    singleWorker, 200L);
            fastController.onInputViewStarted(
                    new YandexT9InputController.EditorFieldInfo(
                            YandexT9InputController.TYPE_CLASS_TEXT, "org.telegram.messenger"),
                    false);

            assertFalse(tapLetterPassThrough(fastController, ruLayout, fastEditor, "п", "п", 100L));
            assertTrue("Worker should enter querySuggestions",
                    fastEntered.await(2, TimeUnit.SECONDS));

            // Release worker 5ms later while Space is in its bounded micro-wait
            Thread releaser = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        Thread.sleep(5L);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    } finally {
                        fastRelease.countDown();
                    }
                }
            });
            releaser.start();

            assertFalse(fastController.onTouchEvent(ruLayout, fastEditor,
                    YandexT9InputController.ACTION_DOWN, 0, spaceKey.centerX(), spaceKey.centerY(), 150L));
            assertTrue("Space micro-wait must catch autocorrect completed within timeout",
                    fastController.onTouchEvent(ruLayout, fastEditor,
                            YandexT9InputController.ACTION_UP, 0, spaceKey.centerX(), spaceKey.centerY(), 180L));
            releaser.join(2000L);
            assertEquals("привет ", fastEditor.getFullText());

            // Subtest B: slow worker exceeds 15ms timeout -> Space returns promptly without
            // blocking and NEVER applies a stale earlier prefix autocorrection!
            FakeEngine slowEngine = new FakeEngine("ru");
            FakeUi slowUi = new FakeUi();
            FakeTextEditor slowEditor = new FakeTextEditor();
            slowEngine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                    Collections.singletonList(
                            new YandexT9ProtoModels.SuggestionItem("привет", 0, "", null)),
                    true, Collections.<String>emptyList(), false);

            YandexT9InputController slowController = new YandexT9InputController(
                    slowEngine, neuro, settings, slowUi, LONG_PRESS_MS, TOUCH_SLOP_PX,
                    singleWorker, YandexT9InputController.FAST_SPACE_WAIT_MS);
            slowController.onInputViewStarted(
                    new YandexT9InputController.EditorFieldInfo(
                            YandexT9InputController.TYPE_CLASS_TEXT, "org.telegram.messenger"),
                    false);

            // First let letter #1 ("п") finish completely with willAutocorrect=true ("привет")
            CountDownLatch firstDone = new CountDownLatch(1);
            slowEngine.queryCompletedLatch = firstDone;
            assertFalse(tapLetterPassThrough(slowController, ruLayout, slowEditor, "п", "п", 200L));
            assertTrue(firstDone.await(2, TimeUnit.SECONDS));

            // Now block worker on letter #2 ("р") so Space times out at 15ms!
            CountDownLatch slowEntered = new CountDownLatch(1);
            CountDownLatch slowRelease = new CountDownLatch(1);
            CountDownLatch slowCompleted = new CountDownLatch(1);
            slowEngine.queryEnteredLatch = slowEntered;
            slowEngine.queryBlockLatch = slowRelease;
            slowEngine.queryCompletedLatch = slowCompleted;

            assertFalse(tapLetterPassThrough(slowController, ruLayout, slowEditor, "р", "р", 260L));
            assertTrue(slowEntered.await(2, TimeUnit.SECONDS));

            long startNs = System.nanoTime();
            assertFalse(slowController.onTouchEvent(ruLayout, slowEditor,
                    YandexT9InputController.ACTION_DOWN, 0, spaceKey.centerX(), spaceKey.centerY(), 300L));
            boolean spaceConsumed = slowController.onTouchEvent(ruLayout, slowEditor,
                    YandexT9InputController.ACTION_UP, 0, spaceKey.centerX(), spaceKey.centerY(), 330L);
            long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;

            assertFalse("Timed-out Space must pass through without applying stale prefix autocorrect",
                    spaceConsumed);
            assertTrue("Bounded Space wait must not stall UI thread (elapsedMs=" + elapsedMs + ")",
                    elapsedMs < 250L);
            slowEditor.commitText(" ", 1);
            assertEquals("пр ", slowEditor.getFullText());
            assertEquals("", slowController.getComposingWord());

            // Unblock stale worker query -> stale completion must be discarded cleanly!
            slowEngine.queryEnteredLatch = null;
            slowEngine.queryBlockLatch = null;
            slowRelease.countDown();
            assertTrue(slowCompleted.await(2, TimeUnit.SECONDS));
            assertEquals("", slowController.getComposingWord());
        } finally {
            singleWorker.shutdownNow();
        }
    }

    @Test
    public void testSmartSpaceInterceptsWhenStockCenterWouldMutateAndPassesThroughWhenSafe() {
        FakeEngine engine = new FakeEngine("ru");
        FakeNeurocorrect neuro = new FakeNeurocorrect();
        FakeSettings settings = new FakeSettings();
        FakeUi ui = new FakeUi();
        FakeTextEditor editor = new FakeTextEditor();
        GboardKeyLayoutInspector.LayoutSnapshot ruLayout = buildRussianLayout();
        GboardKeyLayoutInspector.KeyInfo spaceKey = findKeyByKind(
                ruLayout, GboardKeyLayoutInspector.KeyKind.SPACE);
        assertNotNull(spaceKey);

        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Collections.singletonList(
                        new YandexT9ProtoModels.SuggestionItem("кек", 0, "", null)),
                false, Collections.<String>emptyList(), false);

        YandexT9InputController controller = newController(engine, neuro, settings, ui);
        controller.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "org.telegram.messenger"),
                false);

        // Case 1: stockCenter="как" differs from rawWord="кек" -> MUST intercept Space to protect "кек"
        ui.nativeCenterCandidateText = "как";
        long t = 100L;
        for (String ch : new String[] {"к", "е", "к"}) {
            assertFalse(tapLetterPassThrough(controller, ruLayout, editor, ch, ch, t));
            t += 50L;
        }
        assertFalse(controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, spaceKey.centerX(), spaceKey.centerY(), t));
        assertTrue("Space must be intercepted when stock Gboard center candidate would mutate word",
                controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                        0, spaceKey.centerX(), spaceKey.centerY(), t + 30L));
        assertEquals("кек ", editor.getFullText());
        assertEquals(1, ui.syntheticCancelCount);

        // Case 2: stockCenter="Кек" matches rawWord="кек" ignoring case -> passes through natively!
        ui.nativeCenterCandidateText = "Кек";
        t += 100L;
        for (String ch : new String[] {"к", "е", "к"}) {
            assertFalse(tapLetterPassThrough(controller, ruLayout, editor, ch, ch, t));
            t += 50L;
        }
        assertFalse(controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, spaceKey.centerX(), spaceKey.centerY(), t));
        assertFalse("Case-matching stock center must pass Space through natively",
                controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                        0, spaceKey.centerX(), spaceKey.centerY(), t + 30L));
        editor.commitText(" ", 1);
        assertEquals("кек кек ", editor.getFullText());
        assertEquals(1, ui.syntheticCancelCount);
    }

    @Test
    public void testColdStartLocaleWarmupRunsOffUiThreadWithoutBlockingTap() {
        FakeEngine engine = new FakeEngine("ru");
        engine.fastReadyLocales.clear(); // Simulate cold start: downloaded on disk, not yet opened in C++
        FakeNeurocorrect neuro = new FakeNeurocorrect();
        FakeSettings settings = new FakeSettings();
        FakeUi ui = new FakeUi();
        FakeTextEditor editor = new FakeTextEditor();
        ManualQueuedExecutor manualExecutor = new ManualQueuedExecutor();
        GboardKeyLayoutInspector.LayoutSnapshot ruLayout = buildRussianLayout();

        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Collections.singletonList(
                        new YandexT9ProtoModels.SuggestionItem("привет", 0, "", null)),
                false, Collections.<String>emptyList(), false);

        YandexT9InputController controller = new YandexT9InputController(
                engine, neuro, settings, ui, LONG_PRESS_MS, TOUCH_SLOP_PX,
                manualExecutor, YandexT9InputController.FAST_SPACE_WAIT_MS);
        controller.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "org.telegram.messenger"),
                false);

        // Tap 'п' during cold start -> passes through with 0 synchronous JNI calls!
        assertFalse(tapLetterPassThrough(controller, ruLayout, editor, "п", "п", 100L));
        assertEquals(0, engine.asyncWarmupCalls);
        assertEquals(0, engine.layoutUpdateCount);
        assertEquals(0, engine.queryCount);

        // Worker drains in strict order: warmup -> layout sync -> suggestion query!
        manualExecutor.runAll();
        assertEquals(1, engine.asyncWarmupCalls);
        assertEquals(1, engine.layoutUpdateCount);
        assertEquals(1, engine.queryCount);
        assertEquals("п", ui.lastVerbatimTyped);
        assertEquals("привет", ui.lastSuggestions.get(0).text);
    }

    @Test
    public void testQueuedColdStartWarmupsForMultipleLocalesBothCompleteAndSurviveRejectedExecution() {
        // Subtest A: switching between two cold-start locales before worker drains warms up BOTH!
        FakeEngine engine = new FakeEngine("ru", "en");
        engine.fastReadyLocales.clear();
        FakeNeurocorrect neuro = new FakeNeurocorrect();
        FakeSettings settings = new FakeSettings();
        FakeUi ui = new FakeUi();
        FakeTextEditor editor = new FakeTextEditor();
        ManualQueuedExecutor manualExecutor = new ManualQueuedExecutor();
        GboardKeyLayoutInspector.LayoutSnapshot ruLayout = buildRussianLayout();
        GboardKeyLayoutInspector.LayoutSnapshot enLayout = buildEnglishLayout();

        YandexT9InputController controller = new YandexT9InputController(
                engine, neuro, settings, ui, LONG_PRESS_MS, TOUCH_SLOP_PX,
                manualExecutor, YandexT9InputController.FAST_SPACE_WAIT_MS);
        controller.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "org.telegram.messenger"),
                false);

        assertFalse(tapLetterPassThrough(controller, ruLayout, editor, "п", "п", 100L));
        assertFalse(tapLetterPassThrough(controller, enLayout, editor, "q", "q", 160L));
        assertEquals(0, engine.asyncWarmupCalls);

        manualExecutor.runAll();
        assertEquals("Both queued cold-start locales must warm up without dropping the first",
                Arrays.asList("ru", "en"), engine.warmedUpLocales);
        assertTrue(engine.isLocaleReadyFast("ru"));
        assertTrue(engine.isLocaleReadyFast("en"));

        // Subtest B: RejectedExecutionException in scheduleWorkerDrain must not strand warmupInFlightLocales
        FakeEngine retryEngine = new FakeEngine("ru");
        retryEngine.fastReadyLocales.clear();
        final ManualQueuedExecutor retryQueue = new ManualQueuedExecutor();
        final boolean[] rejectAll = new boolean[] {true};
        Executor flakyExecutor = new Executor() {
            @Override
            public void execute(Runnable command) {
                if (rejectAll[0]) {
                    throw new RejectedExecutionException("simulated queue saturation");
                }
                retryQueue.execute(command);
            }
        };

        YandexT9InputController retryController = new YandexT9InputController(
                retryEngine, neuro, settings, ui, LONG_PRESS_MS, TOUCH_SLOP_PX,
                flakyExecutor, YandexT9InputController.FAST_SPACE_WAIT_MS);
        retryController.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "org.telegram.messenger"),
                false);

        // First tap hits RejectedExecutionException on scheduleWorkerDrain -> must NOT strand "ru"
        assertFalse(tapLetterPassThrough(retryController, ruLayout, editor, "п", "п", 300L));
        retryQueue.runAll();
        assertFalse(retryEngine.isLocaleReadyFast("ru"));

        // Second tap re-enqueues warmup for "ru" and warms up cleanly once executor accepts work
        rejectAll[0] = false;
        assertFalse(tapLetterPassThrough(retryController, ruLayout, editor, "р", "р", 360L));
        retryQueue.runAll();
        assertTrue("Locale warmup must recover after executor rejection",
                retryEngine.isLocaleReadyFast("ru"));
        assertEquals(Collections.singletonList("ru"), retryEngine.warmedUpLocales);
    }

    @Test
    public void testCorrectlySpelledWordNeverDeletesOrRewritesOnSpacePunctuationOrEnter() {
        FakeEngine engine = new FakeEngine("ru", "en");
        FakeNeurocorrect neuro = new FakeNeurocorrect();
        FakeSettings settings = new FakeSettings();
        FakeUi ui = new FakeUi();
        FakeTextEditor editor = new FakeTextEditor();
        GboardKeyLayoutInspector.LayoutSnapshot ruLayout = buildRussianLayout();
        GboardKeyLayoutInspector.LayoutSnapshot enLayout = buildEnglishLayout();
        GboardKeyLayoutInspector.KeyInfo ruSpace = findKeyByKind(
                ruLayout, GboardKeyLayoutInspector.KeyKind.SPACE);
        GboardKeyLayoutInspector.KeyInfo enSpace = findKeyByKind(
                enLayout, GboardKeyLayoutInspector.KeyKind.SPACE);
        GboardKeyLayoutInspector.KeyInfo ruDot = findKeyByText(ruLayout, ".");
        GboardKeyLayoutInspector.KeyInfo ruEnter = findKeyByKind(
                ruLayout, GboardKeyLayoutInspector.KeyKind.ENTER);
        assertNotNull(ruSpace);
        assertNotNull(enSpace);
        assertNotNull(ruDot);
        assertNotNull(ruEnter);

        YandexT9InputController controller = newController(engine, neuro, settings, ui);
        controller.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "org.telegram.messenger"),
                false);

        long t = 1000L;

        // 1. Correctly spelled Russian word + Space with matching stock center -> native pass-through, 0 deletes
        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Collections.singletonList(
                        new YandexT9ProtoModels.SuggestionItem("привет", 0, "", null)),
                false, Collections.<String>emptyList(), false);
        ui.nativeCenterCandidateText = "привет";
        for (String ch : new String[] {"п", "р", "и", "в", "е", "т"}) {
            assertFalse(tapLetterPassThrough(controller, ruLayout, editor, ch, ch, t));
            t += 50L;
        }
        int deletesBefore = editor.deleteCount;
        assertFalse(controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, ruSpace.centerX(), ruSpace.centerY(), t));
        assertFalse(controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, ruSpace.centerX(), ruSpace.centerY(), t + 30L));
        editor.commitText(" ", 1);
        t += 100L;
        assertEquals("привет ", editor.getFullText());
        assertEquals("Matching word Space must perform ZERO deletes", deletesBefore, editor.deleteCount);

        // 2. Correctly spelled Russian word + Space when stock Delight5 would mutate ("кек" vs "как"):
        //    MUST intercept Space AND preserve "кек" via finishComposingText() + commitText(" ") with ZERO delete!
        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Collections.singletonList(
                        new YandexT9ProtoModels.SuggestionItem("кек", 0, "", null)),
                false, Collections.<String>emptyList(), false);
        ui.nativeCenterCandidateText = "как";
        for (String ch : new String[] {"к", "е", "к"}) {
            assertFalse(tapLetterPassThrough(controller, ruLayout, editor, ch, ch, t));
            t += 50L;
        }
        deletesBefore = editor.deleteCount;
        int finishesBefore = editor.finishComposingCount;
        editor.committedTexts.clear();
        assertFalse(controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, ruSpace.centerX(), ruSpace.centerY(), t));
        assertTrue(controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, ruSpace.centerX(), ruSpace.centerY(), t + 30L));
        t += 100L;
        assertEquals("привет кек ", editor.getFullText());
        assertEquals("Stock-mutate protection on Space must perform ZERO deleteSurroundingText",
                deletesBefore, editor.deleteCount);
        assertTrue("Stock-mutate protection must call finishComposingText",
                editor.finishComposingCount > finishesBefore);
        assertEquals("Must commit ONLY the space delimiter, never rewrite the whole word",
                Collections.singletonList(" "), editor.committedTexts);
        assertEquals(0, editor.activeBatchDepth);

        // 3. Correctly spelled English word + Space when stock Delight5 would mutate -> ZERO delete!
        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Collections.singletonList(
                        new YandexT9ProtoModels.SuggestionItem("hello", 0, "", null)),
                false, Collections.<String>emptyList(), false);
        ui.nativeCenterCandidateText = "jello";
        for (String ch : new String[] {"h", "e", "l", "l", "o"}) {
            assertFalse(tapLetterPassThrough(controller, enLayout, editor, ch, ch, t));
            t += 50L;
        }
        deletesBefore = editor.deleteCount;
        editor.committedTexts.clear();
        assertFalse(controller.onTouchEvent(enLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, enSpace.centerX(), enSpace.centerY(), t));
        assertTrue(controller.onTouchEvent(enLayout, editor, YandexT9InputController.ACTION_UP,
                0, enSpace.centerX(), enSpace.centerY(), t + 30L));
        t += 100L;
        assertEquals("привет кек hello ", editor.getFullText());
        assertEquals("English stock-mutate protection must perform ZERO deletes",
                deletesBefore, editor.deleteCount);
        assertEquals(Collections.singletonList(" "), editor.committedTexts);

        // 4. Correctly spelled word + clause punctuation '.' when stock Delight5 would mutate -> ZERO delete!
        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Collections.singletonList(
                        new YandexT9ProtoModels.SuggestionItem("дела", 0, "", null)),
                false, Collections.<String>emptyList(), false);
        ui.nativeCenterCandidateText = "дело";
        for (String ch : new String[] {"д", "е", "л", "а"}) {
            assertFalse(tapLetterPassThrough(controller, ruLayout, editor, ch, ch, t));
            t += 50L;
        }
        deletesBefore = editor.deleteCount;
        editor.committedTexts.clear();
        assertFalse(controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, ruDot.centerX(), ruDot.centerY(), t));
        assertTrue(controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, ruDot.centerX(), ruDot.centerY(), t + 30L));
        t += 100L;
        assertEquals("привет кек hello дела.", editor.getFullText());
        assertEquals("Stock-mutate protection on punctuation must perform ZERO deletes",
                deletesBefore, editor.deleteCount);
        assertEquals(Collections.singletonList("."), editor.committedTexts);

        // 5. Correctly spelled word + Enter -> passes through natively with ZERO delete!
        editor.commitText(" ", 1);
        ui.nativeCenterCandidateText = "другое";
        for (String ch : new String[] {"д", "а"}) {
            assertFalse(tapLetterPassThrough(controller, ruLayout, editor, ch, ch, t));
            t += 50L;
        }
        deletesBefore = editor.deleteCount;
        assertFalse(controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, ruEnter.centerX(), ruEnter.centerY(), t));
        assertFalse(controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, ruEnter.centerX(), ruEnter.centerY(), t + 30L));
        editor.commitText("\n", 1);
        t += 100L;
        assertEquals("Enter must perform ZERO deletes", deletesBefore, editor.deleteCount);

        // 6. Editor already has exact capitalized "Привет" while composingWord tracked lowercase "привет":
        //    engine autocorrects to "Привет" -> MUST NOT delete+rewrite identical editor text!
        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Collections.singletonList(
                        new YandexT9ProtoModels.SuggestionItem("Привет", 0, "", null)),
                true, Collections.<String>emptyList(), false);
        ui.nativeCenterCandidateText = null;
        String[] rawLower = new String[] {"п", "р", "и", "в", "е", "т"};
        String[] editorCased = new String[] {"П", "р", "и", "в", "е", "т"};
        for (int i = 0; i < rawLower.length; i++) {
            assertFalse(tapLetterPassThrough(controller, ruLayout, editor, rawLower[i], editorCased[i], t));
            t += 50L;
        }
        deletesBefore = editor.deleteCount;
        editor.committedTexts.clear();
        assertFalse(controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, ruSpace.centerX(), ruSpace.centerY(), t));
        assertTrue(controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, ruSpace.centerX(), ruSpace.centerY(), t + 30L));
        t += 100L;
        assertTrue(editor.getFullText().endsWith("\nПривет "));
        assertEquals("Already-matching editor word must NOT be deleted and rewritten",
                deletesBefore, editor.deleteCount);
        assertEquals(Collections.singletonList(" "), editor.committedTexts);

        // 7. Genuine typo ("привеи" -> "привет") MUST still autocorrect atomically in a batch edit!
        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Collections.singletonList(
                        new YandexT9ProtoModels.SuggestionItem("привет", 0, "", null)),
                true, Collections.<String>emptyList(), false);
        for (String ch : new String[] {"п", "р", "и", "в", "е", "и"}) {
            assertFalse(tapLetterPassThrough(controller, ruLayout, editor, ch, ch, t));
            t += 50L;
        }
        deletesBefore = editor.deleteCount;
        int batchesBefore = editor.batchEditCount;
        assertFalse(controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, ruSpace.centerX(), ruSpace.centerY(), t));
        assertTrue(controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, ruSpace.centerX(), ruSpace.centerY(), t + 30L));
        assertTrue("Genuine typo must still autocorrect", editor.getFullText().endsWith("Привет привет "));
        assertEquals("Genuine typo must delete once", deletesBefore + 1, editor.deleteCount);
        assertTrue("Autocorrect must run in atomic batch edit", editor.batchEditCount > batchesBefore);
        assertEquals(0, editor.activeBatchDepth);
    }

    @Test
    public void testBackspaceHoldResumingWordReconcilesFullPrefixAndPreventsPartialReplacement() {
        // Pure helper unit checks
        assertEquals("", YandexT9InputController.extractTrailingWordToken(""));
        assertEquals("", YandexT9InputController.extractTrailingWordToken("привет "));
        assertEquals("", YandexT9InputController.extractTrailingWordToken("привет."));
        assertEquals("", YandexT9InputController.extractTrailingWordToken("слово -"));
        assertEquals("посление", YandexT9InputController.extractTrailingWordToken("дорешиваю посление"));
        assertEquals("кто-то", YandexT9InputController.extractTrailingWordToken("сказал кто-то"));
        assertEquals("don't", YandexT9InputController.extractTrailingWordToken("I don't"));
        assertEquals("Leading '-' must not be eaten as part of word token",
                "привкт", YandexT9InputController.extractTrailingWordToken("сказал -привкт"));
        assertEquals("Leading '\\'' must not be eaten as part of word token",
                "hello", YandexT9InputController.extractTrailingWordToken("'hello"));
        assertEquals("Leading typographic quote must not be eaten",
                "hello", YandexT9InputController.extractTrailingWordToken("\u2019hello"));
        assertEquals("пос", YandexT9InputController.resolveUntrackedEditorPrefix("пос", "л"));
        assertEquals("пос", YandexT9InputController.resolveUntrackedEditorPrefix("посление", "ление"));
        assertEquals("", YandexT9InputController.resolveUntrackedEditorPrefix("оа", "оаоао"));
        assertEquals("", YandexT9InputController.resolveUntrackedEditorPrefix("оаоао", "оаоао"));
        assertEquals("1-char hit-bias must never be treated as prefix",
                "", YandexT9InputController.resolveUntrackedEditorPrefix("g", "h"));
        assertEquals("Same-length hit-bias must never be treated as prefix",
                "", YandexT9InputController.resolveUntrackedEditorPrefix("приват", "привпт"));
        assertEquals("росси", YandexT9InputController.reconcileSecondTapWord("росс", "роси"));
        assertEquals("росси", YandexT9InputController.reconcileSecondTapWord("росси", "роси"));
        assertEquals("дед", YandexT9InputController.reconcileSecondTapWord("де", "ед"));
        assertEquals("дед", YandexT9InputController.reconcileSecondTapWord("дед", "ед"));

        // Repro of user bug #1: type "посление", hold-Backspace down to "пос" (wiping composingWord),
        // then type "ление" -> controller MUST reconcile full word "посление", query "посление",
        // and replace ALL 8 chars to "последние " (NEVER "летние" -> "послетние"!).
        FakeEngine engine = new FakeEngine("ru");
        FakeNeurocorrect neuro = new FakeNeurocorrect();
        FakeSettings settings = new FakeSettings();
        FakeUi ui = new FakeUi();
        FakeTextEditor editor = new FakeTextEditor();
        GboardKeyLayoutInspector.LayoutSnapshot ruLayout = buildRussianLayout();
        GboardKeyLayoutInspector.KeyInfo bsKey = findKeyByKind(
                ruLayout, GboardKeyLayoutInspector.KeyKind.BACKSPACE);
        GboardKeyLayoutInspector.KeyInfo spaceKey = findKeyByKind(
                ruLayout, GboardKeyLayoutInspector.KeyKind.SPACE);
        assertNotNull(bsKey);
        assertNotNull(spaceKey);

        YandexT9InputController controller = newController(engine, neuro, settings, ui);
        controller.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "org.telegram.messenger"),
                false);

        editor.commitText("дорешиваю ", 1);
        long t = 1000L;
        for (String ch : new String[] {"п", "о", "с", "л", "е", "н", "и", "е"}) {
            assertFalse(tapLetterPassThrough(controller, ruLayout, editor, ch, ch, t));
            t += 50L;
        }
        assertEquals("дорешиваю посление", editor.getFullText());

        // Hold-Backspace erases "ление" leaving "дорешиваю пос" and resets controller composingWord
        assertFalse(controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, bsKey.centerX(), bsKey.centerY(), t));
        assertFalse(controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_MOVE,
                0, bsKey.centerX(), bsKey.centerY(), t + LONG_PRESS_MS + 50L));
        editor.deleteSurroundingText(5, 0);
        assertFalse(controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, bsKey.centerX(), bsKey.centerY(), t + LONG_PRESS_MS + 80L));
        assertEquals("дорешиваю пос", editor.getFullText());
        assertEquals("", controller.getComposingWord());
        t += LONG_PRESS_MS + 200L;

        // Now resume typing "ление" right after "пос"
        engine.queriedInputs.clear();
        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Collections.singletonList(
                        new YandexT9ProtoModels.SuggestionItem("последние", 0, "", null)),
                true, Collections.<String>emptyList(), false);
        for (String ch : new String[] {"л", "е", "н", "и", "е"}) {
            assertFalse(tapLetterPassThrough(controller, ruLayout, editor, ch, ch, t));
            t += 50L;
        }
        assertEquals("Controller must attach live editor prefix 'пос' onto composingWord",
                "посление", controller.getComposingWord());
        assertEquals("посление", ui.lastVerbatimTyped);
        assertEquals("Engine must be queried with full word 'посление', never truncated 'ление'",
                "посление", engine.queriedInputs.get(engine.queriedInputs.size() - 1));
        assertEquals("Resumed word must not pass misaligned partial tapPoints",
                0, engine.lastQueryPointCount);

        // Space autocorrects full "посление" -> "последние " (NEVER "послетние "!)
        assertFalse(controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, spaceKey.centerX(), spaceKey.centerY(), t));
        assertTrue(controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, spaceKey.centerX(), spaceKey.centerY(), t + 30L));
        assertEquals("дорешиваю последние ", editor.getFullText());

        // Safety-net invariant: even if editor prefix somehow appeared externally before a partial
        // composingWord ("ление" inside "посление"), Space MUST abort partial autocorrect ("летние")
        // instead of mangling the word into "послетние "!
        FakeTextEditor raceEditor = new FakeTextEditor();
        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Collections.singletonList(
                        new YandexT9ProtoModels.SuggestionItem("летние", 0, "", null)),
                true, Collections.<String>emptyList(), false);
        t += 200L;
        for (String ch : new String[] {"л", "е", "н", "и", "е"}) {
            assertFalse(tapLetterPassThrough(controller, ruLayout, raceEditor, ch, ch, t));
            t += 50L;
        }
        // Simulate external desync: editor actually contains "посление" while composingWord="ление"
        raceEditor.deleteSurroundingText(5, 0);
        raceEditor.commitText("посление", 1);
        int deletesBeforeRace = raceEditor.deleteCount;
        assertFalse(controller.onTouchEvent(ruLayout, raceEditor, YandexT9InputController.ACTION_DOWN,
                0, spaceKey.centerX(), spaceKey.centerY(), t));
        assertTrue(controller.onTouchEvent(ruLayout, raceEditor, YandexT9InputController.ACTION_UP,
                0, spaceKey.centerX(), spaceKey.centerY(), t + 30L));
        assertEquals("Partial-suffix desync must NEVER produce 'послетние '",
                "посление ", raceEditor.getFullText());
        assertEquals(deletesBeforeRace, raceEditor.deleteCount);
    }

    @Test
    public void testCandidateTileTapAlwaysReplacesFullMisspelledWordNeverAppendsWithSpace() {
        FakeEngine engine = new FakeEngine("ru");
        FakeNeurocorrect neuro = new FakeNeurocorrect();
        FakeSettings settings = new FakeSettings();
        FakeUi ui = new FakeUi();
        GboardKeyLayoutInspector.LayoutSnapshot ruLayout = buildRussianLayout();
        YandexT9InputController controller = newController(engine, neuro, settings, ui);
        controller.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "org.telegram.messenger"),
                false);

        // Case 1: Gboard spatial hit-bias mismatch — editor has "приват", composingWord has "привпт".
        // Tapping candidate tile "привет" MUST delete full "приват" and produce "привет ", NEVER "приват привет "!
        FakeTextEditor editor1 = new FakeTextEditor();
        String[] tracked = new String[] {"п", "р", "и", "в", "п", "т"};
        String[] committed = new String[] {"п", "р", "и", "в", "а", "т"};
        long t = 1000L;
        for (int i = 0; i < tracked.length; i++) {
            assertFalse(tapLetterPassThrough(controller, ruLayout, editor1, tracked[i], committed[i], t));
            t += 50L;
        }
        assertEquals("приват", editor1.getFullText());
        assertEquals("привпт", controller.getComposingWord());
        controller.onCandidateClicked(0, "привет", editor1);
        assertEquals("Candidate tile tap must replace misspelled word, never append with space",
                "привет ", editor1.getFullText());

        // Case 2: composingWord cleared (e.g. after hold-Backspace/focus glitch, NOT next-word mode)
        // while misspelled word "привкт" sits right before cursor -> tile tap replaces full "привкт"!
        FakeTextEditor editor2 = new FakeTextEditor();
        editor2.commitText("всем привкт", 1);
        controller.onHeaderToolButtonTapped(); // clears composingWord and showingNextWordBar
        assertEquals("", controller.getComposingWord());
        controller.onCandidateClicked(0, "привет", editor2);
        assertEquals("Tile tap with cleared composingWord must still delete full trailing word",
                "всем привет ", editor2.getFullText());

        // Case 3: Partial-prefix desync on editor ("посление" in editor, "ление" in composingWord) ->
        // tapping "последние" tile deletes ALL 8 chars "посление", producing "последние "!
        FakeTextEditor editor3 = new FakeTextEditor();
        t += 200L;
        for (String ch : new String[] {"л", "е", "н", "и", "е"}) {
            assertFalse(tapLetterPassThrough(controller, ruLayout, editor3, ch, ch, t));
            t += 50L;
        }
        editor3.deleteSurroundingText(5, 0);
        editor3.commitText("дорешиваю посление", 1);
        controller.onCandidateClicked(0, "последние", editor3);
        assertEquals("Tile tap must delete full live word 'посление', never leave 'пос'",
                "дорешиваю последние ", editor3.getFullText());

        // Case 4: Explicit next-word bar after committed space ("Привет ") -> appends next word cleanly!
        FakeTextEditor editor4 = new FakeTextEditor();
        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Collections.singletonList(
                        new YandexT9ProtoModels.SuggestionItem("как", 0, "", null)),
                false, Collections.<String>emptyList(), false);
        editor4.commitText("Привет", 1);
        controller.onHeaderToolButtonTapped();
        controller.onCandidateClicked(0, "Привет", editor4);
        assertEquals("Привет ", editor4.getFullText());
        controller.onCandidateClicked(0, "как", editor4);
        assertEquals("Next-word bar tap must append cleanly without deleting previous word",
                "Привет как ", editor4.getFullText());

        // Case 5: Opening '-' / '\'' before misspelled word must be preserved on candidate tile tap!
        FakeTextEditor editor5 = new FakeTextEditor();
        editor5.commitText("сказал -привкт", 1);
        controller.onHeaderToolButtonTapped();
        controller.onCandidateClicked(0, "привет", editor5);
        assertEquals("Tile tap must preserve opening '-' before replaced word",
                "сказал -привет ", editor5.getFullText());

        FakeTextEditor editor6 = new FakeTextEditor();
        editor6.commitText("'helo", 1);
        controller.onHeaderToolButtonTapped();
        controller.onCandidateClicked(0, "hello", editor6);
        assertEquals("Tile tap must preserve opening '\\'' before replaced word",
                "'hello ", editor6.getFullText());
    }

    @Test
    public void testHitBiasSpaceIpcLagRepeatedLetterBackspaceAndSyncBridgeNotification() {
        FakeEngine engine = new FakeEngine("ru", "en");
        FakeNeurocorrect neuro = new FakeNeurocorrect();
        FakeSettings settings = new FakeSettings();
        FakeUi ui = new FakeUi();
        GboardKeyLayoutInspector.LayoutSnapshot enLayout = buildEnglishLayout();
        GboardKeyLayoutInspector.LayoutSnapshot ruLayout = buildRussianLayout();
        GboardKeyLayoutInspector.KeyInfo ruSpace = findKeyByKind(
                ruLayout, GboardKeyLayoutInspector.KeyKind.SPACE);
        GboardKeyLayoutInspector.KeyInfo enSpace = findKeyByKind(
                enLayout, GboardKeyLayoutInspector.KeyKind.SPACE);
        GboardKeyLayoutInspector.KeyInfo ruBs = findKeyByKind(
                ruLayout, GboardKeyLayoutInspector.KeyKind.BACKSPACE);
        assertNotNull(ruSpace);
        assertNotNull(enSpace);
        assertNotNull(ruBs);

        // 1. QA P0 #1a: Letter #1 hit-bias ("hi " -> tap 'h' but Gboard commits 'g' before async
        //    worker runs) must NEVER corrupt composingWord to "gh" or lose Space autocorrect!
        ManualQueuedExecutor manual = new ManualQueuedExecutor();
        YandexT9InputController asyncController = new YandexT9InputController(
                engine, neuro, settings, ui, LONG_PRESS_MS, TOUCH_SLOP_PX,
                manual, YandexT9InputController.FAST_SPACE_WAIT_MS);
        asyncController.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "org.telegram.messenger"),
                false);
        FakeTextEditor hitBiasEditor = new FakeTextEditor();
        hitBiasEditor.commitText("hi ", 1);
        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Collections.singletonList(
                        new YandexT9ProtoModels.SuggestionItem("hello", 0, "", null)),
                true, Collections.<String>emptyList(), false);

        long t = 1000L;
        // Tap 'h' -> Gboard commits 'g' BEFORE manual.runAll() runs async worker!
        assertFalse(tapLetterPassThrough(asyncController, enLayout, hitBiasEditor, "h", "g", t));
        manual.runAll();
        assertEquals("Letter #1 hit-bias must keep composingWord='h', never 'gh'",
                "h", asyncController.getComposingWord());
        assertEquals("Letter #1 hit-bias must keep tapPoints intact", 1, engine.lastQueryPointCount);
        t += 50L;
        for (String ch : new String[] {"e", "l", "l", "o"}) {
            assertFalse(tapLetterPassThrough(asyncController, enLayout, hitBiasEditor, ch, ch, t));
            manual.runAll();
            t += 50L;
        }
        assertEquals("hi gello", hitBiasEditor.getFullText());
        assertEquals("hello", asyncController.getComposingWord());

        // 2. QA P0 #1b: Pass-through Space IPC lag ("привет" + Space pass-through + rapid 'к'
        //    while host editor still reads "привет" without trailing space!) must NEVER glue "приветк"!
        FakeTextEditor lagEditor = new FakeTextEditor();
        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Collections.singletonList(
                        new YandexT9ProtoModels.SuggestionItem("привет", 0, "", null)),
                false, Collections.<String>emptyList(), false);
        for (String ch : new String[] {"п", "р", "и", "в", "е", "т"}) {
            assertFalse(tapLetterPassThrough(asyncController, ruLayout, lagEditor, ch, ch, t));
            t += 40L;
        }
        manual.runAll();
        // Pass-through Space — intentionally DO NOT commit " " to lagEditor yet (simulating IPC lag)
        assertFalse(asyncController.onTouchEvent(ruLayout, lagEditor, YandexT9InputController.ACTION_DOWN,
                0, ruSpace.centerX(), ruSpace.centerY(), t));
        assertFalse(asyncController.onTouchEvent(ruLayout, lagEditor, YandexT9InputController.ACTION_UP,
                0, ruSpace.centerX(), ruSpace.centerY(), t + 25L));
        t += 60L;
        // Rapidly tap 'к' while lagEditor STILL reads "привет"
        GboardKeyLayoutInspector.KeyInfo kK = findKeyByText(ruLayout, "к");
        assertNotNull(kK);
        assertFalse(asyncController.onTouchEvent(ruLayout, lagEditor, YandexT9InputController.ACTION_DOWN,
                0, kK.centerX(), kK.centerY(), t));
        assertFalse(asyncController.onTouchEvent(ruLayout, lagEditor, YandexT9InputController.ACTION_UP,
                0, kK.centerX(), kK.centerY(), t + 25L));
        manual.runAll();
        assertEquals("Post-Space rapid tap during IPC lag must stay 'к', never 'приветк'",
                "к", asyncController.getComposingWord());

        // 3. QA P0 #1c: Repeated-letter Backspace resume ("рос" + 'с' before Gboard commits 'с',
        //    then 'и') must reconcile full "росси" on tap #2!
        FakeTextEditor repEditor = new FakeTextEditor();
        YandexT9InputController syncController = newController(engine, neuro, settings, ui);
        syncController.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "org.telegram.messenger"),
                false);
        repEditor.commitText("россия", 1);
        // Simulate hold-Backspace leaving "рос"
        assertFalse(syncController.onTouchEvent(ruLayout, repEditor, YandexT9InputController.ACTION_DOWN,
                0, ruBs.centerX(), ruBs.centerY(), t));
        assertFalse(syncController.onTouchEvent(ruLayout, repEditor, YandexT9InputController.ACTION_MOVE,
                0, ruBs.centerX(), ruBs.centerY(), t + LONG_PRESS_MS + 50L));
        repEditor.deleteSurroundingText(3, 0);
        assertFalse(syncController.onTouchEvent(ruLayout, repEditor, YandexT9InputController.ACTION_UP,
                0, ruBs.centerX(), ruBs.centerY(), t + LONG_PRESS_MS + 80L));
        assertEquals("рос", repEditor.getFullText());
        t += LONG_PRESS_MS + 150L;

        // Tap 'с' (worker runs synchronously BEFORE editor.commitText("с", 1)!) then tap 'и'
        assertFalse(tapLetterPassThrough(syncController, ruLayout, repEditor, "с", "с", t));
        t += 50L;
        assertFalse(tapLetterPassThrough(syncController, ruLayout, repEditor, "и", "и", t));
        assertEquals("росси", repEditor.getFullText());
        assertEquals("Repeated-letter Backspace resume must reconcile 'росси' on tap #2",
                "росси", syncController.getComposingWord());

        // 4. QA P1 #4: Synchronous UI-thread notification MUST fire BEFORE onTouchEvent returns
        //    false to Gboard on letter and Backspace ACTION_UP (preventing VSYNC race)!
        ui.composingUiNotifications.clear();
        FakeTextEditor vsyncEditor = new FakeTextEditor();
        asyncController.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "org.telegram.messenger"),
                false);
        ui.composingUiNotifications.clear();
        assertFalse(tapLetterPassThrough(asyncController, ruLayout, vsyncEditor, "к", "к", t + 100L));
        assertFalse(tapLetterPassThrough(asyncController, ruLayout, vsyncEditor, "е", "е", t + 150L));
        assertFalse(tapLetterPassThrough(asyncController, ruLayout, vsyncEditor, "к", "к", t + 200L));
        // Even BEFORE manual.runAll() (async worker hasn't run yet!), UI thread already received
        // synchronous composing updates "к", "ке", "кек"!
        assertEquals(Arrays.asList("к", "ке", "кек"), ui.composingUiNotifications);
        // Composing Backspace also notifies synchronously BEFORE returning false!
        assertFalse(asyncController.onTouchEvent(ruLayout, vsyncEditor, YandexT9InputController.ACTION_DOWN,
                0, ruBs.centerX(), ruBs.centerY(), t + 250L));
        assertFalse(asyncController.onTouchEvent(ruLayout, vsyncEditor, YandexT9InputController.ACTION_UP,
                0, ruBs.centerX(), ruBs.centerY(), t + 280L));
        assertEquals(Arrays.asList("к", "ке", "кек", "ке"), ui.composingUiNotifications);
    }

    @Test
    public void testExecuteWordQueryDropsMidFlightStaleComposingSeqWithoutMutatingState() {
        YandexT9Diagnostics.resetForTests();
        final FakeEngine engine = new FakeEngine("ru");
        FakeNeurocorrect neuro = new FakeNeurocorrect();
        FakeSettings settings = new FakeSettings();
        FakeUi ui = new FakeUi();
        final ManualQueuedExecutor manual = new ManualQueuedExecutor();
        final GboardKeyLayoutInspector.LayoutSnapshot ruLayout = buildRussianLayout();
        GboardKeyLayoutInspector.KeyInfo ruBs = findKeyByKind(
                ruLayout, GboardKeyLayoutInspector.KeyKind.BACKSPACE);
        assertNotNull(ruBs);

        final YandexT9InputController controller = new YandexT9InputController(
                engine, neuro, settings, ui, LONG_PRESS_MS, TOUCH_SLOP_PX,
                manual, YandexT9InputController.FAST_SPACE_WAIT_MS);
        controller.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "org.telegram.messenger"),
                false);

        // Case A: Mid-flight composingSeq advance during shouldReverifyOnNextTap resolution
        //         must drop stale q1 WITHOUT setting reverifyPrefixOnNextTap or wiping tapPoints!
        final FakeTextEditor editorA = new FakeTextEditor();
        editorA.commitText("дед", 1);
        long t = 1000L;
        // Hold-Backspace leaving 1-char "д" (arms mayHaveUntrackedEditorPrefix = true)
        assertFalse(controller.onTouchEvent(ruLayout, editorA, YandexT9InputController.ACTION_DOWN,
                0, ruBs.centerX(), ruBs.centerY(), t));
        assertFalse(controller.onTouchEvent(ruLayout, editorA, YandexT9InputController.ACTION_MOVE,
                0, ruBs.centerX(), ruBs.centerY(), t + LONG_PRESS_MS + 50L));
        editorA.deleteSurroundingText(2, 0);
        assertFalse(controller.onTouchEvent(ruLayout, editorA, YandexT9InputController.ACTION_UP,
                0, ruBs.centerX(), ruBs.centerY(), t + LONG_PRESS_MS + 80L));
        assertEquals("д", editorA.getFullText());
        t += LONG_PRESS_MS + 150L;

        final long tap2TimeA = t + 40L;
        final Runnable[] hookA = new Runnable[1];
        YandexT9InputController.TextEditorPort interceptingEditorA =
                new YandexT9InputController.TextEditorPort() {
                    @Override
                    public CharSequence getTextBeforeCursor(int n) {
                        CharSequence snapshot = editorA.getTextBeforeCursor(n);
                        Runnable action = hookA[0];
                        if (action != null) {
                            hookA[0] = null;
                            action.run();
                        }
                        return snapshot;
                    }

                    @Override
                    public boolean setComposingText(CharSequence text, int newCursorPosition) {
                        return editorA.setComposingText(text, newCursorPosition);
                    }

                    @Override
                    public boolean commitText(CharSequence text, int newCursorPosition) {
                        return editorA.commitText(text, newCursorPosition);
                    }

                    @Override
                    public boolean finishComposingText() {
                        return editorA.finishComposingText();
                    }

                    @Override
                    public boolean deleteSurroundingText(int beforeLength, int afterLength) {
                        return editorA.deleteSurroundingText(beforeLength, afterLength);
                    }

                    @Override
                    public void beginBatchEdit() {
                        editorA.beginBatchEdit();
                    }

                    @Override
                    public void endBatchEdit() {
                        editorA.endBatchEdit();
                    }
                };

        // Tap 'е' (q1, composingSeq=1) before Gboard commits 'е' so editor reads "д"
        // (would trigger shouldReverifyOnNextTap=true on q1 if q1 were not dropped!).
        GboardKeyLayoutInspector.KeyInfo kE = findKeyByText(ruLayout, "е");
        GboardKeyLayoutInspector.KeyInfo kD = findKeyByText(ruLayout, "д");
        GboardKeyLayoutInspector.KeyInfo kA = findKeyByText(ruLayout, "а");
        assertNotNull(kE);
        assertNotNull(kD);
        assertNotNull(kA);
        assertFalse(controller.onTouchEvent(ruLayout, interceptingEditorA,
                YandexT9InputController.ACTION_DOWN, 0, kE.centerX(), kE.centerY(), t));
        assertFalse(controller.onTouchEvent(ruLayout, interceptingEditorA,
                YandexT9InputController.ACTION_UP, 0, kE.centerX(), kE.centerY(), t + 20L));

        // While q1 is inside getTextBeforeCursor, advance composingSeq (1 -> 2) on UI thread!
        hookA[0] = new Runnable() {
            @Override
            public void run() {
                editorA.commitText("е", 1);
                assertFalse(controller.onTouchEvent(ruLayout, editorA,
                        YandexT9InputController.ACTION_DOWN, 0, kD.centerX(), kD.centerY(), tap2TimeA));
                assertFalse(controller.onTouchEvent(ruLayout, editorA,
                        YandexT9InputController.ACTION_UP, 0, kD.centerX(), kD.centerY(), tap2TimeA + 20L));
                editorA.commitText("д", 1);
            }
        };
        editorA.textBeforeCursorCalls = 0;
        engine.queriedInputs.clear();
        manual.runAll();

        assertEquals("Stale q1 must drop without running JNI; only q2 ('ед') may query engine",
                Collections.singletonList("ед"), engine.queriedInputs);
        assertEquals("Stale q1 must NOT wipe composingTapPoints for q2",
                2, engine.lastQueryPointCount);
        assertEquals("ед", controller.getComposingWord());
        assertTrue("Stale mid-flight q1 must be recorded as an async drop",
                YandexT9Diagnostics.formatSummary().contains("asyncDrops=1"));

        // Tap #3 ('а'): proves stale q1 did NOT corrupt reverifyPrefixOnNextTap=true!
        assertFalse(tapLetterPassThrough(controller, ruLayout, editorA, "а", "а", tap2TimeA + 80L));
        manual.runAll();
        assertEquals("reverifyPrefixOnNextTap must stay false (0 extra Binder IPC on tap #3)",
                1, editorA.textBeforeCursorCalls);
        assertEquals("composingTapPoints must remain intact through tap #3",
                3, engine.lastQueryPointCount);
        assertEquals("еда", controller.getComposingWord());

        // Case B: Mid-flight composingSeq advance during reconciledFullWord (isSecondTapPrefixReverify)
        //         must drop stale q2 WITHOUT mutating newer composingWord ("росия")!
        final FakeTextEditor editorB = new FakeTextEditor();
        editorB.commitText("россия", 1);
        t += 500L;
        assertFalse(controller.onTouchEvent(ruLayout, editorB, YandexT9InputController.ACTION_DOWN,
                0, ruBs.centerX(), ruBs.centerY(), t));
        assertFalse(controller.onTouchEvent(ruLayout, editorB, YandexT9InputController.ACTION_MOVE,
                0, ruBs.centerX(), ruBs.centerY(), t + LONG_PRESS_MS + 50L));
        editorB.deleteSurroundingText(3, 0);
        assertFalse(controller.onTouchEvent(ruLayout, editorB, YandexT9InputController.ACTION_UP,
                0, ruBs.centerX(), ruBs.centerY(), t + LONG_PRESS_MS + 80L));
        assertEquals("рос", editorB.getFullText());
        t += LONG_PRESS_MS + 150L;

        // Tap 'с' (q1 runs before editor commits 'с', arming reverifyPrefixOnNextTap=true)
        GboardKeyLayoutInspector.KeyInfo kS = findKeyByText(ruLayout, "с");
        GboardKeyLayoutInspector.KeyInfo kI = findKeyByText(ruLayout, "и");
        GboardKeyLayoutInspector.KeyInfo kYa = findKeyByText(ruLayout, "я");
        assertNotNull(kS);
        assertNotNull(kI);
        assertNotNull(kYa);
        assertFalse(controller.onTouchEvent(ruLayout, editorB, YandexT9InputController.ACTION_DOWN,
                0, kS.centerX(), kS.centerY(), t));
        assertFalse(controller.onTouchEvent(ruLayout, editorB, YandexT9InputController.ACTION_UP,
                0, kS.centerX(), kS.centerY(), t + 20L));
        manual.runAll();
        editorB.commitText("с", 1);
        assertEquals("росс", editorB.getFullText());
        assertEquals("рос", controller.getComposingWord());
        t += 60L;

        final long tap3TimeB = t + 40L;
        final Runnable[] hookB = new Runnable[1];
        YandexT9InputController.TextEditorPort interceptingEditorB =
                new YandexT9InputController.TextEditorPort() {
                    @Override
                    public CharSequence getTextBeforeCursor(int n) {
                        CharSequence snapshot = editorB.getTextBeforeCursor(n);
                        Runnable action = hookB[0];
                        if (action != null) {
                            hookB[0] = null;
                            action.run();
                        }
                        return snapshot;
                    }

                    @Override
                    public boolean setComposingText(CharSequence text, int newCursorPosition) {
                        return editorB.setComposingText(text, newCursorPosition);
                    }

                    @Override
                    public boolean commitText(CharSequence text, int newCursorPosition) {
                        return editorB.commitText(text, newCursorPosition);
                    }

                    @Override
                    public boolean finishComposingText() {
                        return editorB.finishComposingText();
                    }

                    @Override
                    public boolean deleteSurroundingText(int beforeLength, int afterLength) {
                        return editorB.deleteSurroundingText(beforeLength, afterLength);
                    }

                    @Override
                    public void beginBatchEdit() {
                        editorB.beginBatchEdit();
                    }

                    @Override
                    public void endBatchEdit() {
                        editorB.endBatchEdit();
                    }
                };

        // Tap 'и' (q2 with isSecondTapPrefixReverify=true, typed="роси"); while q2 reads "росс"
        // (reconciledFullWord="росси"), UI thread advances composingSeq by tapping 'я' ("росия")!
        assertFalse(controller.onTouchEvent(ruLayout, interceptingEditorB,
                YandexT9InputController.ACTION_DOWN, 0, kI.centerX(), kI.centerY(), t));
        assertFalse(controller.onTouchEvent(ruLayout, interceptingEditorB,
                YandexT9InputController.ACTION_UP, 0, kI.centerX(), kI.centerY(), t + 20L));
        hookB[0] = new Runnable() {
            @Override
            public void run() {
                editorB.commitText("и", 1);
                assertFalse(controller.onTouchEvent(ruLayout, editorB,
                        YandexT9InputController.ACTION_DOWN, 0, kYa.centerX(), kYa.centerY(), tap3TimeB));
                assertFalse(controller.onTouchEvent(ruLayout, editorB,
                        YandexT9InputController.ACTION_UP, 0, kYa.centerX(), kYa.centerY(), tap3TimeB + 20L));
                editorB.commitText("я", 1);
            }
        };
        engine.queriedInputs.clear();
        manual.runAll();

        assertEquals("Stale q2 must NOT query 'росси' once tap 'я' advanced composingSeq",
                Collections.singletonList("росия"), engine.queriedInputs);
        assertEquals("Stale q2 must NOT clobber newer composingWord 'росия'",
                "росия", controller.getComposingWord());
        assertTrue("Second stale mid-flight query must also increment asyncDrops",
                YandexT9Diagnostics.formatSummary().contains("asyncDrops=2"));
    }

    @Test
    public void testUndoAutocorrectPreventsMisalignedPartialTapPointsOnSubsequentTap() {
        FakeEngine engine = new FakeEngine("ru");
        FakeNeurocorrect neuro = new FakeNeurocorrect();
        FakeSettings settings = new FakeSettings();
        FakeUi ui = new FakeUi();
        FakeTextEditor editor = new FakeTextEditor();
        GboardKeyLayoutInspector.LayoutSnapshot ruLayout = buildRussianLayout();
        YandexT9InputController controller = newController(engine, neuro, settings, ui);
        controller.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "com.example.chat"),
                false);

        long t = 1000L;
        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Arrays.asList(
                        new YandexT9ProtoModels.SuggestionItem("привет", 0, "", null),
                        new YandexT9ProtoModels.SuggestionItem("привт", 0, "", null)),
                true, Collections.<String>emptyList(), false);
        for (String ch : new String[]{"п", "р", "и", "в", "т"}) {
            assertFalse(tapLetterPassThrough(controller, ruLayout, editor, ch, ch, t));
            t += 50L;
        }
        assertEquals(5, engine.lastQueryPointCount);

        // Space autocorrects "привт" -> "привет "
        GboardKeyLayoutInspector.KeyInfo spaceKey = findKeyByKind(
                ruLayout, GboardKeyLayoutInspector.KeyKind.SPACE);
        GboardKeyLayoutInspector.KeyInfo bsKey = findKeyByKind(
                ruLayout, GboardKeyLayoutInspector.KeyKind.BACKSPACE);
        assertNotNull(spaceKey);
        assertNotNull(bsKey);
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, spaceKey.centerX(), spaceKey.centerY(), t));
        assertTrue(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, spaceKey.centerX(), spaceKey.centerY(), t + 30L));
        t += 100L;
        assertEquals("привет ", editor.getFullText());

        // 1-tap Backspace undoes autocorrect back to "привт" and marks editorPrefixAttached=true
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, bsKey.centerX(), bsKey.centerY(), t));
        assertTrue(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, bsKey.centerX(), bsKey.centerY(), t + 30L));
        t += 100L;
        assertEquals("привт", editor.getFullText());
        assertEquals("привт", controller.getComposingWord());
        assertEquals("Undo-autocorrect query must pass empty tapPoints", 0, engine.lastQueryPointCount);

        // Subsequent letter tap after undo MUST NOT append partial tapPoints (0 < size < len)!
        assertFalse(tapLetterPassThrough(controller, ruLayout, editor, "е", "е", t));
        t += 50L;
        assertEquals("привте", controller.getComposingWord());
        assertEquals("привте", engine.queriedInputs.get(engine.queriedInputs.size() - 1));
        assertEquals("Subsequent tap after undo-autocorrect must keep tapPoints empty, never 1",
                0, engine.lastQueryPointCount);

        // Another tap stays empty too
        assertFalse(tapLetterPassThrough(controller, ruLayout, editor, "к", "к", t));
        t += 50L;
        assertEquals("привтек", controller.getComposingWord());
        assertEquals(0, engine.lastQueryPointCount);

        // Commit via Space, then start a brand-new word -> normal tapPoints collection resumes!
        engine.nextQueryResult = YandexT9ProtoModels.SuggestionsResult.empty();
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, spaceKey.centerX(), spaceKey.centerY(), t));
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, spaceKey.centerX(), spaceKey.centerY(), t + 30L));
        editor.commitText(" ", 1);
        t += 100L;

        assertFalse(tapLetterPassThrough(controller, ruLayout, editor, "д", "д", t));
        t += 50L;
        assertFalse(tapLetterPassThrough(controller, ruLayout, editor, "а", "а", t));
        assertEquals("да", controller.getComposingWord());
        assertEquals("New word after committing undone word must resume normal aligned tapPoints",
                2, engine.lastQueryPointCount);
    }

    @Test
    public void testLetterTapLiftingOntoNonLetterControlKeyRecordsDownKeyCoordinates() {
        FakeEngine engine = new FakeEngine("ru");
        FakeNeurocorrect neuro = new FakeNeurocorrect();
        FakeSettings settings = new FakeSettings();
        FakeUi ui = new FakeUi();
        FakeTextEditor editor = new FakeTextEditor();
        GboardKeyLayoutInspector.LayoutSnapshot ruLayout = buildRussianLayout();
        YandexT9InputController controller = newController(engine, neuro, settings, ui);
        controller.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "com.example.chat"),
                false);

        GboardKeyLayoutInspector.KeyInfo keyI = findKeyByText(ruLayout, "и");
        GboardKeyLayoutInspector.KeyInfo keyP = findKeyByText(ruLayout, "п");
        GboardKeyLayoutInspector.KeyInfo keyR = findKeyByText(ruLayout, "р");
        GboardKeyLayoutInspector.KeyInfo spaceKey = findKeyByKind(
                ruLayout, GboardKeyLayoutInspector.KeyKind.SPACE);
        assertNotNull(keyI);
        assertNotNull(keyP);
        assertNotNull(keyR);
        assertNotNull(spaceKey);

        // 1. Press letter 'и' at its center, lift off-band onto Spacebar (non-letter control key).
        //    Must commit downKey 'и' WITH downKey's coordinates (NOT Spacebar's Y coordinate!).
        float downX = keyI.centerX();
        float downY = keyI.centerY();
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_DOWN, 0, downX, downY, 1000L));
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, spaceKey.centerX(), spaceKey.centerY(), 1040L));
        editor.commitText("и", 1);

        assertEquals("и", controller.getComposingWord());
        assertEquals(1, engine.lastQueryPoints.size());
        assertEquals("Off-key lift onto Spacebar must preserve downX",
                Math.round(downX), engine.lastQueryPoints.get(0).x);
        assertEquals("Off-key lift onto Spacebar must preserve downY",
                Math.round(downY), engine.lastQueryPoints.get(0).y);

        // 2. Press letter 'п' and lift on adjacent letter 'р' (releaseKey.kind == LETTER):
        //    must still resolve to releaseKey 'р' WITH release coordinates.
        float relX = keyR.centerX();
        float relY = keyR.centerY();
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, keyP.centerX(), keyP.centerY(), 1100L));
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, relX, relY, 1140L));
        editor.commitText("р", 1);

        assertEquals("ир", controller.getComposingWord());
        assertEquals(2, engine.lastQueryPoints.size());
        assertEquals(Math.round(relX), engine.lastQueryPoints.get(1).x);
        assertEquals(Math.round(relY), engine.lastQueryPoints.get(1).y);
    }

    @Test
    public void testLiveSwipeCandidatePreviewsThrottleCoalesceCancelAndSeamlessHandoff() {
        FakeEngine engine = new FakeEngine("ru");
        FakeNeurocorrect neuro = new FakeNeurocorrect();
        FakeSettings settings = new FakeSettings();
        FakeUi ui = new FakeUi();
        FakeTextEditor editor = new FakeTextEditor();
        editor.commitText("всем ", 1);
        GboardKeyLayoutInspector.LayoutSnapshot ruLayout = buildRussianLayout();

        ManualQueuedExecutor manual = new ManualQueuedExecutor();
        YandexT9InputController controller = new YandexT9InputController(
                engine, neuro, settings, ui, LONG_PRESS_MS, TOUCH_SLOP_PX,
                manual, YandexT9InputController.FAST_SPACE_WAIT_MS);
        controller.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "org.telegram.messenger"),
                false);

        GboardKeyLayoutInspector.KeyInfo kP = findKeyByText(ruLayout, "п");
        GboardKeyLayoutInspector.KeyInfo kR = findKeyByText(ruLayout, "р");
        GboardKeyLayoutInspector.KeyInfo kI = findKeyByText(ruLayout, "и");
        GboardKeyLayoutInspector.KeyInfo kT = findKeyByText(ruLayout, "т");
        assertNotNull(kP);
        assertNotNull(kR);
        assertNotNull(kI);
        assertNotNull(kT);

        // 1. Enter swipe on ACTION_MOVE -> pre-threshold move buffered so >=3 points trigger
        //    immediate live swipe preview (top-1 only, isFinalSwipe=false).
        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Arrays.asList(
                        new YandexT9ProtoModels.SuggestionItem("при", 1, "main", null),
                        new YandexT9ProtoModels.SuggestionItem("про", 1, "main", null)),
                false, Collections.<String>emptyList(), false);
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, kP.centerX(), kP.centerY(), 1000L));
        float midX = (kP.centerX() + kR.centerX()) * 0.5f;
        float midY = (kP.centerY() + kR.centerY()) * 0.5f;
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_MOVE,
                0, midX, midY, 1020L));
        assertTrue(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_MOVE,
                0, kR.centerX(), kR.centerY(), 1040L));
        manual.runAll();
        assertEquals(1, ui.swipePreviewCount);
        assertEquals("Live swipe preview must emit top-1 candidate only",
                1, ui.lastSwipePreviewSuggestions.size());
        assertEquals("при", ui.lastSwipePreviewSuggestions.get(0).text);
        assertFalse("Live swipe preview must send isFinalSwipe=false", engine.lastQueryIsFinalSwipe);
        assertEquals(3, engine.lastQueryPointCount);
        assertEquals(1, editor.textBeforeCursorCalls);
        assertFalse(ui.barHidden);

        // 2. Tiny jitter within 45ms on same key -> throttled (no redundant engine query).
        int queriesAfterFirstPreview = engine.queryCount;
        assertTrue(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_MOVE,
                0, kR.centerX() + 4f, kR.centerY(), 1055L));
        manual.runAll();
        assertEquals("Fast jitter on same key must be throttled",
                queriesAfterFirstPreview, engine.queryCount);

        // 3. Moving onto a new key after >=25ms -> updates live swipe preview using cached context!
        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Arrays.asList(
                        new YandexT9ProtoModels.SuggestionItem("привет", 1, "main", null),
                        new YandexT9ProtoModels.SuggestionItem("привык", 1, "main", null)),
                false, Collections.<String>emptyList(), false);
        assertTrue(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_MOVE,
                0, kI.centerX(), kI.centerY(), 1070L));
        manual.runAll();
        assertEquals(2, ui.swipePreviewCount);
        assertEquals(1, ui.lastSwipePreviewSuggestions.size());
        assertEquals("привет", ui.lastSwipePreviewSuggestions.get(0).text);
        assertFalse(engine.lastQueryIsFinalSwipe);
        assertEquals("Second preview in same swipe must reuse cached ContextWindow (0 extra IPC)",
                1, editor.textBeforeCursorCalls);

        // 4. Rapid move + ACTION_UP before worker drains: pending preview is superseded by final
        //    swipe WITHOUT flashing hideBar() on ACTION_UP!
        int hideCountBeforeUp = ui.hideBarCount;
        assertTrue(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_MOVE,
                0, kT.centerX(), kT.centerY(), 1105L));
        assertTrue(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, kT.centerX(), kT.centerY(), 1120L));
        assertEquals("ACTION_UP handoff must not flash hideBar before final swipe commit",
                hideCountBeforeUp, ui.hideBarCount);
        manual.runAll();
        assertEquals("Pending preview superseded by ACTION_UP must not fire after lift",
                2, ui.swipePreviewCount);
        assertTrue("Final swipe on ACTION_UP must send isFinalSwipe=true",
                engine.lastQueryIsFinalSwipe);
        assertEquals("всем привет", editor.getFullText());
        assertEquals("привет", ui.lastVerbatimTyped);

        // 5. ACTION_CANCEL mid-swipe hides the live swipe preview cleanly.
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, kP.centerX(), kP.centerY(), 2000L));
        assertTrue(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_MOVE,
                0, kT.centerX(), kT.centerY(), 2040L));
        assertTrue(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_MOVE,
                0, kI.centerX(), kI.centerY(), 2070L));
        manual.runAll();
        assertEquals(3, ui.swipePreviewCount);
        assertFalse(ui.barHidden);
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_CANCEL,
                0, kI.centerX(), kI.centerY(), 2090L));
        assertTrue("ACTION_CANCEL after live swipe preview must hide bar", ui.barHidden);

        // 6. Early abort in executeSwipe after ACTION_UP (e.g. locale no longer ready) must still
        //    clean up the passive live swipe preview bar (never leave toolbar hidden/frozen).
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, kP.centerX(), kP.centerY(), 3000L));
        assertTrue(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_MOVE,
                0, kT.centerX(), kT.centerY(), 3040L));
        assertTrue(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_MOVE,
                0, kI.centerX(), kI.centerY(), 3070L));
        manual.runAll();
        assertEquals(4, ui.swipePreviewCount);
        assertFalse(ui.barHidden);
        assertTrue(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, kI.centerX(), kI.centerY(), 3090L));
        engine.fastReadyLocales.remove("ru");
        manual.runAll();
        assertTrue("Early abort in executeSwipe after ACTION_UP must hide orphaned swipe preview",
                ui.barHidden);
    }

    @Test
    public void testIncrementalSwipeSessionDecodesChtoAndRomanWithoutEarlyFreeze() {
        // Simulates libjni_ykeyboard3.so's prefix-cached TRnntDecoder:
        // - If any preview query sends isFinalSwipe=true, the session freezes permanently on the
        //   early stub ("чс" / "по") and ignores all subsequent identical-prefix points.
        // - Preview queries with isFinalSwipe=false leave the session open so final ACTION_UP
        //   decodes "что" / "роман".
        final class PrefixCachingSwipeEngine extends FakeEngine {
            List<YandexT9ProtoModels.TouchPoint> cachedPoints = Collections.emptyList();
            boolean sessionFinalized;
            String frozenWord;
            String targetFinalWord;
            String earlyStubWord;
            String altWord;
            boolean sawPreview;

            PrefixCachingSwipeEngine() {
                super("ru");
            }

            void startGesture(String earlyStub, String targetFinal, String alt) {
                cachedPoints = Collections.emptyList();
                sessionFinalized = false;
                frozenWord = null;
                earlyStubWord = earlyStub;
                targetFinalWord = targetFinal;
                altWord = alt;
                sawPreview = false;
            }

            private boolean sharesPrefix(List<YandexT9ProtoModels.TouchPoint> incoming) {
                if (cachedPoints.isEmpty() || cachedPoints.size() > incoming.size()) {
                    return false;
                }
                for (int i = 0; i < cachedPoints.size(); i++) {
                    if (cachedPoints.get(i).x != incoming.get(i).x
                            || cachedPoints.get(i).y != incoming.get(i).y) {
                        return false;
                    }
                }
                return true;
            }

            @Override
            public YandexT9ProtoModels.SuggestionsResult querySuggestions(String locale,
                    String typedInput, List<YandexT9ProtoModels.TouchPoint> points,
                    List<String> prevWords, boolean startOfSentence, String fullContext,
                    String packageName, boolean isSwipe, boolean isFinalSwipe,
                    int capitalizationMode, boolean autocorrectEnabled) {
                if (!isSwipe) {
                    return YandexT9ProtoModels.SuggestionsResult.empty();
                }
                assertTrue("Prefix (x,y) must remain invariant across swipe session",
                        cachedPoints.isEmpty() || sharesPrefix(points));
                if (!isFinalSwipe) {
                    sawPreview = true;
                }
                if (sessionFinalized) {
                    return new YandexT9ProtoModels.SuggestionsResult(
                            Collections.singletonList(new YandexT9ProtoModels.SuggestionItem(
                                    frozenWord, 1, "main", null)),
                            false, Collections.<String>emptyList(), false);
                }
                cachedPoints = new ArrayList<>(points);
                String top = isFinalSwipe ? targetFinalWord : earlyStubWord;
                if (isFinalSwipe) {
                    sessionFinalized = true;
                    frozenWord = top;
                }
                return new YandexT9ProtoModels.SuggestionsResult(
                        Arrays.asList(
                                new YandexT9ProtoModels.SuggestionItem(top, 1, "main", null),
                                new YandexT9ProtoModels.SuggestionItem(altWord, 1, "main", null)),
                        false, Collections.<String>emptyList(), false);
            }
        }

        PrefixCachingSwipeEngine engine = new PrefixCachingSwipeEngine();
        FakeNeurocorrect neuro = new FakeNeurocorrect();
        FakeSettings settings = new FakeSettings();
        FakeUi ui = new FakeUi();
        FakeTextEditor editor = new FakeTextEditor();
        ManualQueuedExecutor manual = new ManualQueuedExecutor();
        GboardKeyLayoutInspector.LayoutSnapshot ruLayout = buildRussianLayout();
        YandexT9InputController controller = new YandexT9InputController(
                engine, neuro, settings, ui, 500L, 12f, manual, 0L);
        controller.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "org.telegram.messenger"),
                false);

        // Gesture 1: "что" passing over 'с' early ("ч" -> "с" -> "т" -> "о").
        GboardKeyLayoutInspector.KeyInfo kCh = findKeyByText(ruLayout, "ч");
        GboardKeyLayoutInspector.KeyInfo kS = findKeyByText(ruLayout, "с");
        GboardKeyLayoutInspector.KeyInfo kT = findKeyByText(ruLayout, "т");
        GboardKeyLayoutInspector.KeyInfo kO = findKeyByText(ruLayout, "о");
        engine.startGesture("чс", "что", "чт");
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, kCh.centerX(), kCh.centerY(), 100L);
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_MOVE,
                0, kS.centerX(), kS.centerY(), 140L);
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_MOVE,
                0, kT.centerX(), kT.centerY(), 180L);
        manual.runAll();
        assertTrue(engine.sawPreview);
        assertEquals(1, ui.lastSwipePreviewSuggestions.size());
        assertEquals("чс", ui.lastSwipePreviewSuggestions.get(0).text);
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_MOVE,
                0, kO.centerX(), kO.centerY(), 260L);
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, kO.centerX(), kO.centerY(), 300L);
        manual.runAll();
        assertEquals("что", editor.getFullText());

        // Gesture 2: "роман" starting with "р -> о" ("по" early stub -> "роман" on lift).
        GboardKeyLayoutInspector.KeyInfo kR = findKeyByText(ruLayout, "р");
        GboardKeyLayoutInspector.KeyInfo kM = findKeyByText(ruLayout, "м");
        GboardKeyLayoutInspector.KeyInfo kA = findKeyByText(ruLayout, "а");
        GboardKeyLayoutInspector.KeyInfo kN = findKeyByText(ruLayout, "н");
        engine.startGesture("по", "роман", "рил");
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, kR.centerX(), kR.centerY(), 1000L);
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_MOVE,
                0, kO.centerX(), kO.centerY(), 1050L);
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_MOVE,
                0, kM.centerX(), kM.centerY(), 1120L);
        manual.runAll();
        assertTrue(engine.sawPreview);
        assertEquals(1, ui.lastSwipePreviewSuggestions.size());
        assertEquals("по", ui.lastSwipePreviewSuggestions.get(0).text);
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_MOVE,
                0, kA.centerX(), kA.centerY(), 1200L);
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_MOVE,
                0, kN.centerX(), kN.centerY(), 1300L);
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, kN.centerX(), kN.centerY(), 1350L);
        manual.runAll();
        assertEquals("что роман", editor.getFullText());
    }

    @Test
    public void testColdStartDragPastSwipeThresholdDelegatesToStockAndDoesNotTap() {
        FakeEngine engine = new FakeEngine("ru");
        engine.fastReadyLocales.clear();
        FakeNeurocorrect neuro = new FakeNeurocorrect();
        FakeSettings settings = new FakeSettings();
        FakeUi ui = new FakeUi();
        FakeTextEditor editor = new FakeTextEditor();
        ManualQueuedExecutor manual = new ManualQueuedExecutor();
        GboardKeyLayoutInspector.LayoutSnapshot ruLayout = buildRussianLayout();
        YandexT9InputController controller = new YandexT9InputController(
                engine, neuro, settings, ui, 500L, 12f, manual, 0L);
        controller.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "org.telegram.messenger"),
                false);

        GboardKeyLayoutInspector.KeyInfo kCh = findKeyByText(ruLayout, "ч");
        GboardKeyLayoutInspector.KeyInfo kO = findKeyByText(ruLayout, "о");
        assertFalse(controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, kCh.centerX(), kCh.centerY(), 100L));
        assertFalse(controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_MOVE,
                0, kO.centerX(), kO.centerY(), 150L));
        assertFalse(controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, kO.centerX(), kO.centerY(), 200L));
        assertEquals("Cold-start stock swipe must not register starting letter tap",
                "", controller.getComposingWord());
    }

    @Test
    public void testAppendSwipeMoveHistoryPreservesMonotonicPrefixAndIgnoresDelegatedOrMultiTouch() {
        FakeEngine engine = new FakeEngine("ru");
        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Collections.singletonList(
                        new YandexT9ProtoModels.SuggestionItem("что", 1, "main", null)),
                false, Collections.<String>emptyList(), false);
        FakeNeurocorrect neuro = new FakeNeurocorrect();
        FakeSettings settings = new FakeSettings();
        FakeUi ui = new FakeUi();
        FakeTextEditor editor = new FakeTextEditor();
        ManualQueuedExecutor manual = new ManualQueuedExecutor();
        GboardKeyLayoutInspector.LayoutSnapshot ruLayout = buildRussianLayout();
        YandexT9InputController controller = new YandexT9InputController(
                engine, neuro, settings, ui, 500L, 12f, manual, 0L);
        controller.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "org.telegram.messenger"),
                false);

        GboardKeyLayoutInspector.KeyInfo kCh = findKeyByText(ruLayout, "ч");
        GboardKeyLayoutInspector.KeyInfo kS = findKeyByText(ruLayout, "с");
        GboardKeyLayoutInspector.KeyInfo kO = findKeyByText(ruLayout, "о");

        // 1. Pre-threshold historical samples are buffered ahead of threshold-crossing ACTION_MOVE
        //    with monotonic timestamps.
        float midX = (kCh.centerX() + kS.centerX()) * 0.5f;
        float midY = (kCh.centerY() + kS.centerY()) * 0.5f;
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, kCh.centerX(), kCh.centerY(), 1000L);
        controller.appendSwipeMoveHistory(0, midX, midY, 1015L);
        // Out-of-order historical timestamp must clamp to previous timestamp (15ms).
        controller.appendSwipeMoveHistory(0, kS.centerX(), kS.centerY(), 1010L);
        assertTrue(controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_MOVE,
                0, kO.centerX(), kO.centerY(), 1040L));
        manual.runAll();
        assertEquals(4, engine.lastQueryPointCount);
        assertEquals(Math.round(kCh.centerX()), engine.lastQueryPoints.get(0).x);
        assertEquals(0, engine.lastQueryPoints.get(0).timestampMs);
        assertEquals(Math.round(midX), engine.lastQueryPoints.get(1).x);
        assertEquals(15, engine.lastQueryPoints.get(1).timestampMs);
        assertEquals(Math.round(kS.centerX()), engine.lastQueryPoints.get(2).x);
        assertEquals(15, engine.lastQueryPoints.get(2).timestampMs);
        assertEquals(Math.round(kO.centerX()), engine.lastQueryPoints.get(3).x);
        assertEquals(40, engine.lastQueryPoints.get(3).timestampMs);

        // 2. Multi-touch cancels buffering; historical moves during 2-finger gesture are ignored.
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_CANCEL,
                0, kO.centerX(), kO.centerY(), 1050L);
        int swipePreviewsBeforeMulti = ui.swipePreviewCount;
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, kCh.centerX(), kCh.centerY(), 2000L);
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_POINTER_DOWN,
                1, kO.centerX(), kO.centerY(), 2010L);
        controller.appendSwipeMoveHistory(0, midX, midY, 2020L);
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_MOVE,
                0, kS.centerX(), kS.centerY(), 2030L);
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_POINTER_UP,
                1, kO.centerX(), kO.centerY(), 2040L);
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, kS.centerX(), kS.centerY(), 2050L);
        manual.runAll();
        assertEquals("Multi-touch gesture must not trigger swipe preview",
                swipePreviewsBeforeMulti, ui.swipePreviewCount);
        assertFalse("Multi-touch gesture must not trigger swipe query", engine.lastQueryWasSwipe);

        // 3. Delegated cold-start drag ignores subsequent appendSwipeMoveHistory calls.
        int queryCountBeforeDelegated = engine.queryCount;
        engine.fastReadyLocales.clear();
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, kCh.centerX(), kCh.centerY(), 3000L);
        assertFalse(controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_MOVE,
                0, kO.centerX(), kO.centerY(), 3020L));
        engine.fastReadyLocales.add("ru");
        controller.appendSwipeMoveHistory(0, kS.centerX(), kS.centerY(), 3030L);
        assertFalse(controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_MOVE,
                0, kO.centerX() + 20f, kO.centerY(), 3040L));
        manual.runAll();
        assertEquals("Delegated gesture must ignore subsequent swipe history",
                queryCountBeforeDelegated, engine.queryCount);
        assertEquals(swipePreviewsBeforeMulti, ui.swipePreviewCount);
    }

    @Test
    public void testLongSwipePreservesPrefixAndCapsAtMaxPointerPoints() {
        FakeEngine engine = new FakeEngine("ru");
        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Collections.singletonList(new YandexT9ProtoModels.SuggestionItem("привет", 1, "main", null)),
                false, Collections.<String>emptyList(), false);
        FakeNeurocorrect neuro = new FakeNeurocorrect();
        FakeSettings settings = new FakeSettings();
        FakeUi ui = new FakeUi();
        FakeTextEditor editor = new FakeTextEditor();
        ManualQueuedExecutor manual = new ManualQueuedExecutor();
        GboardKeyLayoutInspector.LayoutSnapshot ruLayout = buildRussianLayout();
        YandexT9InputController controller = new YandexT9InputController(
                engine, neuro, settings, ui, 500L, 12f, manual, 0L);
        controller.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "org.telegram.messenger"),
                false);

        GboardKeyLayoutInspector.KeyInfo kP = findKeyByText(ruLayout, "п");
        GboardKeyLayoutInspector.KeyInfo kO = findKeyByText(ruLayout, "о");
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, kP.centerX(), kP.centerY(), 1000L);
        float x = kP.centerX();
        float y = kP.centerY();
        for (int i = 1; i <= 620; i++) {
            x += (i % 2 == 0 ? 5f : -5f);
            float moveX = i == 1 ? kO.centerX() : x;
            controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_MOVE,
                    0, moveX, y + (i % 3) * 3f, 1000L + i * 2L);
        }
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, kO.centerX(), kO.centerY(), 1000L + 610L);
        manual.runAll();

        assertEquals(600, engine.lastQueryPointCount);
        for (int i = 1; i < engine.lastQueryPoints.size(); i++) {
            assertTrue("Timestamps must be monotonic non-decreasing",
                    engine.lastQueryPoints.get(i).timestampMs
                            >= engine.lastQueryPoints.get(i - 1).timestampMs);
        }
    }

    @Test
    public void testMidWordCandidateClickReplacesWholeWordWithoutLeavingTailOrAppending() {
        FakeEngine engine = new FakeEngine("ru");
        FakeNeurocorrect neuro = new FakeNeurocorrect();
        FakeSettings settings = new FakeSettings();
        FakeUi ui = new FakeUi();
        GboardKeyLayoutInspector.LayoutSnapshot ruLayout = buildRussianLayout();
        YandexT9InputController controller = newController(engine, neuro, settings, ui);
        controller.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "org.telegram.messenger"),
                false);

        // 1. Mid-word edit at end of text ("пр|вет" + tap 'м' -> "прм|вет"):
        //    engine receives full word "прмвет" with empty tapPoints & willAutocorrect=false,
        //    and candidate tap replaces BOTH halves cleanly -> "привет ".
        FakeTextEditor editor1 = new FakeTextEditor();
        editor1.setTextAroundCursor("пр", "вет");
        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Arrays.asList(
                        new YandexT9ProtoModels.SuggestionItem("привет", 1, "main", null),
                        new YandexT9ProtoModels.SuggestionItem("прмвет", 0, "", null)),
                true, Collections.<String>emptyList(), false);
        assertFalse(tapLetterPassThrough(controller, ruLayout, editor1, "м", "м", 1000L));
        assertEquals("Mid-word query must include trailing suffix after cursor",
                "прмвет", engine.queriedInputs.get(engine.queriedInputs.size() - 1));
        assertEquals("Mid-word query must pass empty tapPoints (length invariant)",
                0, engine.lastQueryPointCount);
        assertFalse("Mid-word composing must not auto-replace on Space", ui.lastWillAutocorrect);
        assertEquals("прмвет", ui.lastVerbatimTyped);

        // Mid-word Backspace pass-through reuses cached context+afterSuffix (0 extra IPCs!).
        int ipcBeforeMidBs = editor1.textBeforeCursorCalls;
        GboardKeyLayoutInspector.KeyInfo bsKey = findKeyByKind(
                ruLayout, GboardKeyLayoutInspector.KeyKind.BACKSPACE);
        assertNotNull(bsKey);
        assertFalse(controller.onTouchEvent(
                ruLayout, editor1, YandexT9InputController.ACTION_DOWN,
                0, bsKey.centerX(), bsKey.centerY(), 1100L));
        assertFalse(controller.onTouchEvent(
                ruLayout, editor1, YandexT9InputController.ACTION_UP,
                0, bsKey.centerX(), bsKey.centerY(), 1130L));
        editor1.deleteSurroundingText(1, 0);
        assertEquals("Mid-word Backspace must reuse cached context without extra Binder IPC",
                ipcBeforeMidBs, editor1.textBeforeCursorCalls);
        assertEquals("првет", engine.queriedInputs.get(engine.queriedInputs.size() - 1));
        assertFalse(tapLetterPassThrough(controller, ruLayout, editor1, "м", "м", 1200L));

        controller.onCandidateClicked(0, "привет", editor1);
        assertEquals("Mid-word candidate click must delete both prefix and trailing half",
                "привет ", editor1.getFullText());
        assertEquals("", editor1.getAfterCursorText());

        // 2. Mid-word inside a sentence ("прм|вет мир"): replaces whole word WITHOUT double space!
        FakeTextEditor editor2 = new FakeTextEditor();
        editor2.setTextAroundCursor("прм", "вет мир");
        controller.onCandidateClicked(0, "привет", editor2);
        assertEquals("Mid-word replacement before existing space must not double space",
                "привет мир", editor2.getFullText());
        assertEquals(" мир", editor2.getAfterCursorText());
        assertTrue("Mid-word replacement without inserted trailing space must hide bar",
                ui.barHidden);

        // 3. Mid-word before comma ("прм|вет, мир"): replaces whole word with NO space before comma!
        FakeTextEditor editor3 = new FakeTextEditor();
        editor3.setTextAroundCursor("прм", "вет, мир");
        controller.onCandidateClicked(0, "привет", editor3);
        assertEquals("привет, мир", editor3.getFullText());
        assertEquals(", мир", editor3.getAfterCursorText());

        // 4. Stale showingNextWordBar while cursor sits mid-word ("при|вет") must REPLACE word,
        //    never insert "при привет вет"!
        FakeTextEditor editor4 = new FakeTextEditor();
        editor4.commitText("всем ", 1);
        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Collections.singletonList(
                        new YandexT9ProtoModels.SuggestionItem("привет", 1, "main", null)),
                false, Collections.<String>emptyList(), false);
        controller.onCandidateClicked(0, "привет", editor4); // arms showingNextWordBar=true
        editor4.setTextAroundCursor("при", "вет");
        controller.onCandidateClicked(0, "привет", editor4);
        assertEquals("Stale next-word bar mid-word must replace whole word, never append",
                "привет ", editor4.getFullText());

        // 5. Failed deleteSurroundingText must NEVER append candidate onto undeleted word!
        FakeTextEditor editor5 = new FakeTextEditor();
        editor5.setTextAroundCursor("прм", "вет");
        editor5.failNextDelete = true;
        controller.onCandidateClicked(0, "привет", editor5);
        assertEquals("Failed delete must never append candidate onto undeleted word",
                "прмвет", editor5.getFullText());

        // 6. Space mid-word ("прм|вет") must split cleanly without autocorrecting half a word!
        FakeTextEditor editor6 = new FakeTextEditor();
        editor6.setTextAroundCursor("пр", "вет");
        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Collections.singletonList(
                        new YandexT9ProtoModels.SuggestionItem("привет", 1, "main", null)),
                true, Collections.<String>emptyList(), false);
        assertFalse(tapLetterPassThrough(controller, ruLayout, editor6, "м", "м", 2000L));
        GboardKeyLayoutInspector.KeyInfo spaceKey = findKeyByKind(
                ruLayout, GboardKeyLayoutInspector.KeyKind.SPACE);
        assertNotNull(spaceKey);
        assertFalse(controller.onTouchEvent(
                ruLayout, editor6, YandexT9InputController.ACTION_DOWN,
                0, spaceKey.centerX(), spaceKey.centerY(), 2100L));
        boolean spaceConsumed = controller.onTouchEvent(
                ruLayout, editor6, YandexT9InputController.ACTION_UP,
                0, spaceKey.centerX(), spaceKey.centerY(), 2130L);
        if (!spaceConsumed) {
            editor6.commitText(" ", 1);
        }
        assertEquals("Space mid-word must split without half-word autocorrect",
                "прм вет", editor6.getFullText());
    }

    @Test
    public void testMultiWordDuplicatePrefixGuardPreventsBagBagRunetaAndAllowsSingleWordRepeats() {
        FakeEngine engine = new FakeEngine("ru");
        FakeNeurocorrect neuro = new FakeNeurocorrect();
        FakeSettings settings = new FakeSettings();
        FakeUi ui = new FakeUi();
        GboardKeyLayoutInspector.LayoutSnapshot ruLayout = buildRussianLayout();
        GboardKeyLayoutInspector.KeyInfo spaceKey = findKeyByKind(
                ruLayout, GboardKeyLayoutInspector.KeyKind.SPACE);
        GboardKeyLayoutInspector.KeyInfo bsKey = findKeyByKind(
                ruLayout, GboardKeyLayoutInspector.KeyKind.BACKSPACE);
        assertNotNull(spaceKey);
        assertNotNull(bsKey);

        YandexT9InputController controller = newController(engine, neuro, settings, ui);
        controller.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "org.telegram.messenger"),
                false);

        // Pure helper checks
        assertEquals("рунета",
                YandexT9InputController.deduplicatePrecedingWordOverlap("баг ", "баг рунета"));
        assertEquals("рунета",
                YandexT9InputController.deduplicatePrecedingWordOverlap("Баг ", "баг рунета"));
        assertEquals("баг рунета",
                YandexT9InputController.deduplicatePrecedingWordOverlap("это ", "баг рунета"));
        assertEquals("да",
                YandexT9InputController.deduplicatePrecedingWordOverlap("да ", "да"));

        // 1. Typing "баг рунета" when engine returns "баг рунета" (willAutocorrect=true):
        //    must NOT highlight autocorrect and must produce "баг рунета " (never "баг баг рунета ")!
        FakeTextEditor editor1 = new FakeTextEditor();
        editor1.commitText("баг ", 1);
        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Collections.singletonList(
                        new YandexT9ProtoModels.SuggestionItem("баг рунета", 1, "main", null)),
                true, Collections.<String>emptyList(), false);
        long t = 1000L;
        for (String ch : new String[]{"р", "у", "н", "е", "т", "а"}) {
            assertFalse(tapLetterPassThrough(controller, ruLayout, editor1, ch, ch, t));
            t += 40L;
        }
        assertFalse("Multi-word overlap collapsing to typed word must not arm autocorrect",
                ui.lastWillAutocorrect);
        assertFalse(controller.onTouchEvent(
                ruLayout, editor1, YandexT9InputController.ACTION_DOWN,
                0, spaceKey.centerX(), spaceKey.centerY(), t));
        assertFalse(controller.onTouchEvent(
                ruLayout, editor1, YandexT9InputController.ACTION_UP,
                0, spaceKey.centerX(), spaceKey.centerY(), t + 30L));
        editor1.commitText(" ", 1);
        assertEquals("баг рунета ", editor1.getFullText());

        // 2. Typing "баг рунетс" with engine returning "баг рунета" (willAutocorrect=true):
        //    autocorrects to "баг рунета " (not "баг баг рунета ") and 1-tap Backspace undoes cleanly!
        FakeTextEditor editor2 = new FakeTextEditor();
        editor2.commitText("баг ", 1);
        t += 200L;
        for (String ch : new String[]{"р", "у", "н", "е", "т", "с"}) {
            assertFalse(tapLetterPassThrough(controller, ruLayout, editor2, ch, ch, t));
            t += 40L;
        }
        assertTrue(ui.lastWillAutocorrect);
        assertFalse(controller.onTouchEvent(
                ruLayout, editor2, YandexT9InputController.ACTION_DOWN,
                0, spaceKey.centerX(), spaceKey.centerY(), t));
        assertTrue(controller.onTouchEvent(
                ruLayout, editor2, YandexT9InputController.ACTION_UP,
                0, spaceKey.centerX(), spaceKey.centerY(), t + 30L));
        assertEquals("баг рунета ", editor2.getFullText());

        assertFalse(controller.onTouchEvent(
                ruLayout, editor2, YandexT9InputController.ACTION_DOWN,
                0, bsKey.centerX(), bsKey.centerY(), t + 80L));
        assertTrue(controller.onTouchEvent(
                ruLayout, editor2, YandexT9InputController.ACTION_UP,
                0, bsKey.centerX(), bsKey.centerY(), t + 110L));
        assertEquals("1-tap Backspace undo must restore original typo after overlap dedup",
                "баг рунетс", editor2.getFullText());

        // 3. Tapping candidate "баг рунета" after "баг рунетс" also deduplicates cleanly.
        controller.onCandidateClicked(0, "баг рунета", editor2);
        assertEquals("баг рунета ", editor2.getFullText());

        // 4. Swiping "баг рунета" right after "баг" also deduplicates cleanly.
        FakeTextEditor editor3 = new FakeTextEditor();
        editor3.commitText("баг", 1);
        GboardKeyLayoutInspector.KeyInfo kR = findKeyByText(ruLayout, "р");
        GboardKeyLayoutInspector.KeyInfo kA = findKeyByText(ruLayout, "а");
        assertNotNull(kR);
        assertNotNull(kA);
        assertFalse(controller.onTouchEvent(
                ruLayout, editor3, YandexT9InputController.ACTION_DOWN,
                0, kR.centerX(), kR.centerY(), t + 400L));
        assertTrue(controller.onTouchEvent(
                ruLayout, editor3, YandexT9InputController.ACTION_MOVE,
                0, kA.centerX(), kA.centerY(), t + 460L));
        assertTrue(controller.onTouchEvent(
                ruLayout, editor3, YandexT9InputController.ACTION_UP,
                0, kA.centerX(), kA.centerY(), t + 500L));
        assertEquals("баг рунета", editor3.getFullText());
    }

    @Test
    public void testPersonalDictionaryBlocksOneOffTyposAndAbandonedFragmentsUntilThreeOccurrences() {
        FakeEngine engine = new FakeEngine("ru");
        engine.defaultKnownDictionary = false;
        engine.knownDictionaryWords.add("привет");
        FakeNeurocorrect neuro = new FakeNeurocorrect();
        FakeSettings settings = new FakeSettings();
        FakeUi ui = new FakeUi();
        FakeTextEditor editor = new FakeTextEditor();
        GboardKeyLayoutInspector.LayoutSnapshot ruLayout = buildRussianLayout();
        GboardKeyLayoutInspector.KeyInfo spaceKey = findKeyByKind(
                ruLayout, GboardKeyLayoutInspector.KeyKind.SPACE);
        assertNotNull(spaceKey);

        YandexT9InputController controller = newController(engine, neuro, settings, ui);
        controller.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "org.telegram.messenger"),
                false);

        // 1. One-off OOV typo "прмвет" + Space must NOT be saved to personal dictionary!
        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Collections.singletonList(
                        new YandexT9ProtoModels.SuggestionItem("прмвет", 0, "", null)),
                false, Collections.<String>emptyList(), false);
        long t = 1000L;
        for (String ch : new String[]{"п", "р", "м", "в", "е", "т"}) {
            assertFalse(tapLetterPassThrough(controller, ruLayout, editor, ch, ch, t));
            t += 40L;
        }
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, spaceKey.centerX(), spaceKey.centerY(), t));
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, spaceKey.centerX(), spaceKey.centerY(), t + 30L));
        editor.commitText(" ", 1);
        assertTrue("1-time OOV typo 'прмвет' must not pollute personal dictionary",
                engine.acceptedRecords.isEmpty());

        // 2. Tapping verbatim left card (index = -1) for OOV "багтрунета" once must NOT learn it!
        t += 200L;
        for (String ch : new String[]{"б", "а", "г", "т", "р", "у", "н", "е", "т", "а"}) {
            assertFalse(tapLetterPassThrough(controller, ruLayout, editor, ch, ch, t));
            t += 30L;
        }
        controller.onCandidateClicked(-1, "багтрунета", editor);
        assertTrue("1-time verbatim OOV tap 'багтрунета' must not pollute personal dictionary",
                engine.acceptedRecords.isEmpty());

        // 3. Abandoned partial tap fragment ("прм") interrupted by a swipe must NOT be learned!
        t += 200L;
        for (String ch : new String[]{"п", "р", "м"}) {
            assertFalse(tapLetterPassThrough(controller, ruLayout, editor, ch, ch, t));
            t += 30L;
        }
        GboardKeyLayoutInspector.KeyInfo kP = findKeyByText(ruLayout, "п");
        GboardKeyLayoutInspector.KeyInfo kT = findKeyByText(ruLayout, "т");
        assertNotNull(kP);
        assertNotNull(kT);
        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Collections.singletonList(
                        new YandexT9ProtoModels.SuggestionItem("привет", 1, "main", null)),
                false, Collections.<String>emptyList(), false);
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, kP.centerX(), kP.centerY(), t));
        assertTrue(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_MOVE,
                0, kT.centerX(), kT.centerY(), t + 60L));
        assertTrue(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, kT.centerX(), kT.centerY(), t + 100L));
        assertTrue("Abandoned pre-swipe tap fragment 'прм' must never be recorded",
                engine.acceptedRecords.isEmpty());

        // 4. Known dictionary word "привет" IS learned immediately on first Space!
        t += 300L;
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, spaceKey.centerX(), spaceKey.centerY(), t));
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, spaceKey.centerX(), spaceKey.centerY(), t + 30L));
        editor.commitText(" ", 1);
        assertEquals(Collections.singletonList("привет->привет"), engine.acceptedRecords);
        engine.acceptedRecords.clear();

        // 5. Legitimate custom OOV word ("зубк") is learned ONLY on the 3rd distinct acceptance!
        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Collections.singletonList(
                        new YandexT9ProtoModels.SuggestionItem("зубк", 0, "", null)),
                false, Collections.<String>emptyList(), false);
        for (int attempt = 1; attempt <= 3; attempt++) {
            t += 200L;
            for (String ch : new String[]{"з", "у", "б", "к"}) {
                assertFalse(tapLetterPassThrough(controller, ruLayout, editor, ch, ch, t));
                t += 30L;
            }
            assertFalse(controller.onTouchEvent(
                    ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                    0, spaceKey.centerX(), spaceKey.centerY(), t));
            assertFalse(controller.onTouchEvent(
                    ruLayout, editor, YandexT9InputController.ACTION_UP,
                    0, spaceKey.centerX(), spaceKey.centerY(), t + 30L));
            editor.commitText(" ", 1);
            if (attempt < 3) {
                assertTrue("OOV word must not be learned on attempt " + attempt,
                        engine.acceptedRecords.isEmpty());
            } else {
                assertEquals("Deliberate OOV word should be learned on 3rd occurrence",
                        Collections.singletonList("зубк->зубк"), engine.acceptedRecords);
            }
        }

        // 6. Personal dict clear epoch flushes half-counted in-memory OOV counts (2 before clear +
        //    1 after clear must NOT learn the word!).
        engine.acceptedRecords.clear();
        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Collections.singletonList(
                        new YandexT9ProtoModels.SuggestionItem("абыр", 0, "", null)),
                false, Collections.<String>emptyList(), false);
        for (int attempt = 1; attempt <= 2; attempt++) {
            t += 200L;
            for (String ch : new String[]{"а", "б", "ы", "р"}) {
                assertFalse(tapLetterPassThrough(controller, ruLayout, editor, ch, ch, t));
                t += 30L;
            }
            assertFalse(controller.onTouchEvent(
                    ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                    0, spaceKey.centerX(), spaceKey.centerY(), t));
            assertFalse(controller.onTouchEvent(
                    ruLayout, editor, YandexT9InputController.ACTION_UP,
                    0, spaceKey.centerX(), spaceKey.centerY(), t + 30L));
            editor.commitText(" ", 1);
        }
        assertTrue(engine.acceptedRecords.isEmpty());
        engine.personalDictClearEpoch++;
        t += 200L;
        for (String ch : new String[]{"а", "б", "ы", "р"}) {
            assertFalse(tapLetterPassThrough(controller, ruLayout, editor, ch, ch, t));
            t += 30L;
        }
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, spaceKey.centerX(), spaceKey.centerY(), t));
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, spaceKey.centerX(), spaceKey.centerY(), t + 30L));
        editor.commitText(" ", 1);
        assertTrue("Personal dict clear epoch must reset partial in-memory OOV counts",
                engine.acceptedRecords.isEmpty());

        // 7. Pure eligibility checks reject digits, single chars, and spaces.
        assertFalse(YandexT9InputController.isEligiblePersonalDictWord("п"));
        assertFalse(YandexT9InputController.isEligiblePersonalDictWord("12345"));
        assertFalse(YandexT9InputController.isEligiblePersonalDictWord("v5"));
        assertFalse(YandexT9InputController.isEligiblePersonalDictWord("баг рунета"));
        assertTrue(YandexT9InputController.isEligiblePersonalDictWord("кто-то"));
        assertTrue(YandexT9InputController.isEligiblePersonalDictWord("don't"));
    }

    // ---- Test Helpers ----

    private static List<Integer> codePointsOf(String text) {
        List<Integer> cps = new ArrayList<>();
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            cps.add(Integer.valueOf(cp));
            i += Character.charCount(cp);
        }
        return cps;
    }

    private static GboardKeyLayoutInspector.LayoutSnapshot buildRussianLayout() {
        String[] rows = new String[] {
                "йцукенгшщзх",
                "фывапролджэ",
                "ячсмитьбю"
        };
        return buildLayoutFromRows("ru", rows);
    }

    private static GboardKeyLayoutInspector.LayoutSnapshot buildShiftedRussianLayout() {
        String[] rows = new String[] {
                "ЙЦУКЕНГШЩЗХ",
                "ФЫВАПРОЛДЖЭ",
                "ЯЧСМИТЬБЮ"
        };
        return buildLayoutFromRows("ru", rows);
    }

    private static GboardKeyLayoutInspector.LayoutSnapshot buildEnglishLayout() {
        String[] rows = new String[] {
                "qwertyuiop",
                "asdfghjkl",
                "zxcvbnm"
        };
        return buildLayoutFromRows("en", rows);
    }

    private static GboardKeyLayoutInspector.LayoutSnapshot buildSymbolsLayout() {
        List<GboardKeyLayoutInspector.KeyInfo> keys = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            keys.add(new GboardKeyLayoutInspector.KeyInfo(
                    i * 100, 0, 96, 120,
                    GboardKeyLayoutInspector.KeyKind.OTHER,
                    String.valueOf(i), 0, null, false));
        }
        return new GboardKeyLayoutInspector.LayoutSnapshot(1000, 480, "en", keys);
    }

    private static GboardKeyLayoutInspector.LayoutSnapshot buildLayoutFromRows(
            String locale, String[] rows) {
        List<GboardKeyLayoutInspector.KeyInfo> keys = new ArrayList<>();
        int keyW = 90;
        int keyH = 110;
        for (int r = 0; r < rows.length; r++) {
            String row = rows[r];
            for (int c = 0; c < row.length(); c++) {
                String ch = row.substring(c, c + 1);
                int cp = ch.codePointAt(0);
                keys.add(new GboardKeyLayoutInspector.KeyInfo(
                        c * keyW, r * keyH, keyW - 4, keyH - 4,
                        GboardKeyLayoutInspector.KeyKind.LETTER,
                        ch, Character.toLowerCase(cp), null, Character.isUpperCase(cp)));
            }
        }
        // Bottom row: Shift, Space, Backspace, Enter
        int bottomY = 3 * keyH;
        keys.add(new GboardKeyLayoutInspector.KeyInfo(
                0, bottomY, 140, keyH, GboardKeyLayoutInspector.KeyKind.SHIFT,
                "⇧", 0, null, false));
        keys.add(new GboardKeyLayoutInspector.KeyInfo(
                200, bottomY, 500, keyH, GboardKeyLayoutInspector.KeyKind.SPACE,
                "", 0, null, false));
        keys.add(new GboardKeyLayoutInspector.KeyInfo(
                700, bottomY, 70, keyH, GboardKeyLayoutInspector.KeyKind.OTHER,
                ".", 0, null, false));
        keys.add(new GboardKeyLayoutInspector.KeyInfo(
                775, bottomY, 90, keyH, GboardKeyLayoutInspector.KeyKind.BACKSPACE,
                "⌫", 0, null, false));
        keys.add(new GboardKeyLayoutInspector.KeyInfo(
                870, bottomY, 140, keyH, GboardKeyLayoutInspector.KeyKind.ENTER,
                "↵", 0, null, false));
        return new GboardKeyLayoutInspector.LayoutSnapshot(1020, 460, locale, keys);
    }

    private static GboardKeyLayoutInspector.KeyInfo findKeyByText(
            GboardKeyLayoutInspector.LayoutSnapshot layout, String text) {
        for (GboardKeyLayoutInspector.KeyInfo key : layout.keys) {
            if (text.equals(key.primaryText)) {
                return key;
            }
        }
        return null;
    }

    private static GboardKeyLayoutInspector.KeyInfo findKeyByKind(
            GboardKeyLayoutInspector.LayoutSnapshot layout,
            GboardKeyLayoutInspector.KeyKind kind) {
        for (GboardKeyLayoutInspector.KeyInfo key : layout.keys) {
            if (key.kind == kind) {
                return key;
            }
        }
        return null;
    }

    private static final class FakeTextEditor implements YandexT9InputController.TextEditorPort {
        private final StringBuilder committed = new StringBuilder();
        private final StringBuilder afterCursor = new StringBuilder();
        private String composing = "";
        boolean failNextDelete;
        int batchEditCount;
        int activeBatchDepth;
        int textBeforeCursorCalls;
        int deleteCount;
        int finishComposingCount;
        final List<String> committedTexts = new ArrayList<>();

        synchronized void setTextAroundCursor(String before, String after) {
            committed.setLength(0);
            if (before != null) {
                committed.append(before);
            }
            composing = "";
            afterCursor.setLength(0);
            if (after != null) {
                afterCursor.append(after);
            }
        }

        synchronized String getAfterCursorText() {
            return afterCursor.toString();
        }

        synchronized String getFullText() {
            return committed.toString() + composing + afterCursor.toString();
        }

        @Override
        public synchronized CharSequence getTextBeforeCursor(int n) {
            textBeforeCursorCalls++;
            String before = committed.toString() + composing;
            if (n <= 0 || before.isEmpty()) {
                return "";
            }
            int start = Math.max(0, before.length() - n);
            return before.substring(start);
        }

        @Override
        public synchronized CharSequence getTextAfterCursor(int n) {
            if (n <= 0 || afterCursor.length() == 0) {
                return "";
            }
            int end = Math.min(n, afterCursor.length());
            return afterCursor.substring(0, end);
        }

        @Override
        public synchronized boolean setComposingText(CharSequence text, int newCursorPosition) {
            composing = text != null ? text.toString() : "";
            return true;
        }

        @Override
        public synchronized boolean commitText(CharSequence text, int newCursorPosition) {
            composing = "";
            if (text != null) {
                String str = text.toString();
                committed.append(str);
                committedTexts.add(str);
            }
            return true;
        }

        @Override
        public synchronized boolean finishComposingText() {
            finishComposingCount++;
            committed.append(composing);
            composing = "";
            return true;
        }

        @Override
        public synchronized boolean deleteSurroundingText(int beforeLength, int afterLength) {
            deleteCount++;
            finishComposingText();
            if (failNextDelete) {
                failNextDelete = false;
                return false;
            }
            int toDeleteBefore = Math.min(Math.max(0, beforeLength), committed.length());
            committed.delete(committed.length() - toDeleteBefore, committed.length());
            int toDeleteAfter = Math.min(Math.max(0, afterLength), afterCursor.length());
            afterCursor.delete(0, toDeleteAfter);
            return true;
        }

        @Override
        public synchronized void beginBatchEdit() {
            batchEditCount++;
            activeBatchDepth++;
        }

        @Override
        public synchronized void endBatchEdit() {
            activeBatchDepth--;
        }
    }

    /**
     * Simulates a host app or Gboard InputConnection sync calling {@link #finishComposingText()}
     * after every single edit operation (reproducing the root cause of append-instead-of-replace).
     */
    private static final class HostStripsComposingEditor implements YandexT9InputController.TextEditorPort {
        private final FakeTextEditor delegate = new FakeTextEditor();
        int setComposingCount;
        int deleteCount;

        String getFullText() {
            return delegate.getFullText();
        }

        @Override
        public CharSequence getTextBeforeCursor(int n) {
            return delegate.getTextBeforeCursor(n);
        }

        @Override
        public boolean setComposingText(CharSequence text, int newCursorPosition) {
            setComposingCount++;
            boolean ok = delegate.setComposingText(text, newCursorPosition);
            delegate.finishComposingText();
            return ok;
        }

        @Override
        public boolean commitText(CharSequence text, int newCursorPosition) {
            boolean ok = delegate.commitText(text, newCursorPosition);
            delegate.finishComposingText();
            return ok;
        }

        @Override
        public boolean finishComposingText() {
            return delegate.finishComposingText();
        }

        @Override
        public boolean deleteSurroundingText(int beforeLength, int afterLength) {
            deleteCount++;
            boolean ok = delegate.deleteSurroundingText(beforeLength, afterLength);
            delegate.finishComposingText();
            return ok;
        }

        @Override
        public void beginBatchEdit() {
            delegate.beginBatchEdit();
        }

        @Override
        public void endBatchEdit() {
            delegate.endBatchEdit();
        }
    }

    private static final class ManualQueuedExecutor implements Executor {
        private final ArrayDeque<Runnable> queue = new ArrayDeque<>();

        @Override
        public synchronized void execute(Runnable command) {
            queue.addLast(command);
        }

        void runAll() {
            while (true) {
                Runnable next;
                synchronized (this) {
                    next = queue.pollFirst();
                }
                if (next == null) {
                    return;
                }
                next.run();
            }
        }
    }

    private static class FakeEngine implements YandexT9InputController.EnginePort {
        private final Set<String> loadedLocales = new HashSet<>();
        final Set<String> fastReadyLocales = new HashSet<>();
        volatile YandexT9ProtoModels.SuggestionsResult nextQueryResult =
                YandexT9ProtoModels.SuggestionsResult.empty();
        final List<String> queriedInputs = Collections.synchronizedList(new ArrayList<String>());
        final List<String> warmedUpLocales = Collections.synchronizedList(new ArrayList<String>());
        int asyncWarmupCalls;
        int layoutUpdateCount;
        int queryCount;
        boolean lastQueryWasSwipe;
        boolean lastQueryIsFinalSwipe;
        int lastQueryPointCount;
        List<YandexT9ProtoModels.TouchPoint> lastQueryPoints = Collections.emptyList();
        int lastCapMode;
        boolean lastAutocorrectEnabled = true;
        boolean defaultKnownDictionary = true;
        long personalDictClearEpoch;
        final Set<String> knownDictionaryWords = new HashSet<>();
        final List<String> acceptedRecords = new ArrayList<>();
        String lastAcceptedRecord = "";
        String lastAcceptedLocale = "";
        volatile CountDownLatch queryEnteredLatch;
        volatile CountDownLatch queryBlockLatch;
        volatile CountDownLatch queryCompletedLatch;

        FakeEngine(String... locales) {
            loadedLocales.addAll(Arrays.asList(locales));
            fastReadyLocales.addAll(Arrays.asList(locales));
        }

        @Override
        public synchronized boolean ensureLoadedForLocale(String locale) {
            if (loadedLocales.contains(locale)) {
                fastReadyLocales.add(locale);
                return true;
            }
            return false;
        }

        @Override
        public synchronized boolean isLocaleReadyFast(String locale) {
            return fastReadyLocales.contains(locale);
        }

        @Override
        public synchronized void ensureLoadedForLocaleAsync(String locale) {
            asyncWarmupCalls++;
            warmedUpLocales.add(locale);
            ensureLoadedForLocale(locale);
        }

        @Override
        public synchronized void updateKeyboardLayout(String locale, String layoutId,
                int width, int height, int mostCommonKeyWidth, int mostCommonKeyHeight,
                List<YandexT9ProtoModels.KeyRect> keys) {
            layoutUpdateCount++;
        }

        @Override
        public YandexT9ProtoModels.SuggestionsResult querySuggestions(String locale,
                String typedInput, List<YandexT9ProtoModels.TouchPoint> points,
                List<String> prevWords, boolean startOfSentence, String fullContext,
                String packageName, boolean isSwipe,
                int capitalizationMode, boolean autocorrectEnabled) {
            return querySuggestions(locale, typedInput, points, prevWords, startOfSentence,
                    fullContext, packageName, isSwipe, isSwipe, capitalizationMode,
                    autocorrectEnabled);
        }

        @Override
        public YandexT9ProtoModels.SuggestionsResult querySuggestions(String locale,
                String typedInput, List<YandexT9ProtoModels.TouchPoint> points,
                List<String> prevWords, boolean startOfSentence, String fullContext,
                String packageName, boolean isSwipe, boolean isFinalSwipe,
                int capitalizationMode, boolean autocorrectEnabled) {
            CountDownLatch entered = queryEnteredLatch;
            CountDownLatch block = queryBlockLatch;
            CountDownLatch completed = queryCompletedLatch;
            if (entered != null) {
                entered.countDown();
            }
            if (block != null) {
                try {
                    block.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
            synchronized (this) {
                queryCount++;
                queriedInputs.add(typedInput != null ? typedInput : "");
                lastQueryWasSwipe = isSwipe;
                lastQueryIsFinalSwipe = isFinalSwipe;
                lastQueryPointCount = points != null ? points.size() : 0;
                lastQueryPoints = points != null
                        ? new ArrayList<>(points)
                        : Collections.<YandexT9ProtoModels.TouchPoint>emptyList();
                lastCapMode = capitalizationMode;
                lastAutocorrectEnabled = autocorrectEnabled;
            }
            YandexT9ProtoModels.SuggestionsResult result = nextQueryResult;
            if (completed != null) {
                completed.countDown();
            }
            return result;
        }

        @Override
        public synchronized boolean isKnownDictionaryWord(String locale, String word) {
            if (defaultKnownDictionary) {
                return true;
            }
            return word != null
                    && knownDictionaryWords.contains(word.toLowerCase(java.util.Locale.ROOT));
        }

        @Override
        public synchronized long getPersonalDictClearEpoch() {
            return personalDictClearEpoch;
        }

        @Override
        public synchronized void recordAcceptedWord(String locale, String typedWord,
                String acceptedWord, String prevWord, boolean isSwipe) {
            lastAcceptedLocale = locale != null ? locale : "";
            lastAcceptedRecord = typedWord + "->" + acceptedWord;
            acceptedRecords.add(lastAcceptedRecord);
        }

        @Override
        public void savePersonalDictionariesAsync() {
        }
    }

    private static final class FakeNeurocorrect implements YandexT9InputController.NeurocorrectPort {
        boolean available;
        String lastRequestedSentence;
        YandexNeurocorrectEngine.Callback lastCallback;

        @Override
        public boolean isAvailable() {
            return available;
        }

        @Override
        public void requestCorrectionAsync(String sentence,
                YandexNeurocorrectEngine.Callback callback) {
            lastRequestedSentence = sentence;
            lastCallback = callback;
        }
    }

    private static final class FakeSettings implements YandexT9InputController.SettingsPort {
        boolean enabled = true;
        boolean autocorrectEnabled = true;
        boolean swipeEnabled = true;
        boolean multiAutoccEnabled = true;
        boolean neurocorrectEnabled;
        boolean coreEngineReady = true;
        boolean setupBannerDismissed;

        @Override
        public boolean isEnabled() {
            return enabled;
        }

        @Override
        public boolean isAutocorrectEnabled() {
            return autocorrectEnabled;
        }

        @Override
        public boolean isSwipeEnabled() {
            return swipeEnabled;
        }

        @Override
        public boolean isMultiAutoccEnabled() {
            return multiAutoccEnabled;
        }

        @Override
        public boolean isNeurocorrectEnabled() {
            return neurocorrectEnabled;
        }

        @Override
        public boolean isCoreEngineReady() {
            return coreEngineReady;
        }

        @Override
        public boolean isSetupBannerDismissed() {
            return setupBannerDismissed;
        }

        @Override
        public void dismissSetupBanner() {
            setupBannerDismissed = true;
        }
    }

    private static final class FakeUi implements YandexT9InputController.UiPort {
        int syntheticCancelCount;
        long lastSyntheticCancelDownTimeMs;
        int swipeTrailUpdateCount;
        int swipeTrailClearCount;
        int swipePreviewCount;
        int hideBarCount;
        int runOnUiThreadCount;
        boolean setupBannerShown;
        boolean barHidden;
        boolean lastWillAutocorrect;
        String lastVerbatimTyped = "";
        String lastNeuroOriginal;
        String lastNeuroCorrected;
        String nativeCenterCandidateText;
        final List<String> composingUiNotifications = new ArrayList<>();
        List<YandexT9ProtoModels.SuggestionItem> lastSuggestions = Collections.emptyList();
        List<YandexT9ProtoModels.SuggestionItem> lastSwipePreviewSuggestions =
                Collections.emptyList();

        @Override
        public synchronized void showCandidates(List<YandexT9ProtoModels.SuggestionItem> suggestions,
                String verbatimTyped, boolean willAutocorrect,
                String neuroOriginal, String neuroCorrected) {
            barHidden = false;
            lastSuggestions = suggestions != null ? suggestions : Collections.emptyList();
            lastVerbatimTyped = verbatimTyped != null ? verbatimTyped : "";
            lastWillAutocorrect = willAutocorrect;
            lastNeuroOriginal = neuroOriginal;
            lastNeuroCorrected = neuroCorrected;
        }

        @Override
        public synchronized void showSwipePreview(
                List<YandexT9ProtoModels.SuggestionItem> suggestions) {
            barHidden = false;
            swipePreviewCount++;
            lastSwipePreviewSuggestions = suggestions != null
                    ? suggestions : Collections.emptyList();
        }

        @Override
        public synchronized void showSetupBanner() {
            barHidden = false;
            setupBannerShown = true;
        }

        @Override
        public synchronized void hideBar() {
            barHidden = true;
            hideBarCount++;
        }

        @Override
        public synchronized void updateSwipeTrail(List<YandexT9ProtoModels.TouchPoint> points) {
            swipeTrailUpdateCount++;
        }

        @Override
        public synchronized void clearSwipeTrail() {
            swipeTrailClearCount++;
        }

        @Override
        public void openSetupActivity() {
        }

        @Override
        public synchronized void dispatchSyntheticCancel(long gestureDownTimeMs) {
            syntheticCancelCount++;
            lastSyntheticCancelDownTimeMs = gestureDownTimeMs;
        }

        @Override
        public synchronized String getNativeCenterCandidateText() {
            return nativeCenterCandidateText;
        }

        @Override
        public synchronized void onComposingWordUpdatedOnUiThread(String composingWord) {
            composingUiNotifications.add(composingWord);
        }

        @Override
        public void runOnUiThread(Runnable action) {
            synchronized (this) {
                runOnUiThreadCount++;
            }
            if (action != null) {
                action.run();
            }
        }
    }

    private static final class FakeClock implements YandexT9InputController.MonotonicClock {
        private long nowMs;

        FakeClock(long initialMs) {
            this.nowMs = initialMs;
        }

        void advance(long deltaMs) {
            this.nowMs += deltaMs;
        }

        @Override
        public long nowMs() {
            return nowMs;
        }
    }

    private enum MockActionType {
        PRESS,
        LONG_PRESS,
        SLIDE_UP
    }

    private static final class MockKeyData {
        @SuppressWarnings("unused")
        private final int keyCode = 0;
        @SuppressWarnings("unused")
        private final Object payloadObj;

        MockKeyData(Object payloadObj) {
            this.payloadObj = payloadObj;
        }
    }

    private static final class MockActionDef {
        @SuppressWarnings("unused")
        private final MockActionType kind;
        @SuppressWarnings("unused")
        private final List<MockKeyData> entries;
        @SuppressWarnings("unused")
        private final List<String> popupLabels;

        MockActionDef(MockActionType kind, List<MockKeyData> entries, List<String> popupLabels) {
            this.kind = kind;
            this.entries = entries;
            this.popupLabels = popupLabels;
        }
    }

    private static final class MockSoftKeyDef {
        @SuppressWarnings("unused")
        private final List<MockActionDef> defs;
        @SuppressWarnings("unused")
        private final List<CharSequence> keyLabels;
        @SuppressWarnings("unused")
        private final String accessibilityDesc;

        MockSoftKeyDef(List<MockActionDef> defs, List<CharSequence> keyLabels,
                String accessibilityDesc) {
            this.defs = defs;
            this.keyLabels = keyLabels;
            this.accessibilityDesc = accessibilityDesc;
        }
    }
}
