package dev.jason.gboardpatches.extension.yandext9.engine;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.TimeUnit;

import dev.jason.gboardpatches.extension.yandext9.assets.YandexT9AssetCatalog;
import dev.jason.gboardpatches.extension.yandext9.assets.YandexT9AssetManager;
import dev.jason.gboardpatches.extension.yandext9.diagnostics.YandexT9Diagnostics;
import dev.jason.gboardpatches.extension.yandext9.proto.YandexProtoWire;
import ru.yandex.androidkeyboard.llama.CompletionResult;
import ru.yandex.androidkeyboard.llama.NativeBridge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class YandexT9EngineSessionTest {

    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    @Before
    public void resetDiagnostics() {
        YandexT9Diagnostics.resetForTests();
    }

    @Test
    public void buildsBilingualRuEnMultiAutoccSessionsCachesProximityAndPropagatesAutocorrect()
            throws Exception {
        TestFixture fixture = createFixture(true, true, true);
        FakeNativeOps fakeOps = fixture.ops;
        YandexT9Engine engine = fixture.engine;

        assertTrue(engine.ensureLoadedForLocale("ru_RU"));
        assertEquals(1, fakeOps.loadLibraryCalls);
        assertEquals(1, fakeOps.multiAutoccInitCalls);
        assertEquals(Arrays.asList("ru", "en"), fakeOps.openedLanguages);

        // Create proximity info and verify cache hit vs replacement cleanup
        List<YandexT9ProtoModels.KeyRect> keysV1 = Arrays.asList(
                new YandexT9ProtoModels.KeyRect(0, 0, 100, 120, 'п', null),
                new YandexT9ProtoModels.KeyRect(100, 0, 100, 120, 'р', null)
        );
        engine.updateKeyboardLayout("ru", "ru_std", 1080, 600, 100, 120, keysV1);
        engine.updateKeyboardLayout("ru", "ru_std", 1080, 600, 100, 120, keysV1);
        assertEquals(1, fakeOps.createdProximityHandles.size());
        assertEquals(0, fakeOps.releasedProximityHandles.size());

        List<YandexT9ProtoModels.KeyRect> keysV2 = Arrays.asList(
                new YandexT9ProtoModels.KeyRect(0, 0, 120, 130, 'п', null),
                new YandexT9ProtoModels.KeyRect(120, 0, 120, 130, 'р', null)
        );
        engine.updateKeyboardLayout("ru", "ru_std", 1440, 700, 120, 130, keysV2);
        assertEquals(2, fakeOps.createdProximityHandles.size());
        assertEquals(
                Collections.singletonList(fakeOps.createdProximityHandles.get(0)),
                fakeOps.releasedProximityHandles
        );

        // Query suggestions: primary query must isolate ONLY active ru DT_MAIN session (never leak en!)
        fakeOps.nextSuggestionsResponse = YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(new YandexT9ProtoModels.SuggestionItem(
                                "привет", 1, "main", Collections.singletonList("привета"))),
                        true,
                        Collections.singletonList("👋"),
                        false
                )
        );

        List<YandexT9ProtoModels.TouchPoint> points = Arrays.asList(
                new YandexT9ProtoModels.TouchPoint(50, 60, 0, 0),
                new YandexT9ProtoModels.TouchPoint(150, 60, 40, 0)
        );
        YandexT9ProtoModels.SuggestionsResult result = engine.querySuggestions(
                "ru", "прив", points, Collections.singletonList("всем"),
                false, "всем прив", "org.telegram.messenger", false
        );

        assertTrue(result.willAutocorrect);
        assertEquals(1, result.suggestions.size());
        assertEquals("привет", result.suggestions.get(0).text);
        assertEquals(Collections.singletonList("👋"), result.emojis);

        // Decode actual wire request sent to Native.DictionaryFacilitator.getSuggestions
        List<Long> sentHandles = new ArrayList<>();
        List<Integer> sentTypes = new ArrayList<>();
        String sentInput = null;
        long sentProx = 0L;
        YandexProtoWire.Reader r = new YandexProtoWire.Reader(fakeOps.lastSuggestionsRequest);
        while (r.hasRemaining()) {
            int tag = r.readTag();
            int field = YandexProtoWire.getFieldNumber(tag);
            if (field == 1) {
                YandexProtoWire.Reader sess = r.readSubmessage();
                long h = 0L;
                int t = 0;
                while (sess.hasRemaining()) {
                    int sTag = sess.readTag();
                    int sField = YandexProtoWire.getFieldNumber(sTag);
                    if (sField == 1) {
                        h = YandexT9ProtoModels.decodeDictionaryNativeHandle(sess.readBytes());
                    } else if (sField == 2) {
                        t = sess.readEnum();
                    } else {
                        sess.skipField(sTag);
                    }
                }
                sentHandles.add(h);
                sentTypes.add(t);
            } else if (field == 3) {
                sentProx = YandexT9ProtoModels.decodeProximityInfo(r.readBytes());
            } else if (field == 5) {
                sentInput = r.readString();
            } else {
                r.skipField(tag);
            }
        }

        assertEquals(1, sentHandles.size());
        assertEquals(
                Collections.singletonList(YandexT9ProtoModels.DT_MAIN),
                sentTypes
        );
        assertEquals(fakeOps.createdProximityHandles.get(1).longValue(), sentProx);
        assertEquals("прив", sentInput);

        // Next-word query ("") must also query ONLY active dictionary session (zero RU/EN pollution!)
        int queriesBeforeNextWord = fakeOps.suggestionsCalls;
        engine.querySuggestions(
                "ru", "", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.singletonList("привет"), false, "привет ",
                "org.telegram.messenger", false
        );
        assertEquals(queriesBeforeNextWord + 1, fakeOps.suggestionsCalls);
        assertEquals(1, countSessionHandles(fakeOps.lastSuggestionsRequest));

        // Record accepted word: failed empty-byte TResult{Success=false} must keep dirty=true for retry
        engine.recordAcceptedWord("ru", "прив", "привет", "всем", false);
        assertEquals(1, fakeOps.personalPatchCalls);
        fakeOps.savePersonalReturnsSuccess = false;
        engine.savePersonalDictionariesAsync();
        assertEquals(1, fakeOps.savePersonalCalls);
        // Retry with Success=true must execute again and then clear dirty flag
        fakeOps.savePersonalReturnsSuccess = true;
        engine.savePersonalDictionariesAsync();
        assertEquals(2, fakeOps.savePersonalCalls);
        engine.savePersonalDictionariesAsync();
        assertEquals(2, fakeOps.savePersonalCalls);

        // Release frees all native handles
        engine.release();
        assertEquals(2, fakeOps.releasedProximityHandles.size());
        assertEquals(2, fakeOps.closedDictionaryHandles.size());
    }

    @Test
    public void boundsSwipePointsTo600AndSurvivesNativeThrowablesWithoutThrowing() throws Exception {
        TestFixture fixture = createFixture(true, false, false);
        FakeNativeOps fakeOps = fixture.ops;
        YandexT9Engine engine = fixture.engine;

        assertTrue(engine.ensureLoadedForLocale("ru"));
        assertEquals(Collections.singletonList("ru"), fakeOps.openedLanguages);

        List<YandexT9ProtoModels.TouchPoint> hugeSwipe = new ArrayList<>();
        for (int i = 0; i < 900; i++) {
            hugeSwipe.add(new YandexT9ProtoModels.TouchPoint(i, i / 2, i * 2, 0));
        }
        fakeOps.nextSuggestionsResponse = YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(new YandexT9ProtoModels.SuggestionItem(
                                "свайп", 1, "", null)),
                        false, null, false
                )
        );
        YandexT9ProtoModels.SuggestionsResult swipeRes = engine.querySuggestions(
                "ru", "ignored_when_swipe", hugeSwipe, Collections.<String>emptyList(),
                true, "", "com.example.chat", true
        );
        assertEquals("свайп", swipeRes.suggestions.get(0).text);

        int pointCount = 0;
        String sentInput = "";
        YandexProtoWire.Reader r = new YandexProtoWire.Reader(fakeOps.lastSuggestionsRequest);
        while (r.hasRemaining()) {
            int tag = r.readTag();
            int field = YandexProtoWire.getFieldNumber(tag);
            if (field == 4) {
                r.skipField(tag);
                pointCount++;
            } else if (field == 5) {
                sentInput = r.readString();
            } else {
                r.skipField(tag);
            }
        }
        assertEquals(600, pointCount);
        assertEquals("", sentInput);

        // Native crash must be caught cleanly and return empty result
        fakeOps.throwOnSuggestions = true;
        YandexT9ProtoModels.SuggestionsResult fallback = engine.querySuggestions(
                "ru", "тест", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "", false
        );
        assertTrue(fallback.suggestions.isEmpty());
        assertFalse(fallback.willAutocorrect);

        // Missing language must degrade cleanly
        assertFalse(engine.ensureLoadedForLocale("fr"));
    }

    @Test
    public void encodesProductionDictionaryOpenParamsAndRejectsEmptyDictFile() throws Exception {
        TestFixture fixture = createFixture(true, false, false);
        FakeNativeOps fakeOps = fixture.ops;
        YandexT9Engine engine = fixture.engine;

        assertTrue(engine.ensureLoadedForLocale("ru"));
        assertEquals(1, fakeOps.openParamPayloads.size());

        YandexProtoWire.Reader r = new YandexProtoWire.Reader(fakeOps.openParamPayloads.get(0));
        long dictSize = 0L;
        boolean sawField4 = false;
        boolean sawField6 = false;
        boolean sawField34 = false;
        float tapModelEffect = 0f;
        float persEffect = 0f;
        float maxRelGap = 0f;
        int minPredLen = 0;
        float maxDist = 0f;
        boolean disableMainBlacklist = false;
        float maxRelSwipeGap = 0f;

        while (r.hasRemaining()) {
            int tag = r.readTag();
            switch (YandexProtoWire.getFieldNumber(tag)) {
                case 3:
                    dictSize = r.readInt64();
                    break;
                case 4:
                    sawField4 = true;
                    r.readBool();
                    break;
                case 6:
                    sawField6 = true;
                    r.readInt32();
                    break;
                case 10:
                    tapModelEffect = r.readFloat();
                    break;
                case 11:
                    persEffect = r.readFloat();
                    break;
                case 14:
                    maxRelGap = r.readFloat();
                    break;
                case 15:
                    minPredLen = r.readUInt32();
                    break;
                case 16:
                    maxDist = r.readFloat();
                    break;
                case 18:
                    disableMainBlacklist = r.readBool();
                    break;
                case 31:
                    maxRelSwipeGap = r.readFloat();
                    break;
                case 34:
                    sawField34 = true;
                    r.readUInt32();
                    break;
                default:
                    r.skipField(tag);
                    break;
            }
        }

        assertEquals(4L, dictSize);
        assertFalse("Main dict must not be marked updatable", sawField4);
        assertFalse("Main dict autocorrectType must stay C++ default 0", sawField6);
        assertFalse("Main dict tapModelPredictFlags must stay 0", sawField34);
        assertEquals(-1.0f, tapModelEffect, 1e-6f);
        assertEquals(0.05f, persEffect, 1e-6f);
        assertEquals(0.5f, maxRelGap, 1e-6f);
        assertEquals(2, minPredLen);
        assertEquals(30.0f, maxDist, 1e-6f);
        assertFalse(disableMainBlacklist);
        assertEquals(1000.0f, maxRelSwipeGap, 1e-4f);

        // Empty dictionary file must fail fast without calling native open
        File nativeDir = tempFolder.newFolder();
        File dataDir = tempFolder.newFolder();
        byte[] dummySo = "FAKE-SO".getBytes(StandardCharsets.UTF_8);
        writeFile(new File(nativeDir, "libjni_ykeyboard3.so"), dummySo);
        writeFile(new File(new File(new File(dataDir, "dicts"), "ru"), "main_ru"), new byte[0]);
        YandexT9AssetCatalog.NativeLibEntry t9Lib = new YandexT9AssetCatalog.NativeLibEntry(
                "lib/arm64-v8a/libjni_ykeyboard3.so", "libjni_ykeyboard3.so", dummySo.length, ""
        );
        Map<String, YandexT9AssetCatalog.LanguagePack> langs = new LinkedHashMap<>();
        langs.put("ru", new YandexT9AssetCatalog.LanguagePack(
                "ru",
                new YandexT9AssetCatalog.AssetFileEntry("", "", 0L, 0L, "main_ru", true),
                null
        ));
        YandexT9AssetCatalog emptySizeCatalog = new YandexT9AssetCatalog(
                1,
                new YandexT9AssetCatalog.ApkSource("v9", "", 0L, ""),
                Collections.singletonList(t9Lib),
                Collections.<YandexT9AssetCatalog.NativeLibEntry>emptyList(),
                Collections.<String, YandexT9AssetCatalog.AssetFileEntry>emptyMap(),
                langs
        );
        YandexT9AssetManager emptyAssets = new YandexT9AssetManager(nativeDir, dataDir, emptySizeCatalog);
        FakeNativeOps emptyOps = new FakeNativeOps();
        YandexT9Engine emptyEngine = new YandexT9Engine(emptyAssets, emptyOps, new DirectExecutorService());
        assertFalse(emptyEngine.ensureLoadedForLocale("ru"));
        assertEquals(0, emptyOps.openParamPayloads.size());

        // Native handle=0 open failure must return false and record error in diagnostics
        TestFixture zeroFixture = createFixture(true, false, false);
        zeroFixture.ops.returnZeroDictHandle = true;
        assertFalse(zeroFixture.engine.ensureLoadedForLocale("ru"));
        String diagAfterZero = YandexT9Diagnostics.formatSummary();
        assertTrue(diagAfterZero.contains("ru(handle=0 bytes=4"));
        assertTrue(diagAfterZero.contains("lastErr=ru:"));
    }

    @Test
    public void encodesOptionsArrayAndReversePrevWordsInfoWithTrailingBosSentinel() throws Exception {
        TestFixture fixture = createFixture(true, false, false);
        FakeNativeOps fakeOps = fixture.ops;
        YandexT9Engine engine = fixture.engine;

        assertTrue(engine.ensureLoadedForLocale("ru"));

        // 1) Tap query with capMode=2, autocorrectEnabled=false, 3 prevWords + startOfSentence=true
        engine.querySuggestions(
                "ru",
                "ПРИВЕТ",
                Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Arrays.asList("I", "want", "to"),
                true,
                "I want to ",
                "org.telegram.messenger",
                false,
                2,
                false
        );

        List<Integer> opts = new ArrayList<>();
        List<String> prevWords = new ArrayList<>();
        List<Boolean> prevBos = new ArrayList<>();
        YandexProtoWire.Reader r = new YandexProtoWire.Reader(fakeOps.lastSuggestionsRequest);
        while (r.hasRemaining()) {
            int tag = r.readTag();
            int field = YandexProtoWire.getFieldNumber(tag);
            if (field == 6) {
                YandexProtoWire.Reader sub = r.readSubmessage();
                String word = "";
                boolean bos = false;
                while (sub.hasRemaining()) {
                    int sTag = sub.readTag();
                    int sField = YandexProtoWire.getFieldNumber(sTag);
                    if (sField == 1) {
                        word = sub.readString();
                    } else if (sField == 2) {
                        bos = sub.readBool();
                    } else {
                        sub.skipField(sTag);
                    }
                }
                prevWords.add(word);
                prevBos.add(bos);
            } else if (field == 7) {
                r.readPackedInt32(opts);
            } else {
                r.skipField(tag);
            }
        }

        assertEquals(20, opts.size());
        assertEquals(0, opts.get(0).intValue());
        assertEquals(1, opts.get(1).intValue());
        assertEquals(2, opts.get(4).intValue());
        assertEquals(1, opts.get(5).intValue());
        assertEquals(1, opts.get(8).intValue());
        assertEquals(1, opts.get(9).intValue());
        assertEquals(0, opts.get(11).intValue());

        // Newest-first order + trailing ("", true) BOS sentinel
        assertEquals(Arrays.asList("to", "want", "I", ""), prevWords);
        assertEquals(Arrays.asList(false, false, false, true), prevBos);

        // 2) Swipe query sets [0]=1, [1]=1, [4]=1, [5]=0, [8]=1, [9]=1, [11]=1
        engine.querySuggestions(
                "ru",
                "",
                Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(),
                true,
                "",
                "org.telegram.messenger",
                true,
                1,
                true
        );
        List<Integer> swipeOpts = new ArrayList<>();
        List<String> emptyBosWords = new ArrayList<>();
        List<Boolean> emptyBosFlags = new ArrayList<>();
        YandexProtoWire.Reader sr = new YandexProtoWire.Reader(fakeOps.lastSuggestionsRequest);
        while (sr.hasRemaining()) {
            int tag = sr.readTag();
            int field = YandexProtoWire.getFieldNumber(tag);
            if (field == 6) {
                YandexProtoWire.Reader sub = sr.readSubmessage();
                String word = "";
                boolean bos = false;
                while (sub.hasRemaining()) {
                    int sTag = sub.readTag();
                    int sField = YandexProtoWire.getFieldNumber(sTag);
                    if (sField == 1) {
                        word = sub.readString();
                    } else if (sField == 2) {
                        bos = sub.readBool();
                    } else {
                        sub.skipField(sTag);
                    }
                }
                emptyBosWords.add(word);
                emptyBosFlags.add(bos);
            } else if (field == 7) {
                sr.readPackedInt32(swipeOpts);
            } else {
                sr.skipField(tag);
            }
        }
        assertEquals(20, swipeOpts.size());
        assertEquals(1, swipeOpts.get(0).intValue());
        assertEquals(1, swipeOpts.get(1).intValue());
        assertEquals(1, swipeOpts.get(4).intValue());
        assertEquals(0, swipeOpts.get(5).intValue());
        assertEquals(1, swipeOpts.get(8).intValue());
        assertEquals(1, swipeOpts.get(9).intValue());
        assertEquals(1, swipeOpts.get(11).intValue());
        assertEquals(Collections.singletonList(""), emptyBosWords);
        assertEquals(Collections.singletonList(true), emptyBosFlags);
    }

    @Test
    public void runSelfTestExecutesAllCasesAndCleansUpTemporaryProximityHandles() throws Exception {
        TestFixture fixture = createFixture(true, true, true);
        FakeNativeOps fakeOps = fixture.ops;
        YandexT9Engine engine = fixture.engine;

        // Pre-populate a live proximity handle to verify runSelfTest does NOT release or clobber it
        List<YandexT9ProtoModels.KeyRect> liveKeys = Collections.singletonList(
                new YandexT9ProtoModels.KeyRect(0, 0, 100, 120, 'п', null));
        engine.updateKeyboardLayout("ru", "live_ru", 1080, 600, 100, 120, liveKeys);
        long liveHandle = fakeOps.createdProximityHandles.get(0);

        fakeOps.nextSuggestionsResponse = YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(new YandexT9ProtoModels.SuggestionItem(
                                "привет", 1, "main", null)),
                        true, null, false
                )
        );

        String report = engine.runSelfTest();
        assertTrue(report.contains("Self-Test"));
        assertTrue(report.contains("NativeLoad: OK"));
        assertTrue(report.contains("1. RU typo (привкт): OK"));
        assertTrue(report.contains("2. RU->EN cross-layout (руддщ): OK"));
        assertTrue(report.contains("3. EN typo (helo): OK"));
        assertTrue(report.contains("4. EN->RU cross-layout (ghbdtn): OK"));
        assertTrue(report.contains("5. RU swipe (привет): OK"));
        assertTrue(report.contains("привет"));
        assertTrue(report.contains("ac=true"));

        // Self-test created 4 temp proximity handles (ru, en, ru->en, en->ru) and released ALL 4,
        // never releasing or clobbering the live handle.
        assertEquals(5, fakeOps.createdProximityHandles.size());
        assertEquals(4, fakeOps.releasedProximityHandles.size());
        assertFalse(fakeOps.releasedProximityHandles.contains(liveHandle));
    }

    @Test
    public void crossLayoutFallbackPromotesWrongLayoutWordsRespectsPrefixGuardAndReleasesCompanionProximity()
            throws Exception {
        TestFixture fixture = createFixture(true, true, true);
        FakeNativeOps fakeOps = fixture.ops;
        YandexT9Engine engine = fixture.engine;

        assertTrue(engine.ensureLoadedForLocale("ru"));
        List<YandexT9ProtoModels.KeyRect> ruKeys = YandexT9Engine.buildSyntheticRussianKeys();
        List<YandexT9ProtoModels.KeyRect> enKeys = YandexT9Engine.buildSyntheticEnglishKeys();
        engine.updateKeyboardLayout("ru", "ru_std", 1080, 720, 90, 140, ruKeys);
        engine.updateKeyboardLayout("en", "en_std", 1080, 720, 108, 140, enKeys);
        assertEquals("Companion proximity must be created lazily, not eagerly",
                2, fakeOps.createdProximityHandles.size());

        // Route native responses by (locale + ":" + input.toLowerCase())
        fakeOps.routedResponses.put("ru:руддщ", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Arrays.asList(
                                new YandexT9ProtoModels.SuggestionItem("Пуджа", 1, "main", null),
                                new YandexT9ProtoModels.SuggestionItem("Нужды", 1, "main", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("en:hello", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Arrays.asList(
                                new YandexT9ProtoModels.SuggestionItem("hello", 1, "main", null),
                                new YandexT9ProtoModels.SuggestionItem("hello's", 1, "main", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("en:helloo", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("hello", 1, "main", null)),
                        true, null, false)));
        fakeOps.routedResponses.put("en:ghbdtn", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("gbs", 1, "main", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("ru:привет", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Arrays.asList(
                                new YandexT9ProtoModels.SuggestionItem("привет", 1, "main", null),
                                new YandexT9ProtoModels.SuggestionItem("приветик", 1, "main", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("ru:приветт", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("привет", 1, "main", null)),
                        true, null, false)));
        fakeOps.routedResponses.put("ru:сфе", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("сфера", 1, "main", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("en:cat", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("cat", 1, "main", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("ru:привкт", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("Привет", 1, "main", null)),
                        true, null, false)));
        fakeOps.routedResponses.put("ru:руддш", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("пуджа", 1, "main", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("en:helli", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("hello", 1, "main", null)),
                        true, null, false)));

        // 1. "Руддщ" on RU -> promotes case-preserved "Hello" with willAutocorrect=true
        YandexT9ProtoModels.SuggestionsResult ruToEn = engine.querySuggestions(
                "ru", "Руддщ", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), true, "", "org.telegram.messenger", false);
        assertTrue(ruToEn.willAutocorrect);
        assertEquals("Hello", ruToEn.suggestions.get(0).text);
        assertEquals(3, fakeOps.createdProximityHandles.size());
        assertEquals(1, countSessionHandles(fakeOps.lastSuggestionsRequest));

        // 2. "ghbdtn" on EN -> promotes "привет" with willAutocorrect=true
        YandexT9ProtoModels.SuggestionsResult enToRu = engine.querySuggestions(
                "en", "ghbdtn", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertTrue(enToRu.willAutocorrect);
        assertEquals("привет", enToRu.suggestions.get(0).text);
        assertEquals(4, fakeOps.createdProximityHandles.size());

        // 3. Prefix guard: "сфе" matches Russian prefix "сфера" -> NEVER jumps to English "cat"!
        int callsBeforePrefix = fakeOps.suggestionsCalls;
        YandexT9ProtoModels.SuggestionsResult prefixRes = engine.querySuggestions(
                "ru", "сфе", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertEquals("сфера", prefixRes.suggestions.get(0).text);
        assertEquals("Valid primary prefix must not query companion dict",
                callsBeforePrefix + 1, fakeOps.suggestionsCalls);

        // 4. Same-language typo "Привкт" stays Russian "Привет"
        YandexT9ProtoModels.SuggestionsResult typoRes = engine.querySuggestions(
                "ru", "Привкт", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), true, "", "org.telegram.messenger", false);
        assertTrue(typoRes.willAutocorrect);
        assertEquals("Привет", typoRes.suggestions.get(0).text);

        // 5. Wrong-layout typo "Руддш" (remapped "Helli" -> EN autocorrect "Hello")
        YandexT9ProtoModels.SuggestionsResult wrongLayoutTypo = engine.querySuggestions(
                "ru", "Руддш", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), true, "", "org.telegram.messenger", false);
        assertTrue(wrongLayoutTypo.willAutocorrect);
        assertEquals("Hello", wrongLayoutTypo.suggestions.get(0).text);

        // 6. Release frees ALL 4 proximity handles (2 primary + 2 companion) -> zero leaks!
        engine.release();
        assertEquals(4, fakeOps.releasedProximityHandles.size());
    }

    @Test
    public void crossLayoutRejectsEchoedOovGibberishShortWordsAndStrongPrimaryMatches()
            throws Exception {
        TestFixture fixture = createFixture(true, true, true);
        FakeNativeOps fakeOps = fixture.ops;
        YandexT9Engine engine = fixture.engine;

        assertTrue(engine.ensureLoadedForLocale("ru"));
        List<YandexT9ProtoModels.KeyRect> ruKeys = YandexT9Engine.buildSyntheticRussianKeys();
        List<YandexT9ProtoModels.KeyRect> enKeys = YandexT9Engine.buildSyntheticEnglishKeys();
        engine.updateKeyboardLayout("ru", "ru_std", 1080, 720, 90, 140, ruKeys);
        engine.updateKeyboardLayout("en", "en_std", 1080, 720, 108, 140, enKeys);

        // Pure plausibility sanity checks
        assertFalse(YandexT9Engine.isPlausibleTargetWord("gjcktlybt", "en"));
        assertFalse(YandexT9Engine.isPlausibleTargetWord("ghbdtnbrb", "en"));
        assertFalse(YandexT9Engine.isPlausibleTargetWord("kjk", "en"));
        assertTrue(YandexT9Engine.isPlausibleTargetWord("hello", "en"));
        assertTrue(YandexT9Engine.isPlausibleTargetWord("thanks", "en"));
        assertTrue(YandexT9Engine.isPlausibleTargetWord("привет", "ru"));

        // 1. Real video bug repro ("последние" -> must NEVER become "gjcktlybt"!):
        //    (a) Primary returns morphological lemma "последний" -> Layer 1 blocks companion query!
        fakeOps.routedResponses.put("ru:последние", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("последний", 1, "main", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("en:gjcktlybt", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("gjcktlybt", 0, "", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("en:gjcktlybtt", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("gjcktlybtt", 0, "", null)),
                        false, null, false)));
        int callsBefore = fakeOps.suggestionsCalls;
        YandexT9ProtoModels.SuggestionsResult poslednieRes = engine.querySuggestions(
                "ru", "последние", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertEquals("Strong Russian morphological match must not invoke companion query",
                callsBefore + 1, fakeOps.suggestionsCalls);
        assertEquals("последний", poslednieRes.suggestions.get(0).text);
        assertFalse(poslednieRes.willAutocorrect);

        //    (b) Even when primary returns NO match at all, echoed OOV "gjcktlybt" MUST be rejected!
        fakeOps.routedResponses.put("ru:последние", YandexT9ProtoModels.encodeGetSuggestionsResult(
                YandexT9ProtoModels.SuggestionsResult.empty()));
        YandexT9ProtoModels.SuggestionsResult emptyPrimaryPoslednie = engine.querySuggestions(
                "ru", "последние", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertTrue("Echoed OOV 'gjcktlybt' must never be promoted or shown",
                emptyPrimaryPoslednie.suggestions.isEmpty());
        assertFalse(emptyPrimaryPoslednie.willAutocorrect);

        // 2. Vowel-containing Russian slang ("ваще" -> "dfot"):
        //    Companion echoes "dfot", probe "dfott" returns "foot" (NOT "dfot") -> REJECTED!
        fakeOps.routedResponses.put("ru:ваще", YandexT9ProtoModels.encodeGetSuggestionsResult(
                YandexT9ProtoModels.SuggestionsResult.empty()));
        fakeOps.routedResponses.put("en:dfot", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("dfot", 0, "", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("en:dfott", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("foot", 1, "main", null)),
                        true, null, false)));
        YandexT9ProtoModels.SuggestionsResult vascheRes = engine.querySuggestions(
                "ru", "ваще", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertTrue("OOV echo 'dfot' must fail duplicate-char probe and never replace 'ваще'",
                vascheRes.suggestions.isEmpty());
        assertFalse(vascheRes.willAutocorrect);

        // 3. Loose companion fuzzy guess with mismatched first char ("фигня" -> "abuys" -> "buys") rejected!
        fakeOps.routedResponses.put("ru:фигня", YandexT9ProtoModels.encodeGetSuggestionsResult(
                YandexT9ProtoModels.SuggestionsResult.empty()));
        fakeOps.routedResponses.put("en:abuys", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("buys", 1, "main", null)),
                        true, null, false)));
        YandexT9ProtoModels.SuggestionsResult fignyaRes = engine.querySuggestions(
                "ru", "фигня", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertFalse("Loose wrong-layout typo guess must not autocorrect normal slang",
                fignyaRes.willAutocorrect);
        assertTrue(fignyaRes.suggestions.isEmpty());

        // 4. Primary additionalForms match protects active-locale word without querying companion!
        fakeOps.routedResponses.put("ru:привета", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(new YandexT9ProtoModels.SuggestionItem(
                                "привет", 1, "main", Collections.singletonList("привета"))),
                        false, null, false)));
        int callsBeforeForm = fakeOps.suggestionsCalls;
        YandexT9ProtoModels.SuggestionsResult formRes = engine.querySuggestions(
                "ru", "привета", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertEquals(callsBeforeForm + 1, fakeOps.suggestionsCalls);
        assertEquals("привет", formRes.suggestions.get(0).text);

        // 5. Short 2-char words ("ок" -> "jr") NEVER invoke cross-layout fallback!
        fakeOps.routedResponses.put("ru:ок", YandexT9ProtoModels.encodeGetSuggestionsResult(
                YandexT9ProtoModels.SuggestionsResult.empty()));
        int callsBeforeShort = fakeOps.suggestionsCalls;
        YandexT9ProtoModels.SuggestionsResult shortRes = engine.querySuggestions(
                "ru", "ок", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertEquals("2-char inputs must never query companion dictionary",
                callsBeforeShort + 1, fakeOps.suggestionsCalls);
        assertFalse(shortRes.willAutocorrect);

        // 6. Genuine standalone wrong-layout word ("ерфтлы" -> "thanks") with no extensions
        //    confirmed via duplicate-last-char probe ("thankss" -> "thanks") STILL autocorrects!
        fakeOps.routedResponses.put("ru:ерфтлы", YandexT9ProtoModels.encodeGetSuggestionsResult(
                YandexT9ProtoModels.SuggestionsResult.empty()));
        fakeOps.routedResponses.put("en:thanks", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("thanks", 1, "main", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("en:thankss", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("thanks", 1, "main", null)),
                        true, null, false)));
        YandexT9ProtoModels.SuggestionsResult thanksRes = engine.querySuggestions(
                "ru", "ерфтлы", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertTrue("Verified real companion word must autocorrect cleanly", thanksRes.willAutocorrect);
        assertEquals("thanks", thanksRes.suggestions.get(0).text);

        // 7. Exact character-for-character match from primary never reports willAutocorrect=true!
        fakeOps.routedResponses.put("ru:привет", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("привет", 1, "main", null)),
                        true, null, false)));
        YandexT9ProtoModels.SuggestionsResult exactRes = engine.querySuggestions(
                "ru", "привет", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertFalse("Exact match must clear willAutocorrect at engine boundary", exactRes.willAutocorrect);
        assertEquals("привет", exactRes.suggestions.get(0).text);

        // 8. Primary OOV echoes (even with active-script vowels or >1 suggestions!) must NOT
        //    block genuine wrong-layout recovery:
        //    (a) EN "ghbdtn" echoing ["ghbdtn", "gbs"] -> RU "привет"
        fakeOps.routedResponses.put("en:ghbdtn", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Arrays.asList(
                                new YandexT9ProtoModels.SuggestionItem("ghbdtn", 0, "", null),
                                new YandexT9ProtoModels.SuggestionItem("gbs", 1, "main", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("en:ghbdtnn", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("ghbdtnn", 0, "", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("ru:привет", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Arrays.asList(
                                new YandexT9ProtoModels.SuggestionItem("привет", 1, "main", null),
                                new YandexT9ProtoModels.SuggestionItem("приветик", 1, "main", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("ru:приветт", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("привет", 1, "main", null)),
                        true, null, false)));
        YandexT9ProtoModels.SuggestionsResult echoedWrongLayout = engine.querySuggestions(
                "en", "ghbdtn", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertTrue("Echoed OOV ['ghbdtn','gbs'] on EN must still recover to 'привет'",
                echoedWrongLayout.willAutocorrect);
        assertEquals("привет", echoedWrongLayout.suggestions.get(0).text);

        //    (b) RU "руддщ" (contains vowel 'у'!) echoing ["руддщ"] -> EN "hello"
        fakeOps.routedResponses.put("ru:руддщ", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("руддщ", 0, "", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("ru:руддщщ", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("руддщщ", 0, "", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("en:hello", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("hello", 1, "main", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("en:helloo", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("hello", 1, "main", null)),
                        true, null, false)));
        YandexT9ProtoModels.SuggestionsResult echoedRuHello = engine.querySuggestions(
                "ru", "руддщ", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertTrue("Echoed OOV 'руддщ' (with vowel 'у') must recover to 'hello'",
                echoedRuHello.willAutocorrect);
        assertEquals("hello", echoedRuHello.suggestions.get(0).text);

        //    (c) EN "ctujlyz" (contains vowels 'u','y'!) echoing ["ctujlyz"] -> RU "сегодня"
        fakeOps.routedResponses.put("en:ctujlyz", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("ctujlyz", 0, "", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("en:ctujlyzz", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("ctujlyzz", 0, "", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("ru:сегодня", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("сегодня", 1, "main", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("ru:сегодняя", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("сегодня", 1, "main", null)),
                        true, null, false)));
        YandexT9ProtoModels.SuggestionsResult echoedEnSegodnya = engine.querySuggestions(
                "en", "ctujlyz", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertTrue("Echoed OOV 'ctujlyz' (with vowels 'u','y') must recover to 'сегодня'",
                echoedEnSegodnya.willAutocorrect);
        assertEquals("сегодня", echoedEnSegodnya.suggestions.get(0).text);

        // 9. QA P0 #2 counterexample: EN "git" (and OOV "pdf"/"hex") must NEVER autocorrect to
        //    echoed non-word Russian prefix "пше" even when companion has strict extensions
        //    ("пшеница", "пшено")!
        fakeOps.routedResponses.put("en:git", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("git", 0, "", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("en:gitt", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("git", 1, "main", null)),
                        true, null, false)));
        fakeOps.routedResponses.put("ru:пше", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Arrays.asList(
                                new YandexT9ProtoModels.SuggestionItem("пше", 0, "", null),
                                new YandexT9ProtoModels.SuggestionItem("пшеница", 1, "main", null),
                                new YandexT9ProtoModels.SuggestionItem("пшено", 1, "main", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("ru:пшее", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("пшено", 1, "main", null)),
                        true, null, false)));
        YandexT9ProtoModels.SuggestionsResult gitRes = engine.querySuggestions(
                "en", "git", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertFalse("EN 'git' must NEVER autocorrect to RU prefix 'пше'", gitRes.willAutocorrect);
        assertEquals("Active EN word 'git' confirmed via lazy primary probe must win",
                "git", gitRes.suggestions.get(0).text);

        // Even if "git" is completely OOV in EN (primary empty), unconfirmed RU prefix "пше"
        // MUST NOT be promoted or autocorrected (only non-autocorrect extensions "пшеница"/"пшено").
        fakeOps.routedResponses.put("en:git", YandexT9ProtoModels.encodeGetSuggestionsResult(
                YandexT9ProtoModels.SuggestionsResult.empty()));
        YandexT9ProtoModels.SuggestionsResult oovGitRes = engine.querySuggestions(
                "en", "git", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertFalse("OOV prefix 'пше' with strict extensions must NEVER set willAutocorrect=true",
                oovGitRes.willAutocorrect);
        assertFalse("Unconfirmed echo 'пше' must be excluded from Branch (b) candidates",
                "пше".equals(oovGitRes.suggestions.get(0).text));
        assertEquals("пшеница", oovGitRes.suggestions.get(0).text);

        engine.release();
    }

    @Test
    public void duplicateCharProbeCachePreservesBilingualHomographsAndPlausibilityExemptsMorphology()
            throws Exception {
        TestFixture fixture = createFixture(true, true, true);
        FakeNativeOps fakeOps = fixture.ops;
        YandexT9Engine engine = fixture.engine;

        assertTrue(engine.ensureLoadedForLocale("ru"));
        List<YandexT9ProtoModels.KeyRect> ruKeys = YandexT9Engine.buildSyntheticRussianKeys();
        List<YandexT9ProtoModels.KeyRect> enKeys = YandexT9Engine.buildSyntheticEnglishKeys();
        engine.updateKeyboardLayout("ru", "ru_std", 1080, 720, 90, 140, ruKeys);
        engine.updateKeyboardLayout("en", "en_std", 1080, 720, 108, 140, enKeys);

        // 1. Plausibility ceiling (< 6 for EN): real 5-consonant-cluster English words pass,
        //    6-consonant gibberish ("gjcktlybt") and 0-vowel gibberish ("ghbdtnbrb") stay rejected.
        assertTrue(YandexT9Engine.isPlausibleTargetWord("strengths", "en"));
        assertTrue(YandexT9Engine.isPlausibleTargetWord("lengths", "en"));
        assertTrue(YandexT9Engine.isPlausibleTargetWord("twelfths", "en"));
        assertTrue(YandexT9Engine.isPlausibleTargetWord("matchstick", "en"));
        assertFalse(YandexT9Engine.isPlausibleTargetWord("gjcktlybt", "en"));
        assertFalse(YandexT9Engine.isPlausibleTargetWord("ghbdtnbrb", "en"));
        assertFalse(YandexT9Engine.isPlausibleTargetWord("latchstring", "en"));

        // End-to-end: RU "ыекутперы" -> EN "strengths" promotes cleanly now that ceiling is < 6.
        assertEquals("strengths", YandexT9Engine.remapCrossLayout("ыекутперы", "ru", "en"));
        fakeOps.routedResponses.put("ru:ыекутперы", YandexT9ProtoModels.encodeGetSuggestionsResult(
                YandexT9ProtoModels.SuggestionsResult.empty()));
        fakeOps.routedResponses.put("en:strengths", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("strengths", 1, "main", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("en:strengthss", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("strengths", 1, "main", null)),
                        true, null, false)));
        YandexT9ProtoModels.SuggestionsResult strengthsRes = engine.querySuggestions(
                "ru", "ыекутперы", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertTrue("Real 5-consonant EN word 'strengths' must promote cross-layout",
                strengthsRes.willAutocorrect);
        assertEquals("strengths", strengthsRes.suggestions.get(0).text);

        // 2. Explicit dictionary morphology (!additionalForms.isEmpty()) exempts real compounds
        //    with 6-consonant clusters (e.g. "latchstring") from isPlausibleTargetWord rejection,
        //    while bare OOV "gjcktlybt" stays rejected.
        assertEquals("latchstring", YandexT9Engine.remapCrossLayout("дфесрыекштп", "ru", "en"));
        fakeOps.routedResponses.put("ru:дфесрыекштп", YandexT9ProtoModels.encodeGetSuggestionsResult(
                YandexT9ProtoModels.SuggestionsResult.empty()));
        fakeOps.routedResponses.put("en:latchstring", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(new YandexT9ProtoModels.SuggestionItem(
                                "latchstring", 1, "main",
                                Collections.singletonList("latchstrings"))),
                        false, null, false)));
        YandexT9ProtoModels.SuggestionsResult morphExact = engine.querySuggestions(
                "ru", "дфесрыекштп", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertTrue("Candidate with explicit additionalForms must be exempted in Branch (a)",
                morphExact.willAutocorrect);
        assertEquals("latchstring", morphExact.suggestions.get(0).text);

        // Branch (b) exemption: strict extension carrying explicit additionalForms survives filter.
        assertEquals("latchstrin", YandexT9Engine.remapCrossLayout("дфесрыекшт", "ru", "en"));
        fakeOps.routedResponses.put("ru:дфесрыекшт", YandexT9ProtoModels.encodeGetSuggestionsResult(
                YandexT9ProtoModels.SuggestionsResult.empty()));
        fakeOps.routedResponses.put("en:latchstrin", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Arrays.asList(
                                new YandexT9ProtoModels.SuggestionItem("latchstrin", 0, "", null),
                                new YandexT9ProtoModels.SuggestionItem("latchstrings", 1, "main",
                                        Collections.singletonList("latchstring"))),
                        false, null, false)));
        fakeOps.routedResponses.put("en:latchstrinn", YandexT9ProtoModels.encodeGetSuggestionsResult(
                YandexT9ProtoModels.SuggestionsResult.empty()));
        YandexT9ProtoModels.SuggestionsResult morphBranchB = engine.querySuggestions(
                "ru", "дфесрыекшт", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertFalse(morphBranchB.willAutocorrect);
        assertFalse("Branch (b) candidate with additionalForms must not be hard-dropped",
                morphBranchB.suggestions.isEmpty());
        assertEquals("latchstrings", morphBranchB.suggestions.get(0).text);

        // 3. Bilingual homograph EN "her" <-> RU "рук" + bounded duplicate-char probe cache hit:
        assertEquals("рук", YandexT9Engine.remapCrossLayout("her", "en", "ru"));
        fakeOps.routedResponses.put("en:her", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("her", 0, "", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("en:herr", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("her", 1, "main", null)),
                        true, null, false)));
        fakeOps.routedResponses.put("ru:рук", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("рук", 0, "", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("ru:рукк", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("рук", 1, "main", null)),
                        true, null, false)));

        fakeOps.queriedKeys.clear();
        YandexT9ProtoModels.SuggestionsResult enHer1 = engine.querySuggestions(
                "en", "her", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertFalse("Active EN homograph 'her' must not be replaced by RU 'рук'",
                enHer1.willAutocorrect);
        assertEquals("her", enHer1.suggestions.get(0).text);
        assertEquals(1, countKey(fakeOps.queriedKeys, "ru:рукк"));
        assertEquals(1, countKey(fakeOps.queriedKeys, "en:herr"));

        // Second query for EN "her": hits probe cache -> ZERO extra duplicate-char JNI probes!
        int callsBeforeRepeat = fakeOps.suggestionsCalls;
        YandexT9ProtoModels.SuggestionsResult enHer2 = engine.querySuggestions(
                "en", "her", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertFalse(enHer2.willAutocorrect);
        assertEquals("her", enHer2.suggestions.get(0).text);
        assertEquals("Repeat query must only invoke primary + companion (0 extra probe JNI calls)",
                callsBeforeRepeat + 2, fakeOps.suggestionsCalls);
        assertEquals(1, countKey(fakeOps.queriedKeys, "ru:рукк"));
        assertEquals(1, countKey(fakeOps.queriedKeys, "en:herr"));

        // Mirror homograph RU "рук": active RU "рук" wins AND reuses both cached probes (0 extra probes)!
        int callsBeforeRuRuk = fakeOps.suggestionsCalls;
        YandexT9ProtoModels.SuggestionsResult ruRuk = engine.querySuggestions(
                "ru", "рук", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertFalse("Active RU homograph 'рук' must not be replaced by EN 'her'",
                ruRuk.willAutocorrect);
        assertEquals("рук", ruRuk.suggestions.get(0).text);
        assertEquals(callsBeforeRuRuk + 2, fakeOps.suggestionsCalls);
        assertEquals(1, countKey(fakeOps.queriedKeys, "ru:рукк"));
        assertEquals(1, countKey(fakeOps.queriedKeys, "en:herr"));

        // 4. Negative probe caching + personal-dictionary invalidation + release() teardown clear:
        fakeOps.routedResponses.put("ru:ваще", YandexT9ProtoModels.encodeGetSuggestionsResult(
                YandexT9ProtoModels.SuggestionsResult.empty()));
        fakeOps.routedResponses.put("en:dfot", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("dfot", 0, "", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("en:dfott", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("foot", 1, "main", null)),
                        true, null, false)));

        engine.querySuggestions("ru", "ваще", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        engine.querySuggestions("ru", "ваще", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertEquals("Negative OOV probe must be cached across repeated queries",
                1, countKey(fakeOps.queriedKeys, "en:dfott"));

        // Accepting word into personal dict invalidates its cached probe entry
        engine.recordAcceptedWord("en", "dfot", "dfot", "", false);
        engine.querySuggestions("ru", "ваще", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertEquals("Personal dictionary acceptance must invalidate cached probe entry",
                2, countKey(fakeOps.queriedKeys, "en:dfott"));

        // release() clears the probe cache completely; reopening re-probes once.
        engine.release();
        assertTrue(engine.ensureLoadedForLocale("ru"));
        engine.updateKeyboardLayout("ru", "ru_std", 1080, 720, 90, 140, ruKeys);
        engine.updateKeyboardLayout("en", "en_std", 1080, 720, 108, 140, enKeys);
        engine.querySuggestions("ru", "ваще", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertEquals("release() must clear duplicate-char probe cache",
                3, countKey(fakeOps.queriedKeys, "en:dfott"));

        engine.release();
    }

    @Test
    public void neurocorrectUsesYuriPromptFormatEogStoppingAndTracksEogProbability() {
        assertEquals(256, YandexNeurocorrectEngine.CONTEXT_SIZE);
        assertTrue(YandexNeurocorrectEngine.ENABLE_KV_CACHE_QUANTIZATION);
        assertEquals(3, YandexNeurocorrectEngine.THREAD_MODE);
        assertEquals(2, YandexNeurocorrectEngine.THREADS_FIXED);
        assertEquals(0.387f, YandexNeurocorrectEngine.MIN_TOKEN_PROB, 1e-6f);
        assertEquals(0.929f, YandexNeurocorrectEngine.FORCE_PROB, 1e-6f);

        assertEquals(
                " fix [SEP] привет как дела [SEP]",
                YandexNeurocorrectEngine.buildPrompt("  привет как дела  ", true)
        );
        assertEquals(
                " la [SEP] привет как дела [SEP]",
                YandexNeurocorrectEngine.buildPrompt("привет как дела", false)
        );
        assertFalse(YandexNeurocorrectEngine.buildPrompt("тест", true).contains("<|>"));

        // 1) Normal EOG completion: EOG probability (0.72f) must be included in minProb
        final List<String> capturedPrompts = new ArrayList<>();
        final List<CompletionResult> passingSteps = Arrays.asList(
                new CompletionResult("Привет, ", 0.95f),
                new CompletionResult("как дела?", 0.91f),
                new CompletionResult("", 0.72f) // EOG empty piece with lower prob
        );
        YandexNeurocorrectEngine.DecodeOutcome okOutcome = YandexNeurocorrectEngine.decodeWithOps(
                "привет как дела",
                true,
                new FakeDecoderOps(capturedPrompts, passingSteps),
                null
        );
        assertEquals(Collections.singletonList(" fix [SEP] привет как дела [SEP]"), capturedPrompts);
        assertNotNull(okOutcome);
        assertEquals("Привет, как дела?", okOutcome.corrected);
        assertEquals(0.72f, okOutcome.minProb, 1e-6f);

        // 2) Low EOG probability (< 0.387f) must reject the output even though piece is empty
        final List<CompletionResult> lowEogSteps = Arrays.asList(
                new CompletionResult("Привет, как дела?", 0.96f),
                new CompletionResult("", 0.15f) // Low-confidence EOG must abort!
        );
        YandexNeurocorrectEngine.DecodeOutcome rejected = YandexNeurocorrectEngine.decodeWithOps(
                "привет как дела",
                true,
                new FakeDecoderOps(new ArrayList<String>(), lowEogSteps),
                null
        );
        assertNull(rejected);

        // 3) Legacy "<|>" text must NOT act as a stop delimiter or truncate output
        final List<CompletionResult> angleSteps = Arrays.asList(
                new CompletionResult("тест <|> ", 0.95f),
                new CompletionResult("конец!", 0.94f),
                new CompletionResult("", 0.93f)
        );
        YandexNeurocorrectEngine.DecodeOutcome angleOutcome = YandexNeurocorrectEngine.decodeWithOps(
                "тест конец",
                true,
                new FakeDecoderOps(new ArrayList<String>(), angleSteps),
                null
        );
        assertNotNull(angleOutcome);
        assertEquals("тест <|> конец!", angleOutcome.corrected);
    }

    @Test
    public void diagnosticsFormatsSummaryWithZeroAndroidDepsAndResetsCleanly() {
        YandexT9Diagnostics.resetForTests();
        String initial = YandexT9Diagnostics.formatSummary();
        assertTrue(initial.contains("Hooks: start=0 sel=0 finish=0 hide=0 touch=0 (hdr=0) consumed=0"));
        assertTrue(initial.contains("Bypass: OK"));
        assertTrue(initial.contains("LastError: none"));

        YandexT9Diagnostics.recordStartInputView("org.telegram.messenger", 0x20001, true, true);
        YandexT9Diagnostics.recordSelectionUpdated();
        YandexT9Diagnostics.recordTouchSeen(true);
        YandexT9Diagnostics.recordTouchSeen(false);
        YandexT9Diagnostics.recordTouchConsumed();
        YandexT9Diagnostics.recordBypass(YandexT9Diagnostics.BYPASS_DICT_OPEN_FAILED, "ru handle=0");
        YandexT9Diagnostics.recordLayoutInspection(
                "SoftKeyboardView", 1080, 720, 35, 32, "SoftKeyDef", "zz", "ru");
        YandexT9Diagnostics.recordNativeLoad(true, "/data/user_de/0/native", "");
        YandexT9Diagnostics.recordMultiAutocc(true, "");
        YandexT9Diagnostics.recordDictOpen("ru", 101L, 123456L, "");
        YandexT9Diagnostics.recordProximity("ru", 501L, 32);
        YandexT9Diagnostics.recordSuggestions("ru", "привкт", 3, true, false);
        YandexT9Diagnostics.recordAsyncDrop();
        YandexT9Diagnostics.recordAsyncDrop();
        YandexT9Diagnostics.recordNativeCards(3, "for-candidate-key", "При | Привет | Пришлите");
        YandexT9Diagnostics.recordFinishInputView();
        YandexT9Diagnostics.recordWindowHidden();
        YandexT9Diagnostics.recordError("dictOpen:ru", new IllegalStateException("bad header"));

        String summary = YandexT9Diagnostics.formatSummary();
        assertTrue(summary.contains("Hooks: start=1 sel=1 finish=1 hide=1 touch=2 (hdr=1) consumed=1"));
        assertTrue(summary.contains("Bypass: DICT_OPEN_FAILED (ru handle=0)"));
        assertTrue(summary.contains("Editor: pkg=org.telegram.messenger inputType=0x20001 eligible=true inputView=true"));
        assertTrue(summary.contains("Layout: SoftKeyboardView 1080x720 softKeys=35 letters=32 src=SoftKeyDef subtype=zz -> ru"));
        assertTrue(summary.contains("Native: loaded=true dir=/data/user_de/0/native"));
        assertTrue(summary.contains("MultiAutocc: loaded=true"));
        assertTrue(summary.contains("Dicts: ru(handle=101 bytes=123456)"));
        assertTrue(summary.contains("Proximity: ru(handle=501 keys=32)"));
        assertTrue(summary.contains("Suggest: queries=1 last=[ru swipe=false q=\"привкт\" count=3 ac=true]"));
        assertTrue(summary.contains("asyncDrops=2"));
        assertTrue(summary.contains("NativeCards: count=3 tier=for-candidate-key texts=[При | Привет | Пришлите]"));
        assertTrue(summary.contains("LastError: count=1 stage=dictOpen:ru msg=IllegalStateException: bad header"));

        YandexT9Diagnostics.resetForTests();
        String afterReset = YandexT9Diagnostics.formatSummary();
        assertTrue(afterReset.contains("Hooks: start=0"));
        assertTrue(afterReset.contains("Dicts: none"));
        assertTrue(afterReset.contains("asyncDrops=0"));
        assertTrue(afterReset.contains("NativeCards: none"));
        assertTrue(afterReset.contains("LastError: none"));
    }

    @Test
    public void bypassesNativeFuzzySearchAbove24CharsAndExposesLockFreeReadiness() throws Exception {
        assertEquals(24, YandexT9Engine.MAX_FUZZY_QUERY_LENGTH);

        TestFixture fixture = createFixture(true, true, true);
        FakeNativeOps fakeOps = fixture.ops;
        YandexT9Engine engine = fixture.engine;

        // Before load: lock-free checks must report false without touching JNI
        assertFalse(engine.isNativeLoadedFast());
        assertFalse(engine.isLocaleReadyFast("ru"));
        assertEquals(0, fakeOps.loadLibraryCalls);

        // Async warm-up opens Russian + companion English and flips lock-free flags
        engine.ensureLoadedForLocaleAsync("ru_RU");
        assertTrue(engine.isNativeLoadedFast());
        assertTrue(engine.isLocaleReadyFast("ru"));
        assertTrue(engine.isLocaleReadyFast("ru_RU"));
        assertTrue(engine.isLocaleReadyFast("en"));
        assertFalse(engine.isLocaleReadyFast("fr"));

        // Exact boundary (24 chars) still runs normal native query
        fakeOps.nextSuggestionsResponse = YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(new YandexT9ProtoModels.SuggestionItem(
                                "boundary", 1, "main", null)),
                        false, null, false
                )
        );
        String exact24 = "оаоаоаоаоаоаоаоаоаоаоаоа";
        assertEquals(24, exact24.length());
        int callsBefore24 = fakeOps.suggestionsCalls;
        YandexT9ProtoModels.SuggestionsResult res24 = engine.querySuggestions(
                "ru", exact24, Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false
        );
        assertTrue("24-char query should still invoke native engine",
                fakeOps.suggestionsCalls > callsBefore24);
        assertEquals("boundary", res24.suggestions.get(0).text);

        // >24-char gibberish spam (25 and 48 chars) MUST skip C++ JNI & cross-layout completely!
        String spam25 = exact24 + "о";
        String spam48 = exact24 + exact24;
        int callsBeforeSpam = fakeOps.suggestionsCalls;

        YandexT9ProtoModels.SuggestionsResult res25 = engine.querySuggestions(
                "ru", spam25, Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false
        );
        assertEquals("25-char non-swipe query must make 0 native getSuggestions calls",
                callsBeforeSpam, fakeOps.suggestionsCalls);
        assertFalse(res25.willAutocorrect);
        assertEquals(1, res25.suggestions.size());
        assertEquals(spam25, res25.suggestions.get(0).text);

        YandexT9ProtoModels.SuggestionsResult res48 = engine.querySuggestions(
                "ru", spam48, Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false
        );
        assertEquals("48-char non-swipe spam must make 0 native getSuggestions calls",
                callsBeforeSpam, fakeOps.suggestionsCalls);
        assertFalse(res48.willAutocorrect);
        assertEquals(1, res48.suggestions.size());
        assertEquals(spam48, res48.suggestions.get(0).text);

        // release() clears openedLocalesFast so lock-free check stops reporting ready
        engine.release();
        assertFalse(engine.isLocaleReadyFast("ru"));
        assertFalse(engine.isLocaleReadyFast("en"));
        assertTrue(engine.isNativeLoadedFast());
    }

    private TestFixture createFixture(boolean hasRu, boolean hasEn, boolean hasMultiAutocc)
            throws IOException {
        File nativeDir = tempFolder.newFolder();
        File dataDir = tempFolder.newFolder();

        byte[] dummySo = "FAKE-SO".getBytes(StandardCharsets.UTF_8);
        writeFile(new File(nativeDir, "libjni_ykeyboard3.so"), dummySo);

        YandexT9AssetCatalog.NativeLibEntry t9Lib = new YandexT9AssetCatalog.NativeLibEntry(
                "lib/arm64-v8a/libjni_ykeyboard3.so",
                "libjni_ykeyboard3.so",
                dummySo.length,
                ""
        );

        Map<String, YandexT9AssetCatalog.AssetFileEntry> shared = new LinkedHashMap<>();
        byte[] dummyMulti = "MULTI".getBytes(StandardCharsets.UTF_8);
        shared.put("multi_autocc", new YandexT9AssetCatalog.AssetFileEntry(
                "", "", dummyMulti.length, dummyMulti.length, "multi_autocc_shared", false
        ));
        if (hasMultiAutocc) {
            writeFile(new File(new File(dataDir, "shared"), "multi_autocc_shared"), dummyMulti);
        }

        Map<String, YandexT9AssetCatalog.LanguagePack> langs = new LinkedHashMap<>();
        byte[] dummyDict = "DICT".getBytes(StandardCharsets.UTF_8);
        langs.put("ru", new YandexT9AssetCatalog.LanguagePack(
                "ru",
                new YandexT9AssetCatalog.AssetFileEntry("", "", dummyDict.length, dummyDict.length, "main_ru", true),
                null
        ));
        langs.put("en", new YandexT9AssetCatalog.LanguagePack(
                "en",
                new YandexT9AssetCatalog.AssetFileEntry("", "", dummyDict.length, dummyDict.length, "main_en", true),
                null
        ));
        if (hasRu) {
            writeFile(new File(new File(new File(dataDir, "dicts"), "ru"), "main_ru"), dummyDict);
        }
        if (hasEn) {
            writeFile(new File(new File(new File(dataDir, "dicts"), "en"), "main_en"), dummyDict);
        }

        YandexT9AssetCatalog catalog = new YandexT9AssetCatalog(
                1,
                new YandexT9AssetCatalog.ApkSource("v9", "", 0L, ""),
                Collections.singletonList(t9Lib),
                Collections.<YandexT9AssetCatalog.NativeLibEntry>emptyList(),
                shared,
                langs
        );

        YandexT9AssetManager assets = new YandexT9AssetManager(nativeDir, dataDir, catalog);
        FakeNativeOps ops = new FakeNativeOps();
        YandexT9Engine engine = new YandexT9Engine(assets, ops, new DirectExecutorService());
        return new TestFixture(engine, ops);
    }

    private static void writeFile(File file, byte[] bytes) throws IOException {
        File parent = file.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        try (FileOutputStream fos = new FileOutputStream(file, false)) {
            fos.write(bytes);
        }
    }

    private static final class TestFixture {
        final YandexT9Engine engine;
        final FakeNativeOps ops;

        TestFixture(YandexT9Engine engine, FakeNativeOps ops) {
            this.engine = engine;
            this.ops = ops;
        }
    }

    private static int countSessionHandles(byte[] requestBytes) {
        int count = 0;
        YandexProtoWire.Reader r = new YandexProtoWire.Reader(requestBytes);
        while (r.hasRemaining()) {
            int tag = r.readTag();
            if (YandexProtoWire.getFieldNumber(tag) == 1) {
                count++;
            }
            r.skipField(tag);
        }
        return count;
    }

    private static int countKey(List<String> keys, String target) {
        int count = 0;
        for (int i = 0; i < keys.size(); i++) {
            if (target.equals(keys.get(i))) {
                count++;
            }
        }
        return count;
    }

    private static final class FakeNativeOps implements YandexT9Engine.NativeOps {
        int loadLibraryCalls;
        int multiAutoccInitCalls;
        long nextDictHandle = 100L;
        long nextProxHandle = 500L;
        final List<String> openedLanguages = new ArrayList<>();
        final List<byte[]> openParamPayloads = new ArrayList<>();
        final List<Long> closedDictionaryHandles = new ArrayList<>();
        final List<Long> createdProximityHandles = new ArrayList<>();
        final List<Long> releasedProximityHandles = new ArrayList<>();
        final List<String> queriedKeys = new ArrayList<>();
        final Map<String, byte[]> routedResponses = new LinkedHashMap<>();
        int personalPatchCalls;
        int savePersonalCalls;
        int suggestionsCalls;
        boolean savePersonalReturnsSuccess = true;
        byte[] lastSuggestionsRequest;
        byte[] nextSuggestionsResponse = new byte[0];
        boolean throwOnSuggestions;
        boolean returnZeroDictHandle;

        @Override
        public void loadLibrary(File nativeLibDir) {
            loadLibraryCalls++;
        }

        @Override
        public void multiAutoccInit(byte[] request) {
            multiAutoccInitCalls++;
        }

        @Override
        public byte[] openDictionary(byte[] openParams) {
            openParamPayloads.add(openParams);
            String lang = "";
            YandexProtoWire.Reader r = new YandexProtoWire.Reader(openParams);
            while (r.hasRemaining()) {
                int tag = r.readTag();
                if (YandexProtoWire.getFieldNumber(tag) == 9) {
                    lang = r.readString();
                } else {
                    r.skipField(tag);
                }
            }
            openedLanguages.add(lang);
            if (returnZeroDictHandle) {
                return YandexT9ProtoModels.encodeDictionaryNativeHandle(0L);
            }
            long handle = nextDictHandle++;
            return YandexT9ProtoModels.encodeDictionaryNativeHandle(handle);
        }

        @Override
        public void closeDictionary(byte[] handle) {
            closedDictionaryHandles.add(YandexT9ProtoModels.decodeDictionaryNativeHandle(handle));
        }

        @Override
        public void addPersonalNGramCount(byte[] patch) {
            personalPatchCalls++;
        }

        @Override
        public byte[] savePersonalDictionary(byte[] params) {
            savePersonalCalls++;
            if (!savePersonalReturnsSuccess) {
                // Proto3 TResult{Success=false} encodes as empty byte array
                return new byte[0];
            }
            YandexProtoWire.Writer w = new YandexProtoWire.Writer();
            w.writeBool(1, true);
            return w.toByteArray();
        }

        @Override
        public byte[] createProximityInfo(byte[] keyboardDescription) {
            long handle = nextProxHandle++;
            createdProximityHandles.add(handle);
            return YandexT9ProtoModels.encodeProximityInfo(handle);
        }

        @Override
        public void releaseProximityInfo(byte[] proximityInfo) {
            releasedProximityHandles.add(YandexT9ProtoModels.decodeProximityInfo(proximityInfo));
        }

        @Override
        public byte[] getSuggestions(byte[] request) {
            if (throwOnSuggestions) {
                throw new UnsatisfiedLinkError("simulated native crash");
            }
            suggestionsCalls++;
            lastSuggestionsRequest = request;
            if (!routedResponses.isEmpty()) {
                String reqLocale = "";
                String reqInput = "";
                YandexProtoWire.Reader r = new YandexProtoWire.Reader(request);
                while (r.hasRemaining()) {
                    int tag = r.readTag();
                    int field = YandexProtoWire.getFieldNumber(tag);
                    if (field == 2) {
                        reqLocale = r.readString();
                    } else if (field == 5) {
                        reqInput = r.readString();
                    } else {
                        r.skipField(tag);
                    }
                }
                String key = reqLocale + ":" + reqInput.toLowerCase(java.util.Locale.ROOT);
                queriedKeys.add(key);
                byte[] routed = routedResponses.get(key);
                if (routed != null) {
                    return routed;
                }
                return new byte[0];
            }
            return nextSuggestionsResponse;
        }
    }

    private static final class DirectExecutorService extends AbstractExecutorService {
        private volatile boolean shutdown;

        @Override
        public void shutdown() {
            shutdown = true;
        }

        @Override
        public List<Runnable> shutdownNow() {
            shutdown = true;
            return Collections.emptyList();
        }

        @Override
        public boolean isShutdown() {
            return shutdown;
        }

        @Override
        public boolean isTerminated() {
            return shutdown;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return true;
        }

        @Override
        public void execute(Runnable command) {
            command.run();
        }
    }

    private static final class FakeDecoderOps implements YandexNeurocorrectEngine.DecoderOps {
        private final List<String> capturedPrompts;
        private final List<CompletionResult> steps;
        private int index;
        private boolean done;

        FakeDecoderOps(List<String> capturedPrompts, List<CompletionResult> steps) {
            this.capturedPrompts = capturedPrompts;
            this.steps = steps;
        }

        @Override
        public int completionInit(String prompt, int maxLen) {
            capturedPrompts.add(prompt);
            index = 0;
            done = steps.isEmpty();
            return 8;
        }

        @Override
        public CompletionResult completionLoop(int maxLen, NativeBridge.Companion.IntVar ncur) {
            if (index >= steps.size()) {
                done = true;
                return null;
            }
            CompletionResult step = steps.get(index++);
            ncur.inc();
            if (index >= steps.size()) {
                done = true;
            }
            return step;
        }

        @Override
        public boolean isDone() {
            return done;
        }
    }
}
