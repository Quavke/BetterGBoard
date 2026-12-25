package dev.jason.gboardpatches.extension.yandext9.input;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import dev.jason.gboardpatches.extension.yandext9.engine.YandexNeurocorrectEngine;
import dev.jason.gboardpatches.extension.yandext9.engine.YandexT9ProtoModels;

/**
 * Pure-JVM JUnit 4 unit tests for {@link YandexT9InputController} and
 * {@link GboardKeyLayoutInspector}.
 */
public final class YandexT9InputStateMachineTest {
    private static final long LONG_PRESS_MS = 400L;
    private static final float TOUCH_SLOP_PX = 16f;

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

        YandexT9InputController controller = new YandexT9InputController(
                engine, neuro, settings, ui, LONG_PRESS_MS, TOUCH_SLOP_PX);
        controller.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "org.telegram.messenger"),
                false);

        // Type "привт"
        long t = 1000L;
        for (String ch : new String[] {"п", "р", "и", "в", "т"}) {
            GboardKeyLayoutInspector.KeyInfo key = findKeyByText(ruLayout, ch);
            assertNotNull("Missing test key: " + ch, key);
            assertFalse(controller.onTouchEvent(
                    ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                    0, key.centerX(), key.centerY(), t));
            assertTrue(controller.onTouchEvent(
                    ruLayout, editor, YandexT9InputController.ACTION_UP,
                    0, key.centerX(), key.centerY(), t + 40L));
            t += 90L;
        }

        assertEquals("привт", editor.getFullText());
        assertEquals("привт", controller.getComposingWord());
        assertTrue(ui.lastWillAutocorrect);
        assertEquals(5, ui.syntheticCancelCount);
        assertEquals(1, engine.layoutUpdateCount);

        // Tap spacebar -> autocorrects to "привет "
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

        // Tapping spacebar again commits literal "привт " (without re-autocorrecting!)
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, spaceKey.centerX(), spaceKey.centerY(), t));
        assertTrue(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, spaceKey.centerX(), spaceKey.centerY(), t + 35L));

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

        YandexT9InputController controller = new YandexT9InputController(
                engine, neuro, settings, ui, LONG_PRESS_MS, TOUCH_SLOP_PX);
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

        YandexT9InputController controller = new YandexT9InputController(
                engine, neuro, settings, ui, LONG_PRESS_MS, TOUCH_SLOP_PX);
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
        YandexT9InputController loadedController = new YandexT9InputController(
                loadedEngine, neuro, settings, ui, LONG_PRESS_MS, TOUCH_SLOP_PX);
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

        YandexT9InputController controller = new YandexT9InputController(
                engine, neuro, settings, ui, LONG_PRESS_MS, TOUCH_SLOP_PX);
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
        assertFalse(controller.onTouchEvent(
                enLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, keyA.centerX(), keyA.centerY(), 2000L));
        assertTrue(controller.onTouchEvent(
                enLayout, editor, YandexT9InputController.ACTION_UP,
                0, keyA.centerX(), keyA.centerY(), 2040L));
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

        YandexT9InputController controller = new YandexT9InputController(
                engine, neuro, settings, ui, LONG_PRESS_MS, TOUCH_SLOP_PX);
        controller.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "org.telegram.messenger"),
                false);

        // Type "дела" and press space -> triggers neurocorrect on "привет как дела"
        long t = 100L;
        for (String ch : new String[] {"д", "е", "л", "а"}) {
            GboardKeyLayoutInspector.KeyInfo key = findKeyByText(ruLayout, ch);
            assertNotNull(key);
            controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                    0, key.centerX(), key.centerY(), t);
            controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                    0, key.centerX(), key.centerY(), t + 30L);
            t += 60L;
        }
        GboardKeyLayoutInspector.KeyInfo spaceKey = findKeyByKind(
                ruLayout, GboardKeyLayoutInspector.KeyKind.SPACE);
        assertNotNull(spaceKey);
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, spaceKey.centerX(), spaceKey.centerY(), t);
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, spaceKey.centerX(), spaceKey.centerY(), t + 30L);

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

        YandexT9InputController controller = new YandexT9InputController(
                engine, neuro, settings, ui, LONG_PRESS_MS, TOUCH_SLOP_PX);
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
        //    ptr2 DOWN/UP 'и', ptr0 final UP -> none of the 3 letters are dropped.
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, kP.centerX(), kP.centerY(), 1000L));
        assertTrue(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_POINTER_DOWN,
                1, kR.centerX(), kR.centerY(), 1030L));
        assertTrue(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_POINTER_UP,
                1, kR.centerX(), kR.centerY(), 1060L));
        assertTrue(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_POINTER_DOWN,
                2, kI.centerX(), kI.centerY(), 1090L));
        assertTrue(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_POINTER_UP,
                2, kI.centerX(), kI.centerY(), 1120L));
        assertTrue(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, kP.centerX(), kP.centerY(), 1150L));

        assertEquals("при", editor.getFullText());
        assertEquals("при", controller.getComposingWord());
        assertEquals(1, ui.syntheticCancelCount);

        // 2. Overlapping letter + punctuation '.' -> finalizes composing and commits '.'
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, kP.centerX(), kP.centerY(), 2000L));
        assertTrue(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_POINTER_DOWN,
                1, kDot.centerX(), kDot.centerY(), 2030L));
        assertEquals("Composing must finalize before punctuation", "", controller.getComposingWord());
        assertTrue(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_POINTER_UP,
                1, kDot.centerX(), kDot.centerY(), 2060L));
        assertTrue(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, kP.centerX(), kP.centerY(), 2090L));
        assertEquals("прип.", editor.getFullText());

        // 3. Overlapping letter + ENTER -> finalizes composing and commits newline
        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, kR.centerX(), kR.centerY(), 3000L));
        assertTrue(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_POINTER_DOWN,
                1, kEnter.centerX(), kEnter.centerY(), 3030L));
        assertTrue(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_POINTER_UP,
                1, kEnter.centerX(), kEnter.centerY(), 3060L));
        assertTrue(controller.onTouchEvent(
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

        YandexT9InputController controller = new YandexT9InputController(
                engine, neuro, settings, ui, LONG_PRESS_MS, TOUCH_SLOP_PX);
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

        YandexT9InputController controller = new YandexT9InputController(
                engine, neuro, settings, ui, LONG_PRESS_MS, TOUCH_SLOP_PX);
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

        // Type 'п' and autocorrect to "привет " on space
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, kP.centerX(), kP.centerY(), 100L);
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, kP.centerX(), kP.centerY(), 140L);
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, spaceKey.centerX(), spaceKey.centerY(), 200L);
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, spaceKey.centerX(), spaceKey.centerY(), 240L);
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
                        ch, Character.toLowerCase(cp), null, false));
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
        private String composing = "";
        int batchEditCount;
        int activeBatchDepth;

        String getFullText() {
            return committed.toString() + composing;
        }

        @Override
        public CharSequence getTextBeforeCursor(int n) {
            String full = getFullText();
            if (n <= 0 || full.isEmpty()) {
                return "";
            }
            int start = Math.max(0, full.length() - n);
            return full.substring(start);
        }

        @Override
        public boolean setComposingText(CharSequence text, int newCursorPosition) {
            composing = text != null ? text.toString() : "";
            return true;
        }

        @Override
        public boolean commitText(CharSequence text, int newCursorPosition) {
            composing = "";
            if (text != null) {
                committed.append(text);
            }
            return true;
        }

        @Override
        public boolean finishComposingText() {
            committed.append(composing);
            composing = "";
            return true;
        }

        @Override
        public boolean deleteSurroundingText(int beforeLength, int afterLength) {
            finishComposingText();
            int toDelete = Math.min(beforeLength, committed.length());
            committed.delete(committed.length() - toDelete, committed.length());
            return true;
        }

        @Override
        public void beginBatchEdit() {
            batchEditCount++;
            activeBatchDepth++;
        }

        @Override
        public void endBatchEdit() {
            activeBatchDepth--;
        }
    }

    private static final class FakeEngine implements YandexT9InputController.EnginePort {
        private final Set<String> loadedLocales = new HashSet<>();
        YandexT9ProtoModels.SuggestionsResult nextQueryResult =
                YandexT9ProtoModels.SuggestionsResult.empty();
        int layoutUpdateCount;
        int queryCount;
        boolean lastQueryWasSwipe;
        int lastQueryPointCount;
        String lastAcceptedRecord = "";

        FakeEngine(String... locales) {
            loadedLocales.addAll(Arrays.asList(locales));
        }

        @Override
        public boolean ensureLoadedForLocale(String locale) {
            return loadedLocales.contains(locale);
        }

        @Override
        public void updateKeyboardLayout(String locale, String layoutId, int width, int height,
                int mostCommonKeyWidth, int mostCommonKeyHeight,
                List<YandexT9ProtoModels.KeyRect> keys) {
            layoutUpdateCount++;
        }

        @Override
        public YandexT9ProtoModels.SuggestionsResult querySuggestions(String locale,
                String typedInput, List<YandexT9ProtoModels.TouchPoint> points,
                List<String> prevWords, boolean startOfSentence, String fullContext,
                String packageName, boolean isSwipe) {
            queryCount++;
            lastQueryWasSwipe = isSwipe;
            lastQueryPointCount = points != null ? points.size() : 0;
            return nextQueryResult;
        }

        @Override
        public void recordAcceptedWord(String locale, String typedWord, String acceptedWord,
                String prevWord, boolean isSwipe) {
            lastAcceptedRecord = typedWord + "->" + acceptedWord;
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
        int swipeTrailUpdateCount;
        int swipeTrailClearCount;
        boolean setupBannerShown;
        boolean barHidden;
        boolean lastWillAutocorrect;
        String lastNeuroOriginal;
        String lastNeuroCorrected;
        List<YandexT9ProtoModels.SuggestionItem> lastSuggestions = Collections.emptyList();

        @Override
        public void showCandidates(List<YandexT9ProtoModels.SuggestionItem> suggestions,
                boolean willAutocorrect, String neuroOriginal, String neuroCorrected) {
            barHidden = false;
            lastSuggestions = suggestions != null ? suggestions : Collections.emptyList();
            lastWillAutocorrect = willAutocorrect;
            lastNeuroOriginal = neuroOriginal;
            lastNeuroCorrected = neuroCorrected;
        }

        @Override
        public void showSetupBanner() {
            barHidden = false;
            setupBannerShown = true;
        }

        @Override
        public void hideBar() {
            barHidden = true;
        }

        @Override
        public void updateSwipeTrail(List<YandexT9ProtoModels.TouchPoint> points) {
            swipeTrailUpdateCount++;
        }

        @Override
        public void clearSwipeTrail() {
            swipeTrailClearCount++;
        }

        @Override
        public void openSetupActivity() {
        }

        @Override
        public void dispatchSyntheticCancel() {
            syntheticCancelCount++;
        }
    }
}
