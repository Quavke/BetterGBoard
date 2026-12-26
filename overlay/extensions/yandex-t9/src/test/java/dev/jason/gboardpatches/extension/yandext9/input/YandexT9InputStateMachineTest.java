package dev.jason.gboardpatches.extension.yandext9.input;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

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

        YandexT9InputController controller = new YandexT9InputController(
                engine, neuro, settings, ui, LONG_PRESS_MS, TOUCH_SLOP_PX);
        controller.setMonotonicClockForTest(clock);
        controller.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "org.telegram.messenger"),
                false);

        long t = 1000L;
        for (String ch : new String[] {"п", "р", "и", "в", "т"}) {
            GboardKeyLayoutInspector.KeyInfo key = findKeyByText(ruLayout, ch);
            assertNotNull(key);
            controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                    0, key.centerX(), key.centerY(), t);
            controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                    0, key.centerX(), key.centerY(), t + 25L);
            t += 50L;
            clock.advance(50L);
        }
        assertEquals("привт", controller.getComposingWord());
        assertFalse(ui.barHidden);

        // 1. Stale Binder callback within 250ms grace window (even if editor lags behind) keeps state.
        clock.advance(100L);
        FakeTextEditor laggingEmptyEditor = new FakeTextEditor();
        controller.onSelectionUpdated(0, 0, laggingEmptyEditor);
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

        YandexT9InputController controller = new YandexT9InputController(
                engine, neuro, settings, ui, LONG_PRESS_MS, TOUCH_SLOP_PX);
        controller.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "org.telegram.messenger"),
                false);

        // 1. Single-shot auto-shift: Gboard stays visually shifted because of ACTION_CANCEL,
        //    yet 2nd+ letters are lowercased ("Привет") and capMode=1 is passed to engine.
        long t = 1000L;
        for (String ch : new String[] {"П", "Р", "И", "В", "Е", "Т"}) {
            GboardKeyLayoutInspector.KeyInfo key = findKeyByText(shiftedRuLayout, ch);
            assertNotNull("Missing shifted key: " + ch, key);
            controller.onTouchEvent(shiftedRuLayout, editor, YandexT9InputController.ACTION_DOWN,
                    0, key.centerX(), key.centerY(), t);
            controller.onTouchEvent(shiftedRuLayout, editor, YandexT9InputController.ACTION_UP,
                    0, key.centerX(), key.centerY(), t + 30L);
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
        controller.onTouchEvent(shiftedRuLayout, editor, YandexT9InputController.ACTION_UP,
                0, spaceKey.centerX(), spaceKey.centerY(), t + 30L);
        t += 100L;

        for (String ch : new String[] {"К", "А", "К"}) {
            GboardKeyLayoutInspector.KeyInfo key = findKeyByText(shiftedRuLayout, ch);
            assertNotNull(key);
            controller.onTouchEvent(shiftedRuLayout, editor, YandexT9InputController.ACTION_DOWN,
                    0, key.centerX(), key.centerY(), t);
            controller.onTouchEvent(shiftedRuLayout, editor, YandexT9InputController.ACTION_UP,
                    0, key.centerX(), key.centerY(), t + 30L);
            t += 70L;
        }
        assertEquals("Привет как", editor.getFullText());
        assertEquals(YandexT9InputController.CAP_MODE_LOWER, engine.lastCapMode);

        // Space before Caps Lock word.
        controller.onTouchEvent(shiftedRuLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, spaceKey.centerX(), spaceKey.centerY(), t);
        controller.onTouchEvent(shiftedRuLayout, editor, YandexT9InputController.ACTION_UP,
                0, spaceKey.centerX(), spaceKey.centerY(), t + 30L);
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
            GboardKeyLayoutInspector.KeyInfo key = findKeyByText(shiftedRuLayout, ch);
            assertNotNull(key);
            controller.onTouchEvent(shiftedRuLayout, editor, YandexT9InputController.ACTION_DOWN,
                    0, key.centerX(), key.centerY(), t);
            controller.onTouchEvent(shiftedRuLayout, editor, YandexT9InputController.ACTION_UP,
                    0, key.centerX(), key.centerY(), t + 30L);
            t += 70L;
        }
        assertEquals("Привет как ДЕЛА", editor.getFullText());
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

        YandexT9InputController controller = new YandexT9InputController(
                engine, neuro, settings, ui, LONG_PRESS_MS, TOUCH_SLOP_PX);
        controller.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "org.telegram.messenger"),
                false);

        controller.setCachedGestureLayoutForTest(ruLayout);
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

        assertTrue(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, keyP.centerX() + 2f, keyP.centerY(), 1045L));
        assertNull("cachedGestureLayout must clear after final ACTION_UP",
                controller.getCachedGestureLayout());

        // ACTION_CANCEL must also clear cachedGestureLayout.
        controller.setCachedGestureLayoutForTest(ruLayout);
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, keyP.centerX(), keyP.centerY(), 2000L);
        assertSame(ruLayout, controller.getCachedGestureLayout());
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_CANCEL,
                0, keyP.centerX(), keyP.centerY(), 2020L);
        assertNull(controller.getCachedGestureLayout());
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
        assertNotNull(keyP);
        assertNotNull(keyR);

        YandexT9InputController controller = new YandexT9InputController(
                engine, neuro, settings, ui, LONG_PRESS_MS, TOUCH_SLOP_PX);
        controller.onInputViewStarted(
                new YandexT9InputController.EditorFieldInfo(
                        YandexT9InputController.TYPE_CLASS_TEXT, "org.telegram.messenger"),
                false);

        assertFalse(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, keyP.centerX(), keyP.centerY(), 1000L));
        assertTrue(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_POINTER_DOWN,
                1, keyR.centerX(), keyR.centerY(), 1035L));

        assertEquals("armSecondaryPointer must NOT overwrite gestureDownTimeMs",
                1000L, controller.getLastDownTimeMs());
        assertEquals("Synthetic cancel must carry original gestureDownTimeMs",
                1000L, ui.lastSyntheticCancelDownTimeMs);

        assertTrue(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_POINTER_UP,
                1, keyR.centerX(), keyR.centerY(), 1065L));
        assertTrue(controller.onTouchEvent(
                ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, keyP.centerX(), keyP.centerY(), 1100L));
        assertEquals("пр", editor.getFullText());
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

        YandexT9InputController controller = new YandexT9InputController(
                engine, neuro, settings, ui, LONG_PRESS_MS, TOUCH_SLOP_PX);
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
        for (String ch : new String[] {"П", "Р", "И", "В", "К", "Т"}) {
            GboardKeyLayoutInspector.KeyInfo key = findKeyByText(shiftedRuLayout, ch);
            assertNotNull(key);
            controller.onTouchEvent(shiftedRuLayout, editor, YandexT9InputController.ACTION_DOWN,
                    0, key.centerX(), key.centerY(), t);
            controller.onTouchEvent(shiftedRuLayout, editor, YandexT9InputController.ACTION_UP,
                    0, key.centerX(), key.centerY(), t + 30L);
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
            GboardKeyLayoutInspector.KeyInfo key = findKeyByText(ruLayout, ch);
            assertNotNull(key);
            controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                    0, key.centerX(), key.centerY(), t);
            controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                    0, key.centerX(), key.centerY(), t + 30L);
            t += 70L;
        }
        assertEquals("Привет руд", editor.getFullText());
        int deletesBeforeVerbatim = editor.deleteCount;
        controller.onCandidateClicked(0, "руд", editor);
        assertEquals("Привет руд ", editor.getFullText());
        assertEquals("Verbatim tap must not delete/re-insert existing text",
                deletesBeforeVerbatim, editor.deleteCount);

        // 4. Space autocorrect -> Backspace undo -> Space non-autocorrect (all zero duplication!).
        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Collections.singletonList(
                        new YandexT9ProtoModels.SuggestionItem("мир", 0, "", null)),
                true, Collections.<String>emptyList(), false);
        for (String ch : new String[] {"м", "и", "т"}) {
            GboardKeyLayoutInspector.KeyInfo key = findKeyByText(ruLayout, ch);
            assertNotNull(key);
            controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                    0, key.centerX(), key.centerY(), t);
            controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                    0, key.centerX(), key.centerY(), t + 30L);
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
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, spaceKey.centerX(), spaceKey.centerY(), t + 30L);
        t += 80L;
        assertEquals("Привет руд мир ", editor.getFullText());

        // Undo autocorrect via Backspace
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, bsKey.centerX(), bsKey.centerY(), t);
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, bsKey.centerX(), bsKey.centerY(), t + 30L);
        t += 80L;
        assertEquals("Привет руд мит", editor.getFullText());
        assertEquals("мит", controller.getComposingWord());
        assertEquals("мит", ui.lastVerbatimTyped);

        // Normal composing backspace deletes 1 char cleanly
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, bsKey.centerX(), bsKey.centerY(), t);
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, bsKey.centerX(), bsKey.centerY(), t + 30L);
        t += 80L;
        assertEquals("Привет руд ми", editor.getFullText());
        assertEquals("ми", controller.getComposingWord());

        // Non-autocorrect Space appends ONLY space (never duplicates "ми")
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, spaceKey.centerX(), spaceKey.centerY(), t);
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, spaceKey.centerX(), spaceKey.centerY(), t + 30L);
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

        // Swipe "дела" then immediately tap letter 'к' -> "привет дела к" (zero duplication)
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

        controller.onTouchEvent(ruLayout, swipeEditor, YandexT9InputController.ACTION_DOWN,
                0, kK.centerX(), kK.centerY(), t);
        controller.onTouchEvent(ruLayout, swipeEditor, YandexT9InputController.ACTION_UP,
                0, kK.centerX(), kK.centerY(), t + 30L);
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

        YandexT9InputController controller = new YandexT9InputController(
                engine, neuro, settings, ui, LONG_PRESS_MS, TOUCH_SLOP_PX);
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
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, kP.centerX(), kP.centerY(), 1000L);
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, kP.centerX(), kP.centerY(), 1030L);

        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Collections.singletonList(
                        new YandexT9ProtoModels.SuggestionItem("как", 0, "", null)),
                false, Collections.<String>emptyList(), false);
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, spaceKey.centerX(), spaceKey.centerY(), 1100L);
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, spaceKey.centerX(), spaceKey.centerY(), 1130L);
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
        controller.onTouchEvent(ruLayout, hdrEditor, YandexT9InputController.ACTION_DOWN,
                0, kP.centerX(), kP.centerY(), 3000L);
        controller.onTouchEvent(ruLayout, hdrEditor, YandexT9InputController.ACTION_UP,
                0, kP.centerX(), kP.centerY(), 3030L);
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

        YandexT9InputController controller = new YandexT9InputController(
                engine, neuro, settings, ui, LONG_PRESS_MS, TOUCH_SLOP_PX);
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
            GboardKeyLayoutInspector.KeyInfo key = findKeyByText(ruLayout, ch);
            assertNotNull(key);
            controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                    0, key.centerX(), key.centerY(), t);
            controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                    0, key.centerX(), key.centerY(), t + 30L);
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

        YandexT9InputController controller = new YandexT9InputController(
                engine, neuro, settings, ui, LONG_PRESS_MS, TOUCH_SLOP_PX);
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
        for (String ch : new String[] {"П", "Р", "И"}) {
            GboardKeyLayoutInspector.KeyInfo key = findKeyByText(shiftedRuLayout, ch);
            assertNotNull(key);
            controller.onTouchEvent(shiftedRuLayout, editor, YandexT9InputController.ACTION_DOWN,
                    0, key.centerX(), key.centerY(), t);
            controller.onTouchEvent(shiftedRuLayout, editor, YandexT9InputController.ACTION_UP,
                    0, key.centerX(), key.centerY(), t + 30L);
            t += 70L;
        }
        assertEquals("Fast double-tap from Auto-Shift must stay single-shot, not CapsLock",
                "При", editor.getFullText());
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
        assertEquals("п", rollEditor.getFullText());
        assertEquals("", controller.getComposingWord());
        assertTrue(ui.barHidden);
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

        YandexT9InputController controller = new YandexT9InputController(
                engine, neuro, settings, ui, LONG_PRESS_MS, TOUCH_SLOP_PX);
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
        assertTrue("Vertical Spacebar slip must still complete Space commit, not trackpad",
                controller.onTouchEvent(shiftedRuLayout, editor, YandexT9InputController.ACTION_UP,
                        0, spaceKey.centerX() + 18f, spaceKey.centerY() + 45f, 1280L));
        assertEquals("Привет ", editor.getFullText());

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
        // Bijective 26-letter RU <-> EN remapping with exact case preservation
        assertEquals("Hello", YandexT9Engine.remapCrossLayout("Руддщ", "ru", "en"));
        assertEquals("HELLO", YandexT9Engine.remapCrossLayout("РУДДЩ", "ru", "en"));
        assertEquals("hello", YandexT9Engine.remapCrossLayout("руддщ", "ru", "en"));
        assertEquals("привет", YandexT9Engine.remapCrossLayout("ghbdtn", "en", "ru"));
        assertEquals("Привет", YandexT9Engine.remapCrossLayout("Ghbdtn", "en", "ru"));
        assertEquals("ПРИВЕТ", YandexT9Engine.remapCrossLayout("GHBDTN", "en", "ru"));
        assertEquals("как", YandexT9Engine.remapCrossLayout("rfr", "en", "ru"));
        assertEquals("дела", YandexT9Engine.remapCrossLayout("ltkf", "en", "ru"));

        // Non-bijective guard: ж/х/ъ/э/б/ю/ё, digits, punctuation, wrong script, unsupported locales -> null
        assertNull(YandexT9Engine.remapCrossLayout("жизнь", "ru", "en"));
        assertNull(YandexT9Engine.remapCrossLayout("ёлка", "ru", "en"));
        assertNull(YandexT9Engine.remapCrossLayout("привет!", "ru", "en"));
        assertNull(YandexT9Engine.remapCrossLayout("hello1", "en", "ru"));
        assertNull(YandexT9Engine.remapCrossLayout("hello", "ru", "en"));
        assertNull(YandexT9Engine.remapCrossLayout("привет", "en", "ru"));
        assertNull(YandexT9Engine.remapCrossLayout("hallo", "de", "en"));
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

        YandexT9InputController controller = new YandexT9InputController(
                engine, neuro, settings, ui, LONG_PRESS_MS, TOUCH_SLOP_PX);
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
            GboardKeyLayoutInspector.KeyInfo key = findKeyByText(ruLayout, ch);
            assertNotNull(key);
            controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                    0, key.centerX(), key.centerY(), t);
            controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                    0, key.centerX(), key.centerY(), t + 30L);
            t += 60L;
        }
        assertFalse("Exact match must not display a false autocorrect pill", ui.lastWillAutocorrect);
        assertEquals("дом", ui.lastVerbatimTyped);

        GboardKeyLayoutInspector.KeyInfo spaceKey = findKeyByKind(
                ruLayout, GboardKeyLayoutInspector.KeyKind.SPACE);
        assertNotNull(spaceKey);
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, spaceKey.centerX(), spaceKey.centerY(), t);
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, spaceKey.centerX(), spaceKey.centerY(), t + 30L);
        t += 80L;
        assertEquals("дом ", editor.getFullText());

        // 3. Finding #4b: case-only autocorrect ("москва" -> "Москва") MUST keep willAutocorrect=true
        //    and replace on Spacebar!
        engine.nextQueryResult = new YandexT9ProtoModels.SuggestionsResult(
                Collections.singletonList(new YandexT9ProtoModels.SuggestionItem("Москва", 0, "", null)),
                true, Collections.<String>emptyList(), false);
        for (String ch : new String[] {"м", "о", "с", "к", "в", "а"}) {
            GboardKeyLayoutInspector.KeyInfo key = findKeyByText(ruLayout, ch);
            assertNotNull(key);
            controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                    0, key.centerX(), key.centerY(), t);
            controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                    0, key.centerX(), key.centerY(), t + 30L);
            t += 60L;
        }
        assertTrue("Case-only autocorrect must keep willAutocorrect=true", ui.lastWillAutocorrect);
        assertEquals("москва", ui.lastVerbatimTyped);

        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_DOWN,
                0, spaceKey.centerX(), spaceKey.centerY(), t);
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, spaceKey.centerX(), spaceKey.centerY(), t + 30L);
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
        controller.onTouchEvent(ruLayout, editor, YandexT9InputController.ACTION_UP,
                0, bsKey.centerX(), bsKey.centerY(), t + 30L);
        assertTrue("Fallback Backspace must hide stale next-word bar immediately", ui.barHidden);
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

    private static final class FakeEngine implements YandexT9InputController.EnginePort {
        private final Set<String> loadedLocales = new HashSet<>();
        YandexT9ProtoModels.SuggestionsResult nextQueryResult =
                YandexT9ProtoModels.SuggestionsResult.empty();
        int layoutUpdateCount;
        int queryCount;
        boolean lastQueryWasSwipe;
        int lastQueryPointCount;
        int lastCapMode;
        boolean lastAutocorrectEnabled = true;
        String lastAcceptedRecord = "";
        String lastAcceptedLocale = "";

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
                String packageName, boolean isSwipe,
                int capitalizationMode, boolean autocorrectEnabled) {
            queryCount++;
            lastQueryWasSwipe = isSwipe;
            lastQueryPointCount = points != null ? points.size() : 0;
            lastCapMode = capitalizationMode;
            lastAutocorrectEnabled = autocorrectEnabled;
            return nextQueryResult;
        }

        @Override
        public void recordAcceptedWord(String locale, String typedWord, String acceptedWord,
                String prevWord, boolean isSwipe) {
            lastAcceptedLocale = locale != null ? locale : "";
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
        long lastSyntheticCancelDownTimeMs;
        int swipeTrailUpdateCount;
        int swipeTrailClearCount;
        boolean setupBannerShown;
        boolean barHidden;
        boolean lastWillAutocorrect;
        String lastVerbatimTyped = "";
        String lastNeuroOriginal;
        String lastNeuroCorrected;
        List<YandexT9ProtoModels.SuggestionItem> lastSuggestions = Collections.emptyList();

        @Override
        public void showCandidates(List<YandexT9ProtoModels.SuggestionItem> suggestions,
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
        public void dispatchSyntheticCancel(long gestureDownTimeMs) {
            syntheticCancelCount++;
            lastSyntheticCancelDownTimeMs = gestureDownTimeMs;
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
