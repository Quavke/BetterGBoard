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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
        boolean isUrgent = false;
        List<Integer> swipeOptions = new ArrayList<>();
        YandexProtoWire.Reader r = new YandexProtoWire.Reader(fakeOps.lastSuggestionsRequest);
        while (r.hasRemaining()) {
            int tag = r.readTag();
            int field = YandexProtoWire.getFieldNumber(tag);
            if (field == 4) {
                r.skipField(tag);
                pointCount++;
            } else if (field == 5) {
                sentInput = r.readString();
            } else if (field == 7) {
                r.readPackedInt32(swipeOptions);
            } else if (field == 10) {
                isUrgent = r.readBool();
            } else {
                r.skipField(tag);
            }
        }
        assertEquals(600, pointCount);
        assertEquals("", sentInput);
        assertFalse("Final swipe query must set isUrgent=false", isUrgent);
        assertEquals(1, swipeOptions.get(0).intValue());
        assertEquals(1, swipeOptions.get(11).intValue());

        // Incremental swipe preview must send opts[0]=1, opts[11]=0, isUrgent=false.
        engine.querySuggestions(
                "ru", "", hugeSwipe.subList(0, 10), Collections.<String>emptyList(),
                true, "", "com.example.chat", true, false,
                YandexT9ProtoModels.CAP_MODE_LOWER, false
        );
        boolean previewUrgent = false;
        List<Integer> previewOptions = new ArrayList<>();
        YandexProtoWire.Reader pr = new YandexProtoWire.Reader(fakeOps.lastSuggestionsRequest);
        while (pr.hasRemaining()) {
            int tag = pr.readTag();
            int field = YandexProtoWire.getFieldNumber(tag);
            if (field == 7) {
                pr.readPackedInt32(previewOptions);
            } else if (field == 10) {
                previewUrgent = pr.readBool();
            } else {
                pr.skipField(tag);
            }
        }
        assertFalse("Swipe preview query must set isUrgent=false", previewUrgent);
        assertEquals(1, previewOptions.get(0).intValue());
        assertEquals(0, previewOptions.get(11).intValue());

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
        assertTrue(report.contains("2. RU->EN cross-layout (оужжз): OK"));
        assertTrue(report.contains("3. EN typo (helo): OK"));
        assertTrue(report.contains("4. EN->RU cross-layout (fgvstb): OK"));
        assertTrue(report.contains("5. RU swipe (привет): OK"));
        assertTrue(report.contains("привет"));
        assertTrue(report.contains("ac=true"));

        // Synthetic mobile grids must match real Gboard 11-11-9 RU (31) and 10-9-7 EN (26).
        assertEquals(31, YandexT9Engine.buildSyntheticRussianKeys().size());
        assertEquals(26, YandexT9Engine.buildSyntheticEnglishKeys().size());

        // Self-test created 2 temp proximity handles (ru, en) and released BOTH,
        // never releasing or clobbering the live handle.
        assertEquals(3, fakeOps.createdProximityHandles.size());
        assertEquals(2, fakeOps.releasedProximityHandles.size());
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
        engine.updateKeyboardLayout("ru", "ru_std", 1080, 720, 83, 140, ruKeys);
        engine.updateKeyboardLayout("en", "en_std", 1080, 720, 91, 140, enKeys);
        assertEquals("Observed primary layouts must create exactly 2 proximity handles",
                2, fakeOps.createdProximityHandles.size());
        long ruPrimaryHandle = fakeOps.createdProximityHandles.get(0);
        long enPrimaryHandle = fakeOps.createdProximityHandles.get(1);

        // Route native responses by (locale + ":" + input.toLowerCase()) using mobile Gboard grids
        fakeOps.routedResponses.put("ru:оужжз", YandexT9ProtoModels.encodeGetSuggestionsResult(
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
        fakeOps.routedResponses.put("en:fgvstb", YandexT9ProtoModels.encodeGetSuggestionsResult(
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
        fakeOps.routedResponses.put("en:phghuh", YandexT9ProtoModels.encodeGetSuggestionsResult(
                YandexT9ProtoModels.SuggestionsResult.empty()));
        fakeOps.routedResponses.put("ru:хорошо", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("хорошо", 1, "main", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("ru:хорошоо", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("хорошо", 1, "main", null)),
                        true, null, false)));
        fakeOps.routedResponses.put("en:xfdxvmh", YandexT9ProtoModels.encodeGetSuggestionsResult(
                YandexT9ProtoModels.SuggestionsResult.empty()));
        fakeOps.routedResponses.put("ru:спасибо", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("спасибо", 1, "main", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("ru:спасибоо", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("спасибо", 1, "main", null)),
                        true, null, false)));
        fakeOps.routedResponses.put("en:fhldjeqxbd", YandexT9ProtoModels.encodeGetSuggestionsResult(
                YandexT9ProtoModels.SuggestionsResult.empty()));
        fakeOps.routedResponses.put("ru:пожалуйста", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("пожалуйста", 1, "main", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("ru:пожалуйстаа", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("пожалуйста", 1, "main", null)),
                        true, null, false)));
        fakeOps.routedResponses.put("ru:хжуыву", YandexT9ProtoModels.encodeGetSuggestionsResult(
                YandexT9ProtoModels.SuggestionsResult.empty()));
        fakeOps.routedResponses.put("en:please", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("please", 1, "main", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("en:pleasee", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("please", 1, "main", null)),
                        true, null, false)));
        fakeOps.routedResponses.put("ru:взккг", YandexT9ProtoModels.encodeGetSuggestionsResult(
                YandexT9ProtoModels.SuggestionsResult.empty()));
        fakeOps.routedResponses.put("en:sorry", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("sorry", 1, "main", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("en:sorryy", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("sorry", 1, "main", null)),
                        true, null, false)));
        fakeOps.routedResponses.put("ru:мыт", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("мыть", 1, "main", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("en:cab", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("cab", 1, "main", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("ru:привкт", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("Привет", 1, "main", null)),
                        true, null, false)));
        fakeOps.routedResponses.put("ru:оужжщ", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("пуджа", 1, "main", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("en:helli", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("hello", 1, "main", null)),
                        true, null, false)));

        // 1. "Оужжз" on RU -> promotes case-preserved "Hello" borrowing real EN primary proximity
        YandexT9ProtoModels.SuggestionsResult ruToEn = engine.querySuggestions(
                "ru", "Оужжз", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), true, "", "org.telegram.messenger", false);
        assertTrue(ruToEn.willAutocorrect);
        assertEquals("Hello", ruToEn.suggestions.get(0).text);
        assertEquals("Compatible observed EN geometry must be borrowed without synthesizing",
                2, fakeOps.createdProximityHandles.size());
        assertEquals(enPrimaryHandle, findLastRecordedQuery(fakeOps, "en", "Hello").proximityHandle);
        assertEquals(1, countSessionHandles(fakeOps.lastSuggestionsRequest));

        // 2. "fgvstb" on EN -> promotes "привет" borrowing real RU primary proximity
        YandexT9ProtoModels.SuggestionsResult enToRu = engine.querySuggestions(
                "en", "fgvstb", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertTrue(enToRu.willAutocorrect);
        assertEquals("привет", enToRu.suggestions.get(0).text);
        assertEquals("Compatible observed RU geometry must be borrowed without synthesizing",
                2, fakeOps.createdProximityHandles.size());
        assertEquals(ruPrimaryHandle, findLastRecordedQuery(fakeOps, "ru", "привет").proximityHandle);

        // 2b. Real mobile Russian/English words including х, ж, б, п, с, т
        YandexT9ProtoModels.SuggestionsResult horosho = engine.querySuggestions(
                "en", "phghuh", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertTrue(horosho.willAutocorrect);
        assertEquals("хорошо", horosho.suggestions.get(0).text);

        YandexT9ProtoModels.SuggestionsResult spasibo = engine.querySuggestions(
                "en", "xfdxvmh", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertTrue(spasibo.willAutocorrect);
        assertEquals("спасибо", spasibo.suggestions.get(0).text);

        YandexT9ProtoModels.SuggestionsResult pozhaluysta = engine.querySuggestions(
                "en", "fhldjeqxbd", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertTrue(pozhaluysta.willAutocorrect);
        assertEquals("пожалуйста", pozhaluysta.suggestions.get(0).text);

        YandexT9ProtoModels.SuggestionsResult pleaseRes = engine.querySuggestions(
                "ru", "хжуыву", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertTrue(pleaseRes.willAutocorrect);
        assertEquals("please", pleaseRes.suggestions.get(0).text);

        YandexT9ProtoModels.SuggestionsResult sorryRes = engine.querySuggestions(
                "ru", "взккг", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertTrue(sorryRes.willAutocorrect);
        assertEquals("sorry", sorryRes.suggestions.get(0).text);

        // 3. Prefix guard: "мыт" matches Russian prefix "мыть" -> NEVER jumps to English "cab"!
        int callsBeforePrefix = fakeOps.suggestionsCalls;
        YandexT9ProtoModels.SuggestionsResult prefixRes = engine.querySuggestions(
                "ru", "мыт", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertEquals("мыть", prefixRes.suggestions.get(0).text);
        assertEquals("Valid primary prefix must not query companion dict",
                callsBeforePrefix + 1, fakeOps.suggestionsCalls);

        // 4. Same-language typo "Привкт" stays Russian "Привет"
        YandexT9ProtoModels.SuggestionsResult typoRes = engine.querySuggestions(
                "ru", "Привкт", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), true, "", "org.telegram.messenger", false);
        assertTrue(typoRes.willAutocorrect);
        assertEquals("Привет", typoRes.suggestions.get(0).text);

        // 5. Wrong-layout typo "Оужжщ" (remapped "Helli" -> EN autocorrect "Hello")
        YandexT9ProtoModels.SuggestionsResult wrongLayoutTypo = engine.querySuggestions(
                "ru", "Оужжщ", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), true, "", "org.telegram.messenger", false);
        assertTrue(wrongLayoutTypo.willAutocorrect);
        assertEquals("Hello", wrongLayoutTypo.suggestions.get(0).text);

        // 6. Release frees ONLY the 2 primary proximity handles ONCE each -> zero leaks, zero double-free!
        engine.release();
        assertEquals(2, fakeOps.releasedProximityHandles.size());
        assertEquals(new HashSet<>(fakeOps.createdProximityHandles),
                new HashSet<>(fakeOps.releasedProximityHandles));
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
        engine.updateKeyboardLayout("ru", "ru_std", 1080, 720, 83, 140, ruKeys);
        engine.updateKeyboardLayout("en", "en_std", 1080, 720, 91, 140, enKeys);

        // Pure plausibility sanity checks
        assertFalse(YandexT9Engine.isPlausibleTargetWord("fhxjtkyvt", "en"));
        assertFalse(YandexT9Engine.isPlausibleTargetWord("fgvstbkrk", "en"));
        assertFalse(YandexT9Engine.isPlausibleTargetWord("kjk", "en"));
        assertTrue(YandexT9Engine.isPlausibleTargetWord("hello", "en"));
        assertTrue(YandexT9Engine.isPlausibleTargetWord("thanks", "en"));
        assertTrue(YandexT9Engine.isPlausibleTargetWord("привет", "ru"));

        // 1. Real video bug repro ("последние" -> mobile "fhxjtkyvt" must NEVER promote!):
        //    (a) Primary returns morphological lemma "последний" -> Layer 1 blocks companion query!
        assertEquals("fhxjtkyvt", YandexT9Engine.remapCrossLayout("последние", "ru", "en"));
        fakeOps.routedResponses.put("ru:последние", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("последний", 1, "main", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("en:fhxjtkyvt", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("fhxjtkyvt", 0, "", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("en:fhxjtkyvtt", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("fhxjtkyvtt", 0, "", null)),
                        false, null, false)));
        int callsBefore = fakeOps.suggestionsCalls;
        YandexT9ProtoModels.SuggestionsResult poslednieRes = engine.querySuggestions(
                "ru", "последние", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertEquals("Strong Russian morphological match must not invoke companion query",
                callsBefore + 1, fakeOps.suggestionsCalls);
        assertEquals("последний", poslednieRes.suggestions.get(0).text);
        assertFalse(poslednieRes.willAutocorrect);

        //    (b) Even when primary returns NO match at all, echoed OOV "fhxjtkyvt" MUST be rejected!
        fakeOps.routedResponses.put("ru:последние", YandexT9ProtoModels.encodeGetSuggestionsResult(
                YandexT9ProtoModels.SuggestionsResult.empty()));
        YandexT9ProtoModels.SuggestionsResult emptyPrimaryPoslednie = engine.querySuggestions(
                "ru", "последние", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertTrue("Echoed OOV 'fhxjtkyvt' must never be promoted or shown",
                emptyPrimaryPoslednie.suggestions.isEmpty());
        assertFalse(emptyPrimaryPoslednie.willAutocorrect);

        // 2. Vowel-containing Russian slang ("ваще" -> mobile "sdit"):
        //    Companion echoes "sdit", probe "sditt" returns "edit" (NOT "sdit") -> REJECTED!
        assertEquals("sdit", YandexT9Engine.remapCrossLayout("ваще", "ru", "en"));
        fakeOps.routedResponses.put("ru:ваще", YandexT9ProtoModels.encodeGetSuggestionsResult(
                YandexT9ProtoModels.SuggestionsResult.empty()));
        fakeOps.routedResponses.put("en:sdit", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("sdit", 0, "", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("en:sditt", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("edit", 1, "main", null)),
                        true, null, false)));
        YandexT9ProtoModels.SuggestionsResult vascheRes = engine.querySuggestions(
                "ru", "ваще", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertTrue("OOV echo 'sdit' must fail duplicate-char probe and never replace 'ваще'",
                vascheRes.suggestions.isEmpty());
        assertFalse(vascheRes.willAutocorrect);

        // 3. Loose companion fuzzy guess with mismatched first char ("фигня" -> mobile "avyyz" -> "fuzzy") rejected!
        assertEquals("avyyz", YandexT9Engine.remapCrossLayout("фигня", "ru", "en"));
        fakeOps.routedResponses.put("ru:фигня", YandexT9ProtoModels.encodeGetSuggestionsResult(
                YandexT9ProtoModels.SuggestionsResult.empty()));
        fakeOps.routedResponses.put("en:avyyz", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("fuzzy", 1, "main", null)),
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

        // 5. Short 2-char words ("ок" -> "hr") NEVER invoke cross-layout fallback!
        fakeOps.routedResponses.put("ru:ок", YandexT9ProtoModels.encodeGetSuggestionsResult(
                YandexT9ProtoModels.SuggestionsResult.empty()));
        int callsBeforeShort = fakeOps.suggestionsCalls;
        YandexT9ProtoModels.SuggestionsResult shortRes = engine.querySuggestions(
                "ru", "ок", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertEquals("2-char inputs must never query companion dictionary",
                callsBeforeShort + 1, fakeOps.suggestionsCalls);
        assertFalse(shortRes.willAutocorrect);

        // 6. Genuine standalone wrong-layout word ("еоыьдв" -> "thanks") with no extensions
        //    confirmed via duplicate-last-char probe ("thankss" -> "thanks") STILL autocorrects!
        assertEquals("thanks", YandexT9Engine.remapCrossLayout("еоыьдв", "ru", "en"));
        fakeOps.routedResponses.put("ru:еоыьдв", YandexT9ProtoModels.encodeGetSuggestionsResult(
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
                "ru", "еоыьдв", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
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
        //    (a) EN "fgvstb" echoing ["fgvstb", "gbs"] -> RU "привет"
        fakeOps.routedResponses.put("en:fgvstb", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Arrays.asList(
                                new YandexT9ProtoModels.SuggestionItem("fgvstb", 0, "", null),
                                new YandexT9ProtoModels.SuggestionItem("gbs", 1, "main", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("en:fgvstbb", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("fgvstbb", 0, "", null)),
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
                "en", "fgvstb", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertTrue("Echoed OOV ['fgvstb','gbs'] on EN must still recover to 'привет'",
                echoedWrongLayout.willAutocorrect);
        assertEquals("привет", echoedWrongLayout.suggestions.get(0).text);

        //    (b) RU "оужжз" (contains vowel 'у'!) echoing ["оужжз"] -> EN "hello"
        fakeOps.routedResponses.put("ru:оужжз", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("оужжз", 0, "", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("ru:оужжзз", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("оужжзз", 0, "", null)),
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
                "ru", "оужжз", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertTrue("Echoed OOV 'оужжз' (with vowel 'у') must recover to 'hello'",
                echoedRuHello.willAutocorrect);
        assertEquals("hello", echoedRuHello.suggestions.get(0).text);

        //    (c) EN "phghuh" (contains vowel 'u'!) echoing ["phghuh"] -> RU "хорошо"
        fakeOps.routedResponses.put("en:phghuh", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("phghuh", 0, "", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("en:phghuhh", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("phghuhh", 0, "", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("ru:хорошо", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("хорошо", 1, "main", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("ru:хорошоо", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("хорошо", 1, "main", null)),
                        true, null, false)));
        YandexT9ProtoModels.SuggestionsResult echoedEnHorosho = engine.querySuggestions(
                "en", "phghuh", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertTrue("Echoed OOV 'phghuh' (with vowel 'u') must recover to 'хорошо'",
                echoedEnHorosho.willAutocorrect);
        assertEquals("хорошо", echoedEnHorosho.suggestions.get(0).text);

        // 9. EN "git" (mobile -> "рще") and EN "fut" (mobile -> "пше") protection:
        //    must NEVER autocorrect to echoed non-word Russian prefix even with strict extensions!
        assertEquals("рще", YandexT9Engine.remapCrossLayout("git", "en", "ru"));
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
        fakeOps.routedResponses.put("ru:рще", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Arrays.asList(
                                new YandexT9ProtoModels.SuggestionItem("рще", 0, "", null),
                                new YandexT9ProtoModels.SuggestionItem("рщенок", 1, "main", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("ru:рщее", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("рщенок", 1, "main", null)),
                        true, null, false)));
        YandexT9ProtoModels.SuggestionsResult gitRes = engine.querySuggestions(
                "en", "git", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertFalse("EN 'git' must NEVER autocorrect to RU prefix 'рще'", gitRes.willAutocorrect);
        assertEquals("Active EN word 'git' confirmed via lazy primary probe must win",
                "git", gitRes.suggestions.get(0).text);

        // Even if "git" is completely OOV in EN (primary empty), unconfirmed RU prefix "рще"
        // MUST NOT be promoted or autocorrected (only non-autocorrect extension "рщенок").
        fakeOps.routedResponses.put("en:git", YandexT9ProtoModels.encodeGetSuggestionsResult(
                YandexT9ProtoModels.SuggestionsResult.empty()));
        YandexT9ProtoModels.SuggestionsResult oovGitRes = engine.querySuggestions(
                "en", "git", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertFalse("OOV prefix 'рще' with strict extensions must NEVER set willAutocorrect=true",
                oovGitRes.willAutocorrect);
        assertFalse("Unconfirmed echo 'рще' must be excluded from Branch (b) candidates",
                "рще".equals(oovGitRes.suggestions.get(0).text));
        assertEquals("рщенок", oovGitRes.suggestions.get(0).text);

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
        engine.updateKeyboardLayout("ru", "ru_std", 1080, 720, 83, 140, ruKeys);
        engine.updateKeyboardLayout("en", "en_std", 1080, 720, 91, 140, enKeys);

        // 1. Plausibility ceiling (< 6 for EN): real 5-consonant-cluster English words pass,
        //    6-consonant gibberish ("fhxjtkyvt") and 0-vowel gibberish ("fgvstbkrk") stay rejected.
        assertTrue(YandexT9Engine.isPlausibleTargetWord("strengths", "en"));
        assertTrue(YandexT9Engine.isPlausibleTargetWord("lengths", "en"));
        assertTrue(YandexT9Engine.isPlausibleTargetWord("twelfths", "en"));
        assertTrue(YandexT9Engine.isPlausibleTargetWord("matchstick", "en"));
        assertFalse(YandexT9Engine.isPlausibleTargetWord("fhxjtkyvt", "en"));
        assertFalse(YandexT9Engine.isPlausibleTargetWord("fgvstbkrk", "en"));
        assertFalse(YandexT9Engine.isPlausibleTargetWord("latchstring", "en"));

        // End-to-end: RU mobile "векуьреов" -> EN "strengths" promotes cleanly now that ceiling is < 6.
        assertEquals("strengths", YandexT9Engine.remapCrossLayout("векуьреов", "ru", "en"));
        fakeOps.routedResponses.put("ru:векуьреов", YandexT9ProtoModels.encodeGetSuggestionsResult(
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
                "ru", "векуьреов", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertTrue("Real 5-consonant EN word 'strengths' must promote cross-layout",
                strengthsRes.willAutocorrect);
        assertEquals("strengths", strengthsRes.suggestions.get(0).text);

        // 2. Explicit dictionary morphology (!additionalForms.isEmpty()) exempts real compounds
        //    with 6-consonant clusters (e.g. "latchstring") from isPlausibleTargetWord rejection,
        //    while bare OOV "fhxjtkyvt" stays rejected.
        assertEquals("latchstring", YandexT9Engine.remapCrossLayout("жыемовекщьр", "ru", "en"));
        fakeOps.routedResponses.put("ru:жыемовекщьр", YandexT9ProtoModels.encodeGetSuggestionsResult(
                YandexT9ProtoModels.SuggestionsResult.empty()));
        fakeOps.routedResponses.put("en:latchstring", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(new YandexT9ProtoModels.SuggestionItem(
                                "latchstring", 1, "main",
                                Collections.singletonList("latchstrings"))),
                        false, null, false)));
        YandexT9ProtoModels.SuggestionsResult morphExact = engine.querySuggestions(
                "ru", "жыемовекщьр", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertTrue("Candidate with explicit additionalForms must be exempted in Branch (a)",
                morphExact.willAutocorrect);
        assertEquals("latchstring", morphExact.suggestions.get(0).text);

        // Branch (b) exemption: strict extension carrying explicit additionalForms survives filter.
        assertEquals("latchstrin", YandexT9Engine.remapCrossLayout("жыемовекщь", "ru", "en"));
        fakeOps.routedResponses.put("ru:жыемовекщь", YandexT9ProtoModels.encodeGetSuggestionsResult(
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
                "ru", "жыемовекщь", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertFalse(morphBranchB.willAutocorrect);
        assertFalse("Branch (b) candidate with additionalForms must not be hard-dropped",
                morphBranchB.suggestions.isEmpty());
        assertEquals("latchstrings", morphBranchB.suggestions.get(0).text);

        // 3. Mobile bilingual homograph EN "eye" <-> RU "угу" (plus "bar" <-> "тык")
        //    + bounded duplicate-char probe cache hit:
        assertEquals("угу", YandexT9Engine.remapCrossLayout("eye", "en", "ru"));
        assertEquals("eye", YandexT9Engine.remapCrossLayout("угу", "ru", "en"));
        assertEquals("тык", YandexT9Engine.remapCrossLayout("bar", "en", "ru"));
        assertEquals("bar", YandexT9Engine.remapCrossLayout("тык", "ru", "en"));
        fakeOps.routedResponses.put("en:eye", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("eye", 0, "", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("en:eyee", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("eye", 1, "main", null)),
                        true, null, false)));
        fakeOps.routedResponses.put("ru:угу", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("угу", 0, "", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("ru:угуу", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("угу", 1, "main", null)),
                        true, null, false)));

        fakeOps.queriedKeys.clear();
        YandexT9ProtoModels.SuggestionsResult enEye1 = engine.querySuggestions(
                "en", "eye", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertFalse("Active EN homograph 'eye' must not be replaced by RU 'угу'",
                enEye1.willAutocorrect);
        assertEquals("eye", enEye1.suggestions.get(0).text);
        assertEquals(1, countKey(fakeOps.queriedKeys, "ru:угуу"));
        assertEquals(1, countKey(fakeOps.queriedKeys, "en:eyee"));

        // Second query for EN "eye": hits probe cache -> ZERO extra duplicate-char JNI probes!
        int callsBeforeRepeat = fakeOps.suggestionsCalls;
        YandexT9ProtoModels.SuggestionsResult enEye2 = engine.querySuggestions(
                "en", "eye", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertFalse(enEye2.willAutocorrect);
        assertEquals("eye", enEye2.suggestions.get(0).text);
        assertEquals("Repeat query must only invoke primary + companion (0 extra probe JNI calls)",
                callsBeforeRepeat + 2, fakeOps.suggestionsCalls);
        assertEquals(1, countKey(fakeOps.queriedKeys, "ru:угуу"));
        assertEquals(1, countKey(fakeOps.queriedKeys, "en:eyee"));

        // Mirror homograph RU "угу": active RU "угу" wins AND reuses both cached probes (0 extra probes)!
        int callsBeforeRuUgu = fakeOps.suggestionsCalls;
        YandexT9ProtoModels.SuggestionsResult ruUgu = engine.querySuggestions(
                "ru", "угу", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertFalse("Active RU homograph 'угу' must not be replaced by EN 'eye'",
                ruUgu.willAutocorrect);
        assertEquals("угу", ruUgu.suggestions.get(0).text);
        assertEquals(callsBeforeRuUgu + 2, fakeOps.suggestionsCalls);
        assertEquals(1, countKey(fakeOps.queriedKeys, "ru:угуу"));
        assertEquals(1, countKey(fakeOps.queriedKeys, "en:eyee"));

        // 4. Negative probe caching + personal-dictionary invalidation + release() teardown clear:
        fakeOps.routedResponses.put("ru:ваще", YandexT9ProtoModels.encodeGetSuggestionsResult(
                YandexT9ProtoModels.SuggestionsResult.empty()));
        fakeOps.routedResponses.put("en:sdit", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("sdit", 0, "", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("en:sditt", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("edit", 1, "main", null)),
                        true, null, false)));

        engine.querySuggestions("ru", "ваще", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        engine.querySuggestions("ru", "ваще", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertEquals("Negative OOV probe must be cached across repeated queries",
                1, countKey(fakeOps.queriedKeys, "en:sditt"));

        // Accepting word into personal dict invalidates its cached probe entry
        engine.recordAcceptedWord("en", "sdit", "sdit", "", false);
        engine.querySuggestions("ru", "ваще", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertEquals("Personal dictionary acceptance must invalidate cached probe entry",
                2, countKey(fakeOps.queriedKeys, "en:sditt"));

        // release() clears the probe cache completely; reopening re-probes once.
        engine.release();
        assertTrue(engine.ensureLoadedForLocale("ru"));
        engine.updateKeyboardLayout("ru", "ru_std", 1080, 720, 83, 140, ruKeys);
        engine.updateKeyboardLayout("en", "en_std", 1080, 720, 91, 140, enKeys);
        engine.querySuggestions("ru", "ваще", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertEquals("release() must clear duplicate-char probe cache",
                3, countKey(fakeOps.queriedKeys, "en:sditt"));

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

    @Test
    public void spatialVideoReproFgvsrbProjectsDirectlyToPrivetOnColdStartAndWarmCache()
            throws Exception {
        TestFixture fixture = createFixture(true, true, true);
        FakeNativeOps fakeOps = fixture.ops;
        YandexT9Engine engine = fixture.engine;

        // Exact bettergboard_test5.mp4 portrait keyboard geometry (1080x1216, number row ON):
        // Row 1: y=[594..708] (h=114), Row 2: y=[733..846] (h=113), Row 3: y=[870..984] (h=114).
        int[] rowYs = {594, 733, 870};
        int[] rowHs = {114, 113, 114};
        List<YandexT9ProtoModels.KeyRect> enKeys =
                buildMobileKeys("en", 1080, rowYs, rowHs);
        List<YandexT9ProtoModels.KeyRect> ruKeys =
                buildMobileKeys("ru", 1080, new int[]{594, 733, 871}, new int[]{114, 113, 113});

        // Cold start: ONLY active EN layout observed (RU never visited yet).
        engine.updateKeyboardLayout("en", "en_mobile_1080x1216", 1080, 1216, 93, 114, enKeys);
        assertEquals(1, fakeOps.createdProximityHandles.size());
        long enPrimaryHandle = fakeOps.createdProximityHandles.get(0);

        // Exact video tap points for "Fgvsrb" ([0.394, 0.477, 0.471, 0.214, 0.382, 0.572], rows [2,2,3,2,1,3])
        List<YandexT9ProtoModels.TouchPoint> videoPoints = Arrays.asList(
                new YandexT9ProtoModels.TouchPoint(Math.round(0.394f * 1080), 790, 0, 0),
                new YandexT9ProtoModels.TouchPoint(Math.round(0.477f * 1080), 790, 80, 0),
                new YandexT9ProtoModels.TouchPoint(Math.round(0.471f * 1080), 927, 160, 0),
                new YandexT9ProtoModels.TouchPoint(Math.round(0.214f * 1080), 790, 240, 0),
                new YandexT9ProtoModels.TouchPoint(Math.round(0.382f * 1080), 651, 320, 0),
                new YandexT9ProtoModels.TouchPoint(Math.round(0.572f * 1080), 927, 400, 0)
        );

        fakeOps.routedResponses.put("en:fgvsrb", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("Fgvstk", 1, "main", null)),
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

        // Cold-start Path B: synthesizes 11-11-9 RU inside EN row bands and projects Fgvsrb -> Привет (0 edits!)
        YandexT9ProtoModels.SuggestionsResult coldRes = engine.querySuggestions(
                "en", "Fgvsrb", videoPoints,
                Collections.<String>emptyList(), true, "", "org.telegram.messenger", false);
        assertTrue("Cold-start spatial projection must autocorrect Fgvsrb -> Привет",
                coldRes.willAutocorrect);
        assertEquals("Привет", coldRes.suggestions.get(0).text);
        assertEquals("Cold start must synthesize 1 companion RU proximity handle",
                2, fakeOps.createdProximityHandles.size());
        long synthesizedRuHandle = fakeOps.createdProximityHandles.get(1);
        RecordedQuery coldCompanionQuery = findLastRecordedQuery(fakeOps, "ru", "Привет");
        assertNotNull("Tier 1 must project Fgvsrb directly to case-preserved 'Привет'", coldCompanionQuery);
        assertEquals(synthesizedRuHandle, coldCompanionQuery.proximityHandle);
        assertEquals("Tier 1 must forward all 6 aligned touch points to companion query",
                6, coldCompanionQuery.pointCount);
        RecordedQuery coldProbeQuery = findLastRecordedQuery(fakeOps, "ru", "Приветт");
        assertNotNull(coldProbeQuery);
        assertEquals(synthesizedRuHandle, coldProbeQuery.proximityHandle);
        assertEquals("Duplicate-char probe must extend 6 points to 7 points",
                7, coldProbeQuery.pointCount);

        // Warm-cache Path A: observing real compatible RU layout immediately frees synthesized handle
        engine.updateKeyboardLayout("ru", "ru_mobile_1080x1216", 1080, 1216, 84, 113, ruKeys);
        assertEquals(3, fakeOps.createdProximityHandles.size());
        long observedRuPrimaryHandle = fakeOps.createdProximityHandles.get(2);
        assertEquals("Observing compatible RU layout must immediately release stale synthesized handle",
                Collections.singletonList(synthesizedRuHandle), fakeOps.releasedProximityHandles);

        fakeOps.recordedQueries.clear();
        YandexT9ProtoModels.SuggestionsResult warmRes = engine.querySuggestions(
                "en", "Fgvsrb", videoPoints,
                Collections.<String>emptyList(), true, "", "org.telegram.messenger", false);
        assertTrue(warmRes.willAutocorrect);
        assertEquals("Привет", warmRes.suggestions.get(0).text);
        assertEquals("Warm cache must borrow observed RU primary handle without creating new handles",
                3, fakeOps.createdProximityHandles.size());
        RecordedQuery warmCompanionQuery = findLastRecordedQuery(fakeOps, "ru", "Привет");
        assertNotNull(warmCompanionQuery);
        assertEquals(observedRuPrimaryHandle, warmCompanionQuery.proximityHandle);
        assertEquals(6, warmCompanionQuery.pointCount);

        // release() must release ONLY primary EN and RU handles once each -> zero double-free!
        engine.release();
        assertEquals(3, fakeOps.releasedProximityHandles.size());
        Set<Long> uniqueReleased = new HashSet<>(fakeOps.releasedProximityHandles);
        assertEquals("Every proximity handle must be released at most once (zero double-free)",
                3, uniqueReleased.size());
        assertTrue(uniqueReleased.contains(enPrimaryHandle));
        assertTrue(uniqueReleased.contains(synthesizedRuHandle));
        assertTrue(uniqueReleased.contains(observedRuPrimaryHandle));
    }

    @Test
    public void spatialTouchProjectionDisambiguatesManyToOneMobileKeys() throws Exception {
        TestFixture fixture = createFixture(true, true, true);
        FakeNativeOps fakeOps = fixture.ops;
        YandexT9Engine engine = fixture.engine;

        int[] rowYs = {594, 733, 870};
        int[] rowHs = {114, 113, 114};
        List<YandexT9ProtoModels.KeyRect> enKeys = buildMobileKeys("en", 1080, rowYs, rowHs);
        List<YandexT9ProtoModels.KeyRect> ruKeys =
                buildMobileKeys("ru", 1080, new int[]{594, 733, 871}, new int[]{114, 113, 113});

        // Only EN synced -> tests cold-start synthesized 11-11-9 RU geometry disambiguation too.
        engine.updateKeyboardLayout("en", "en_mobile_1080x1216", 1080, 1216, 93, 114, enKeys);

        // Many-to-one disambiguation pairs on EN a/l/z/m:
        //   ф vs ы on 'a'  -> "футбол" vs "сын"
        //   э vs ж on 'l'  -> "это"    vs "жизнь"
        //   я vs ч on 'z'  -> "яблоко" vs "час"
        //   ю vs б on 'm'  -> "люблю"  vs "яблоко"
        String[][] cases = {
                {"aebmhj", "футбол"},
                {"xay", "сын"},
                {"lbh", "это"},
                {"lvoyn", "жизнь"},
                {"zmjhrh", "яблоко"},
                {"zdx", "час"},
                {"jmmjm", "люблю"}
        };

        for (String[] testCase : cases) {
            String enTyped = testCase[0];
            String ruExpected = testCase[1];
            fakeOps.routedResponses.put("en:" + enTyped, YandexT9ProtoModels.encodeGetSuggestionsResult(
                    YandexT9ProtoModels.SuggestionsResult.empty()));
            fakeOps.routedResponses.put("ru:" + ruExpected, YandexT9ProtoModels.encodeGetSuggestionsResult(
                    new YandexT9ProtoModels.SuggestionsResult(
                            Collections.singletonList(
                                    new YandexT9ProtoModels.SuggestionItem(ruExpected, 1, "main", null)),
                            false, null, false)));
            String probe = ruExpected + ruExpected.charAt(ruExpected.length() - 1);
            fakeOps.routedResponses.put("ru:" + probe, YandexT9ProtoModels.encodeGetSuggestionsResult(
                    new YandexT9ProtoModels.SuggestionsResult(
                            Collections.singletonList(
                                    new YandexT9ProtoModels.SuggestionItem(ruExpected, 1, "main", null)),
                            true, null, false)));

            // Tap exact RU key centers for ruExpected while active keyboard is EN!
            List<YandexT9ProtoModels.TouchPoint> ruTapPoints = buildTapPointsForKeys(ruKeys, ruExpected);
            YandexT9ProtoModels.SuggestionsResult res = engine.querySuggestions(
                    "en", enTyped, ruTapPoints,
                    Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
            assertTrue("Spatial disambiguation must promote " + enTyped + " -> " + ruExpected,
                    res.willAutocorrect);
            assertEquals("Spatial disambiguation failed for " + enTyped,
                    ruExpected, res.suggestions.get(0).text);
            RecordedQuery compQuery = findLastRecordedQuery(fakeOps, "ru", ruExpected);
            assertNotNull("Expected direct Tier 1 projection to " + ruExpected, compQuery);
            assertEquals(enTyped.length(), compQuery.pointCount);
        }

        engine.release();
    }

    @Test
    public void outOfBandAndMisalignedTouchPointsFallBackToTier2WithEmptyPoints() throws Exception {
        TestFixture fixture = createFixture(true, true, true);
        FakeNativeOps fakeOps = fixture.ops;
        YandexT9Engine engine = fixture.engine;

        int[] rowYs = {594, 733, 870};
        int[] rowHs = {114, 113, 114};
        List<YandexT9ProtoModels.KeyRect> enKeys = buildMobileKeys("en", 1080, rowYs, rowHs);
        List<YandexT9ProtoModels.KeyRect> ruKeys = buildMobileKeys("ru", 1080, rowYs, rowHs);
        engine.updateKeyboardLayout("en", "en_1080x1216", 1080, 1216, 93, 114, enKeys);
        engine.updateKeyboardLayout("ru", "ru_1080x1216", 1080, 1216, 84, 114, ruKeys);

        fakeOps.routedResponses.put("en:fgvstb", YandexT9ProtoModels.encodeGetSuggestionsResult(
                YandexT9ProtoModels.SuggestionsResult.empty()));
        fakeOps.routedResponses.put("ru:привет", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("привет", 1, "main", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("ru:приветт", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("привет", 1, "main", null)),
                        true, null, false)));

        // 1. Out-of-band Y (number row y=500 < letterTop - 0.35*114 = 554.1) aborts Tier 1 -> Tier 2 with 0 points
        List<YandexT9ProtoModels.TouchPoint> outOfBandY = new ArrayList<>(buildTapPointsForKeys(enKeys, "fgvstb"));
        outOfBandY.set(2, new YandexT9ProtoModels.TouchPoint(540, 500, 160, 0));
        fakeOps.recordedQueries.clear();
        YandexT9ProtoModels.SuggestionsResult oobYRes = engine.querySuggestions(
                "en", "fgvstb", outOfBandY,
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertTrue(oobYRes.willAutocorrect);
        assertEquals("привет", oobYRes.suggestions.get(0).text);
        RecordedQuery oobYComp = findLastRecordedQuery(fakeOps, "ru", "привет");
        assertNotNull(oobYComp);
        assertEquals("Out-of-band Y must fall back to Tier 2 with empty points", 0, oobYComp.pointCount);
        RecordedQuery oobYProbe = findLastRecordedQuery(fakeOps, "ru", "приветт");
        assertNotNull(oobYProbe);
        assertEquals("Tier 2 probe must also pass empty points", 0, oobYProbe.pointCount);

        // 2. Out-of-band X (x = -100 < -0.25*84) also aborts Tier 1 -> Tier 2 with 0 points
        List<YandexT9ProtoModels.TouchPoint> outOfBandX = new ArrayList<>(buildTapPointsForKeys(enKeys, "fgvstb"));
        outOfBandX.set(0, new YandexT9ProtoModels.TouchPoint(-100, 790, 0, 0));
        fakeOps.recordedQueries.clear();
        YandexT9ProtoModels.SuggestionsResult oobXRes = engine.querySuggestions(
                "en", "fgvstb", outOfBandX,
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertTrue(oobXRes.willAutocorrect);
        assertEquals("привет", oobXRes.suggestions.get(0).text);
        assertEquals(0, findLastRecordedQuery(fakeOps, "ru", "привет").pointCount);

        // 3. Misaligned point count (2 points for 6-char "fgvstb") drops points for BOTH primary and companion!
        List<YandexT9ProtoModels.TouchPoint> misaligned = Arrays.asList(
                new YandexT9ProtoModels.TouchPoint(430, 790, 0, 0),
                new YandexT9ProtoModels.TouchPoint(540, 790, 80, 0)
        );
        fakeOps.recordedQueries.clear();
        YandexT9ProtoModels.SuggestionsResult misRes = engine.querySuggestions(
                "en", "fgvstb", misaligned,
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertTrue(misRes.willAutocorrect);
        assertEquals("привет", misRes.suggestions.get(0).text);
        assertEquals("Misaligned tap points must NOT be passed to primary JNI query",
                0, findLastRecordedQuery(fakeOps, "en", "fgvstb").pointCount);
        assertEquals("Misaligned tap points must NOT be passed to companion JNI query",
                0, findLastRecordedQuery(fakeOps, "ru", "привет").pointCount);

        engine.release();
    }

    @Test
    public void dimensionMismatchRejectsStaleCompanionAndReleasesSynthesizedHandles()
            throws Exception {
        TestFixture fixture = createFixture(true, true, true);
        FakeNativeOps fakeOps = fixture.ops;
        YandexT9Engine engine = fixture.engine;

        // 1. Observe RU in portrait (1080x1216, number row ON: letter rows 594, 733, 871)
        List<YandexT9ProtoModels.KeyRect> ruPortrait =
                buildMobileKeys("ru", 1080, new int[]{594, 733, 871}, new int[]{114, 113, 113});
        engine.updateKeyboardLayout("ru", "ru_port_num", 1080, 1216, 84, 113, ruPortrait);
        long ruPortraitHandle = fakeOps.createdProximityHandles.get(0);

        // 2. Rotate to landscape EN (2200x520) -> stale portrait RU MUST NOT be reused!
        List<YandexT9ProtoModels.KeyRect> enLandscape =
                buildMobileKeys("en", 2200, new int[]{40, 180, 320}, new int[]{120, 120, 120});
        engine.updateKeyboardLayout("en", "en_land", 2200, 520, 187, 120, enLandscape);
        long enLandscapeHandle = fakeOps.createdProximityHandles.get(1);

        YandexT9Engine.CompanionResolution landComp = engine.resolveCompanionLayoutForTest("en", "ru");
        assertNotNull(landComp);
        assertFalse("Portrait RU must not be borrowed in landscape EN", landComp.borrowedFromPrimaryCache);
        assertTrue("Synthesized landscape RU handle must differ from portrait RU handle",
                landComp.proximityHandle != ruPortraitHandle && landComp.proximityHandle != 0L);
        assertEquals(2200, landComp.geometry.width);
        assertEquals(520, landComp.geometry.height);
        assertEquals(40, landComp.geometry.letterTop);
        assertEquals(440, landComp.geometry.letterBottom);
        long synthLandHandle = landComp.proximityHandle;

        // Repeated resolution with same EN geometry hits companion cache without creating a new handle.
        YandexT9Engine.CompanionResolution landComp2 = engine.resolveCompanionLayoutForTest("en", "ru");
        assertNotNull(landComp2);
        assertEquals(synthLandHandle, landComp2.proximityHandle);
        assertEquals(3, fakeOps.createdProximityHandles.size());

        // 3. Return to portrait 1080x1216 EN, but with number row OFF (letter band shifted up 128px):
        //    Updating EN must release old landscape EN AND old synthesized landscape en->ru handle!
        List<YandexT9ProtoModels.KeyRect> enPortraitNoNum =
                buildMobileKeys("en", 1080, new int[]{466, 605, 743}, new int[]{114, 113, 113});
        engine.updateKeyboardLayout("en", "en_port_nonum", 1080, 1216, 93, 113, enPortraitNoNum);
        assertTrue(fakeOps.releasedProximityHandles.contains(enLandscapeHandle));
        assertTrue("Updating EN geometry must release superseded synthesized en->ru handle",
                fakeOps.releasedProximityHandles.contains(synthLandHandle));

        // Stale RU still has letterTop=594 vs EN letterTop=466 (128px > 5% of 1216 = 60.8px) -> rejected!
        YandexT9Engine.CompanionResolution shiftComp = engine.resolveCompanionLayoutForTest("en", "ru");
        assertNotNull(shiftComp);
        assertFalse("Number-row Y-band shift must reject stale RU cache",
                shiftComp.borrowedFromPrimaryCache);
        assertEquals(466, shiftComp.geometry.letterTop);
        long synthShiftHandle = shiftComp.proximityHandle;
        assertTrue(synthShiftHandle != ruPortraitHandle && synthShiftHandle != synthLandHandle);

        // 4. Now observe matching portrait RU (number row OFF, letter rows 466, 605, 743):
        //    Must release old ruPortraitHandle AND immediately free synthShiftHandle so Path A takes over!
        List<YandexT9ProtoModels.KeyRect> ruPortraitNoNum =
                buildMobileKeys("ru", 1080, new int[]{466, 605, 743}, new int[]{114, 113, 113});
        engine.updateKeyboardLayout("ru", "ru_port_nonum", 1080, 1216, 84, 113, ruPortraitNoNum);
        assertTrue(fakeOps.releasedProximityHandles.contains(ruPortraitHandle));
        assertTrue("Observing compatible RU must immediately evict & release synthesized en->ru handle",
                fakeOps.releasedProximityHandles.contains(synthShiftHandle));

        YandexT9Engine.CompanionResolution warmComp = engine.resolveCompanionLayoutForTest("en", "ru");
        assertNotNull(warmComp);
        assertTrue("Compatible observed RU must now be borrowed via Path A",
                warmComp.borrowedFromPrimaryCache);

        // 5. release() releases all remaining primary handles cleanly with zero leaks & zero double-frees!
        engine.release();
        assertEquals(fakeOps.createdProximityHandles.size(), fakeOps.releasedProximityHandles.size());
        assertEquals(new HashSet<>(fakeOps.createdProximityHandles),
                new HashSet<>(fakeOps.releasedProximityHandles));
    }

    @Test
    public void unsupportedLocalePairFailsClosedWithoutFabricatingGrid() throws Exception {
        TestFixture fixture = createFixtureWithLanguages(Arrays.asList("uk", "en"), true);
        FakeNativeOps fakeOps = fixture.ops;
        YandexT9Engine engine = fixture.engine;

        // Sync Ukrainian 3-row layout WITHOUT observing English
        List<YandexT9ProtoModels.KeyRect> ukKeys = buildMobileKeys(
                "ru", 1080, new int[]{594, 733, 871}, new int[]{114, 113, 113});
        engine.updateKeyboardLayout("uk", "uk_mobile", 1080, 1216, 84, 113, ukKeys);
        assertEquals(1, fakeOps.createdProximityHandles.size());

        // Path B must fail closed for uk <-> en without compatible observed geometry
        assertNull("Unsupported locale pair uk->en must NOT synthesize a companion grid",
                engine.resolveCompanionLayoutForTest("uk", "en"));
        assertEquals("No companion proximity handle may be created for unsupported pair",
                1, fakeOps.createdProximityHandles.size());

        // Even with dimension-mismatched EN observed, uk->en must STILL fail closed (never synthesize)
        List<YandexT9ProtoModels.KeyRect> enLandscape =
                buildMobileKeys("en", 2200, new int[]{40, 180, 320}, new int[]{120, 120, 120});
        engine.updateKeyboardLayout("en", "en_land", 2200, 520, 187, 120, enLandscape);
        assertNull("Dimension-mismatched uk->en must fail closed without fabricating grid",
                engine.resolveCompanionLayoutForTest("uk", "en"));
        assertEquals(2, fakeOps.createdProximityHandles.size());

        // Static canonical remapper also fails closed for non-ru/en pairs
        assertNull(YandexT9Engine.remapCrossLayout("привіт", "uk", "en"));
        assertNull(YandexT9Engine.remapCrossLayout("hello", "en", "uk"));
        assertNull(YandexT9Engine.remapCrossLayout("hallo", "de", "en"));

        engine.release();
        assertEquals(2, fakeOps.releasedProximityHandles.size());
    }

    @Test
    public void mobileGeometryProjectionMatchesCanonicalTableAndHandlesStretchedOuterKeys()
            throws Exception {
        int[] rowYs = {594, 733, 870};
        int[] rowHs = {114, 113, 114};
        List<YandexT9ProtoModels.KeyRect> enKeys = buildMobileKeys("en", 1080, rowYs, rowHs);
        List<YandexT9ProtoModels.KeyRect> ruKeys =
                buildMobileKeys("ru", 1080, new int[]{594, 733, 871}, new int[]{114, 113, 113});

        YandexT9Engine.CachedLayoutGeometry enGeom = new YandexT9Engine.CachedLayoutGeometry(
                "en_1080x1216", 1080, 1216, 93, 114, 1, enKeys);
        YandexT9Engine.CachedLayoutGeometry ruGeom = new YandexT9Engine.CachedLayoutGeometry(
                "ru_1080x1216", 1080, 1216, 84, 113, 2, ruKeys);

        // 1. 100% parity between geometric key-center projection and canonical static table
        String allEn = "qwertyuiopasdfghjklzxcvbnm";
        assertEquals(
                YandexT9Engine.remapCrossLayout(allEn, "en", "ru"),
                YandexT9Engine.projectKeyCentersOntoGeometry(allEn, enGeom, ruGeom));
        String allRu = "йцукеёнгшщзхфывапролджэячсмитьъбю";
        assertEquals(
                YandexT9Engine.remapCrossLayout(allRu, "ru", "en"),
                YandexT9Engine.projectKeyCentersOntoGeometry(allRu, ruGeom, enGeom));

        // 2. Stretched outer SoftKeyViews (e.g. Gboard stretching 'a' to x=0 and 'l' to x=1080)
        //    must still project RU ф/ы -> a, в -> s, д -> k, ж/э -> l without key.width bias!
        List<YandexT9ProtoModels.KeyRect> stretchedEnKeys = new ArrayList<>(enKeys.size());
        for (YandexT9ProtoModels.KeyRect k : enKeys) {
            if (k.charCode == 'a') {
                stretchedEnKeys.add(new YandexT9ProtoModels.KeyRect(
                        0, k.y, k.x + k.width, k.height, k.charCode, null));
            } else if (k.charCode == 'l') {
                stretchedEnKeys.add(new YandexT9ProtoModels.KeyRect(
                        k.x, k.y, 1080 - k.x, k.height, k.charCode, null));
            } else {
                stretchedEnKeys.add(k);
            }
        }
        YandexT9Engine.CachedLayoutGeometry stretchedEnGeom =
                new YandexT9Engine.CachedLayoutGeometry(
                        "en_stretched", 1080, 1216, 93, 114, 3, stretchedEnKeys);
        assertEquals("aaskll",
                YandexT9Engine.projectKeyCentersOntoGeometry("фывджэ", ruGeom, stretchedEnGeom));
        assertEquals("a", YandexT9Engine.projectKeyCentersOntoGeometry("ф", ruGeom, stretchedEnGeom));
        assertEquals("a", YandexT9Engine.projectKeyCentersOntoGeometry("ы", ruGeom, stretchedEnGeom));
        assertEquals("s", YandexT9Engine.projectKeyCentersOntoGeometry("в", ruGeom, stretchedEnGeom));
        assertEquals("k", YandexT9Engine.projectKeyCentersOntoGeometry("д", ruGeom, stretchedEnGeom));
        assertEquals("l", YandexT9Engine.projectKeyCentersOntoGeometry("ж", ruGeom, stretchedEnGeom));
        assertEquals("l", YandexT9Engine.projectKeyCentersOntoGeometry("э", ruGeom, stretchedEnGeom));

        // Reverse direction (stretched EN -> RU Tier 2): outer stretched 'a'/'l' must NOT shift
        // centers outward into RU 'ф'/'э' — must keep 100% parity with unstretched mobile table!
        assertEquals(
                YandexT9Engine.remapCrossLayout(allEn, "en", "ru"),
                YandexT9Engine.projectKeyCentersOntoGeometry(allEn, stretchedEnGeom, ruGeom));
        assertEquals("ыж", YandexT9Engine.projectKeyCentersOntoGeometry("al", stretchedEnGeom, ruGeom));
        assertEquals("жить", YandexT9Engine.projectKeyCentersOntoGeometry("lvbn", stretchedEnGeom, ruGeom));
        assertEquals("был", YandexT9Engine.projectKeyCentersOntoGeometry("maj", stretchedEnGeom, ruGeom));
        assertEquals("быть", YandexT9Engine.projectKeyCentersOntoGeometry("mabn", stretchedEnGeom, ruGeom));
        assertEquals("пожалуйста",
                YandexT9Engine.projectKeyCentersOntoGeometry("fhldjeqxbd", stretchedEnGeom, ruGeom));

        // 3. Real-world borderline RU->EN tap ("оуээз" where user aimed at EN 'l') and touchless
        //    Fgvsrb -> Привкт -> 1-edit companion typo autocorrect -> Привет
        TestFixture fixture = createFixture(true, true, true);
        FakeNativeOps fakeOps = fixture.ops;
        YandexT9Engine engine = fixture.engine;
        engine.updateKeyboardLayout("en", "en_1080x1216", 1080, 1216, 93, 114, enKeys);
        engine.updateKeyboardLayout("ru", "ru_1080x1216", 1080, 1216, 84, 113, ruKeys);

        fakeOps.routedResponses.put("ru:оуээз", YandexT9ProtoModels.encodeGetSuggestionsResult(
                YandexT9ProtoModels.SuggestionsResult.empty()));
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

        List<YandexT9ProtoModels.TouchPoint> helloPoints = buildTapPointsForKeys(enKeys, "hello");
        YandexT9ProtoModels.SuggestionsResult borderlineHello = engine.querySuggestions(
                "ru", "оуээз", helloPoints,
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertTrue(borderlineHello.willAutocorrect);
        assertEquals("hello", borderlineHello.suggestions.get(0).text);

        // Touchless Fgvsrb -> Tier 2 maps r->к ("Привкт") -> companion 1-edit typo autocorrects to "Привет"
        fakeOps.routedResponses.put("en:fgvsrb", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("Fgvstk", 1, "main", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("ru:привкт", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("привет", 1, "main", null)),
                        true, null, false)));
        YandexT9ProtoModels.SuggestionsResult touchlessFgvsrb = engine.querySuggestions(
                "en", "Fgvsrb", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                Collections.<String>emptyList(), true, "", "org.telegram.messenger", false);
        assertTrue("Touchless Fgvsrb -> Привкт must still autocorrect to Привет via 1-edit typo path",
                touchlessFgvsrb.willAutocorrect);
        assertEquals("Привет", touchlessFgvsrb.suggestions.get(0).text);

        engine.release();
    }

    @Test
    public void oneHandedHorizontalOffsetRejectsOppositeSideCacheAndSynthesizesAlignedGrid()
            throws Exception {
        TestFixture fixture = createFixture(true, true, true);
        FakeNativeOps fakeOps = fixture.ops;
        YandexT9Engine engine = fixture.engine;

        int[] rowYs = {594, 733, 870};
        int[] rowHs = {114, 113, 114};
        // Left-docked RU ([0..860] inside 1080px view) vs Right-docked EN ([220..1080] inside 1080px view)
        List<YandexT9ProtoModels.KeyRect> ruLeftDocked =
                buildMobileKeysInSpan("ru", 0f, 860f, rowYs, rowHs);
        List<YandexT9ProtoModels.KeyRect> enRightDocked =
                buildMobileKeysInSpan("en", 220f, 860f, rowYs, rowHs);
        List<YandexT9ProtoModels.KeyRect> ruRightDocked =
                buildMobileKeysInSpan("ru", 220f, 860f, rowYs, rowHs);

        engine.updateKeyboardLayout("ru", "ru_1h_left", 1080, 1216, 66, 113, ruLeftDocked);
        engine.updateKeyboardLayout("en", "en_1h_right", 1080, 1216, 73, 114, enRightDocked);

        // Opposite-side one-handed cache MUST be rejected by isGeometryCompatible -> Path B synthesizes
        // aligned right-docked RU keys inside [220..1080]!
        YandexT9Engine.CompanionResolution rightComp = engine.resolveCompanionLayoutForTest("en", "ru");
        assertNotNull(rightComp);
        assertFalse("Left-docked RU must not be borrowed for right-docked EN",
                rightComp.borrowedFromPrimaryCache);
        assertTrue("Synthesized right-docked RU must align with right-docked horizontal span",
                rightComp.geometry.letterLeft >= 220 && rightComp.geometry.letterRight <= 1080);

        fakeOps.routedResponses.put("en:fgvsrb", YandexT9ProtoModels.encodeGetSuggestionsResult(
                YandexT9ProtoModels.SuggestionsResult.empty()));
        fakeOps.routedResponses.put("ru:привет", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("привет", 1, "main", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("ru:приветт", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("привет", 1, "main", null)),
                        true, null, false)));

        // Right-docked RU tap coordinates for "Привет" project directly onto synthesized right-docked RU
        List<YandexT9ProtoModels.TouchPoint> rightDockedPrivetTaps =
                buildTapPointsForKeys(ruRightDocked, "привет");
        YandexT9ProtoModels.SuggestionsResult res = engine.querySuggestions(
                "en", "Fgvsrb", rightDockedPrivetTaps,
                Collections.<String>emptyList(), true, "", "org.telegram.messenger", false);
        assertTrue(res.willAutocorrect);
        assertEquals("Привет", res.suggestions.get(0).text);
        RecordedQuery compQuery = findLastRecordedQuery(fakeOps, "ru", "Привет");
        assertNotNull(compQuery);
        assertEquals(6, compQuery.pointCount);

        // Tap inside the empty left gutter (x = 50) of right-docked keyboard aborts Tier 1 to Tier 2
        List<YandexT9ProtoModels.TouchPoint> gutterTaps = new ArrayList<>(rightDockedPrivetTaps);
        gutterTaps.set(0, new YandexT9ProtoModels.TouchPoint(50, 790, 0, 0));
        fakeOps.routedResponses.put("ru:привкт", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("привет", 1, "main", null)),
                        true, null, false)));
        fakeOps.recordedQueries.clear();
        YandexT9ProtoModels.SuggestionsResult gutterRes = engine.querySuggestions(
                "en", "Fgvsrb", gutterTaps,
                Collections.<String>emptyList(), true, "", "org.telegram.messenger", false);
        assertTrue(gutterRes.willAutocorrect);
        assertEquals("Привет", gutterRes.suggestions.get(0).text);
        RecordedQuery gutterComp = findLastRecordedQuery(fakeOps, "ru", "Привкт");
        assertNotNull("Left-gutter tap must fall back from Tier 1 to Tier 2", gutterComp);
        assertEquals(0, gutterComp.pointCount);

        engine.release();
        assertEquals(fakeOps.createdProximityHandles.size(), fakeOps.releasedProximityHandles.size());
    }

    @Test
    public void degenerateGridAccentedInputAndLazyPrimaryProbeInvariants() throws Exception {
        TestFixture fixture = createFixture(true, true, true);
        FakeNativeOps fakeOps = fixture.ops;
        YandexT9Engine engine = fixture.engine;

        // 1. Degenerate 3-key/3-row partial layout must fail closed without fabricating a 31-key grid
        List<YandexT9ProtoModels.KeyRect> broken3Keys = Arrays.asList(
                new YandexT9ProtoModels.KeyRect(10, 594, 90, 114, 'q', null),
                new YandexT9ProtoModels.KeyRect(60, 733, 90, 113, 'a', null),
                new YandexT9ProtoModels.KeyRect(160, 870, 90, 114, 'z', null)
        );
        engine.updateKeyboardLayout("en", "en_broken_3keys", 1080, 1216, 90, 114, broken3Keys);
        assertNull("Degenerate 3-key layout must fail closed in Path B",
                engine.resolveCompanionLayoutForTest("en", "ru"));
        assertEquals(1, fakeOps.createdProximityHandles.size());

        // 2. Sync real EN layout (RU NOT synced -> tests accented fail-closed AND lazy primary probe)
        int[] rowYs = {594, 733, 870};
        int[] rowHs = {114, 113, 114};
        List<YandexT9ProtoModels.KeyRect> enKeys = buildMobileKeys("en", 1080, rowYs, rowHs);
        engine.updateKeyboardLayout("en", "en_1080x1216", 1080, 1216, 93, 114, enKeys);
        long enPrimaryHandle = fakeOps.createdProximityHandles.get(1);

        // Accented EN word "café" WITH 4 aligned touch points must fail closed and NEVER query RU
        fakeOps.routedResponses.put("en:café", YandexT9ProtoModels.encodeGetSuggestionsResult(
                YandexT9ProtoModels.SuggestionsResult.empty()));
        List<YandexT9ProtoModels.TouchPoint> cafePoints = buildTapPointsForKeys(enKeys, "cafe");
        fakeOps.recordedQueries.clear();
        YandexT9ProtoModels.SuggestionsResult cafeRes = engine.querySuggestions(
                "en", "café", cafePoints,
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertTrue(cafeRes.suggestions.isEmpty());
        assertEquals("Accented token must fail closed before querying companion RU",
                1, fakeOps.recordedQueries.size());

        // 3. Lazy primary membership probe must forward enPrimaryHandle and alignedPoints (extended +1)
        //    even when companion fell back to Tier 2 (e.g. out-of-band point for companion or unsynced).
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
        fakeOps.routedResponses.put("ru:рще", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Arrays.asList(
                                new YandexT9ProtoModels.SuggestionItem("рще", 0, "", null),
                                new YandexT9ProtoModels.SuggestionItem("рщенок", 1, "main", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("ru:рщее", YandexT9ProtoModels.encodeGetSuggestionsResult(
                YandexT9ProtoModels.SuggestionsResult.empty()));

        List<YandexT9ProtoModels.TouchPoint> gitPoints = new ArrayList<>(buildTapPointsForKeys(enKeys, "git"));
        // Push one point out-of-band so companion Tier 1 falls back to Tier 2 (companionPoints = empty),
        // verifying lazy primary probe STILL uses primary alignedPoints (3 -> 4) & enPrimaryHandle!
        gitPoints.set(0, new YandexT9ProtoModels.TouchPoint(540, 400, 0, 0));
        fakeOps.recordedQueries.clear();
        YandexT9ProtoModels.SuggestionsResult gitRes = engine.querySuggestions(
                "en", "git", gitPoints,
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertFalse(gitRes.willAutocorrect);
        assertEquals("git", gitRes.suggestions.get(0).text);
        RecordedQuery compQuery = findLastRecordedQuery(fakeOps, "ru", "рще");
        assertNotNull(compQuery);
        assertEquals("Out-of-band point must force Tier 2 empty companionPoints", 0, compQuery.pointCount);
        RecordedQuery primaryProbe = findLastRecordedQuery(fakeOps, "en", "gitt");
        assertNotNull("Lazy primary probe must execute for bare-echo active word", primaryProbe);
        assertEquals("Lazy primary probe must use primaryProximityHandle",
                enPrimaryHandle, primaryProbe.proximityHandle);
        assertEquals("Lazy primary probe must keep primary alignedPoints (3 + 1 extended)",
                4, primaryProbe.pointCount);

        engine.release();
        assertEquals(fakeOps.createdProximityHandles.size(), fakeOps.releasedProximityHandles.size());
    }

    @Test
    public void edgeTouchingRowsPreventCrossRowSnappingAndSplitOrFourRowLayoutsFailClosed()
            throws Exception {
        // 1. Real Android Gboard SoftKeyViews touch vertically edge-to-edge (0px row gap):
        //    Row 1: [582..720], Row 2: [720..858], Row 3: [858..996] (h=138).
        int[] touchRowYs = {582, 720, 858};
        int[] touchRowHs = {138, 138, 138};
        List<YandexT9ProtoModels.KeyRect> enEdgeTouching =
                buildMobileKeys("en", 1080, touchRowYs, touchRowHs);
        YandexT9Engine.CachedLayoutGeometry enTouchingGeom =
                new YandexT9Engine.CachedLayoutGeometry(
                        "en_touching", 1080, 1216, 91, 138, 11, enEdgeTouching);

        // Taps clearly inside Row 3 (я/ю) and Row 2 (ф/э) near the top edge MUST stay in their row
        // rather than snapping UP into Row 2 (a/l) or Row 1 (q/p) due to EN horizontal indentation!
        List<YandexT9ProtoModels.TouchPoint> outerCornerTaps = Arrays.asList(
                new YandexT9ProtoModels.TouchPoint(135, 870, 0, 0),   // RU Row 3 я -> EN Row 3 z
                new YandexT9ProtoModels.TouchPoint(945, 870, 80, 0),  // RU Row 3 ю -> EN Row 3 m
                new YandexT9ProtoModels.TouchPoint(20, 735, 160, 0),  // RU Row 2 ф -> EN Row 2 a
                new YandexT9ProtoModels.TouchPoint(1060, 735, 240, 0) // RU Row 2 э -> EN Row 2 l
        );
        assertEquals("zmal",
                YandexT9Engine.projectTouchPointsOntoGeometry("яюфэ", outerCornerTaps, enTouchingGeom));

        // 2. 4-row alphabetic keyboard (4 substantial rows >= 5 keys each) MUST fail closed and
        //    never be truncated into a fake 3-row grid; whereas a 3-row grid + 1 stray bottom key
        //    still detects the 3 real letter rows without corrupting letterBottom!
        List<YandexT9ProtoModels.KeyRect> fourRowKeys = new ArrayList<>(40);
        String[] fourRows = {"әіңғүұқөһ", "йцукенгшщзх", "фывапролджэ", "ячсмитьбю"};
        int[] fourYs = {450, 594, 733, 871};
        for (int r = 0; r < 4; r++) {
            int n = fourRows[r].length();
            int pitch = 1060 / n;
            int w = Math.round(pitch * 0.85f);
            for (int i = 0; i < n; i++) {
                fourRowKeys.add(new YandexT9ProtoModels.KeyRect(
                        10 + i * pitch, fourYs[r], w, 113, fourRows[r].charAt(i), null));
            }
        }
        YandexT9Engine.CachedLayoutGeometry fourRowGeom = new YandexT9Engine.CachedLayoutGeometry(
                "four_row", 1080, 1216, 84, 113, 12, fourRowKeys);
        assertFalse("4-row keyboard must NOT pass hasValidThreeRowLetterGrid",
                YandexT9Engine.hasValidThreeRowLetterGrid(fourRowGeom));
        assertEquals(4, fourRowGeom.letterRows.size());

        List<YandexT9ProtoModels.KeyRect> threeRowsPlusNoise =
                new ArrayList<>(buildMobileKeys("ru", 1080, new int[]{594, 733, 871}, new int[]{114, 113, 113}));
        threeRowsPlusNoise.add(new YandexT9ProtoModels.KeyRect(500, 1020, 80, 110, 'ё', null));
        YandexT9Engine.CachedLayoutGeometry noisyGeom = new YandexT9Engine.CachedLayoutGeometry(
                "ru_noisy", 1080, 1216, 84, 113, 13, threeRowsPlusNoise);
        assertTrue("Single stray noise key must not invalidate a real 3-row grid",
                YandexT9Engine.hasValidThreeRowLetterGrid(noisyGeom));
        assertEquals("Noise key must not inflate letterBottom", 984, noisyGeom.letterBottom);

        // 3. Split-tablet keyboard (two separated halves with 680px center gap):
        //    (a) Cold-start Path B fails closed without fabricating a bogus unified grid.
        //    (b) Unified landscape RU is rejected by isGeometryCompatible (split != unified).
        //    (c) Observed compatible split RU is borrowed via Path A and projects cleanly!
        TestFixture fixture = createFixture(true, true, true);
        FakeNativeOps fakeOps = fixture.ops;
        YandexT9Engine engine = fixture.engine;

        int[] landYs = {40, 180, 320};
        int[] landHs = {120, 120, 120};
        List<YandexT9ProtoModels.KeyRect> enSplit = buildSplitMobileKeys("en", 2200, 680, landYs, landHs);
        List<YandexT9ProtoModels.KeyRect> ruUnified = buildMobileKeys("ru", 2200, landYs, landHs);
        List<YandexT9ProtoModels.KeyRect> ruSplit = buildSplitMobileKeys("ru", 2200, 680, landYs, landHs);

        engine.updateKeyboardLayout("en", "en_split_2200x520", 2200, 520, 130, 120, enSplit);
        assertEquals(1, fakeOps.createdProximityHandles.size());
        assertNull("Split-tablet cold start must fail closed instead of synthesizing unified grid",
                engine.resolveCompanionLayoutForTest("en", "ru"));
        assertEquals("No companion proximity handle may be synthesized for split tablet",
                1, fakeOps.createdProximityHandles.size());

        engine.updateKeyboardLayout("ru", "ru_unified_2200x520", 2200, 520, 170, 120, ruUnified);
        assertNull("Split EN must reject unified RU cache as incompatible",
                engine.resolveCompanionLayoutForTest("en", "ru"));
        assertEquals(2, fakeOps.createdProximityHandles.size());

        engine.updateKeyboardLayout("ru", "ru_split_2200x520", 2200, 520, 120, 120, ruSplit);
        YandexT9Engine.CompanionResolution splitBorrow = engine.resolveCompanionLayoutForTest("en", "ru");
        assertNotNull("Observed compatible split RU must be borrowed via Path A", splitBorrow);
        assertTrue(splitBorrow.borrowedFromPrimaryCache);
        assertEquals("привет", YandexT9Engine.projectTouchPointsOntoGeometry(
                "fgvstb", buildTapPointsForKeys(ruSplit, "привет"), splitBorrow.geometry));

        engine.release();
        assertEquals(fakeOps.createdProximityHandles.size(), fakeOps.releasedProximityHandles.size());
    }

    @Test
    public void classifyPrimaryMatchProtectsPrefixCompletionsAndShortAbbreviationsWithoutRegressingFgvsrb()
            throws Exception {
        TestFixture fixture = createFixture(true, true, true);
        FakeNativeOps fakeOps = fixture.ops;
        YandexT9Engine engine = fixture.engine;

        int[] rowYs = {594, 733, 870};
        int[] rowHs = {114, 113, 114};
        List<YandexT9ProtoModels.KeyRect> enKeys = buildMobileKeys("en", 1080, rowYs, rowHs);
        engine.updateKeyboardLayout("en", "en_1080x1216", 1080, 1216, 93, 114, enKeys);

        // 1. Strict prefix completion with 0 vowels ("chkd" -> ["chkdsk"] and bare echo +
        //    completion ["chkd", "chkdsk"], additionalForms=[]): must stay EN and NOT be
        //    hijacked to RU "мода" (mobile projection of "chkd").
        assertEquals("мода", YandexT9Engine.remapCrossLayout("chkd", "en", "ru"));
        fakeOps.routedResponses.put("en:chkd", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("chkdsk", 1, "main", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("ru:мода", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem(
                                        "мода", 1, "main", Collections.singletonList("моды"))),
                        false, null, false)));
        fakeOps.recordedQueries.clear();
        YandexT9ProtoModels.SuggestionsResult chkdRes = engine.querySuggestions(
                "en", "chkd", buildTapPointsForKeys(enKeys, "chkd"),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertFalse("Strict 0-vowel prefix completion must not autocorrect to companion",
                chkdRes.willAutocorrect);
        assertEquals("chkdsk", chkdRes.suggestions.get(0).text);
        assertEquals("Protected primary prefix completion must issue only the primary EN query",
                1, fakeOps.recordedQueries.size());
        assertEquals("en", fakeOps.recordedQueries.get(0).locale);

        fakeOps.routedResponses.put("en:chkd", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Arrays.asList(
                                new YandexT9ProtoModels.SuggestionItem("chkd", 0, "", null),
                                new YandexT9ProtoModels.SuggestionItem("chkdsk", 1, "main", null)),
                        false, null, false)));
        fakeOps.recordedQueries.clear();
        YandexT9ProtoModels.SuggestionsResult chkdWithEchoRes = engine.querySuggestions(
                "en", "chkd", buildTapPointsForKeys(enKeys, "chkd"),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertFalse("Bare echo + strict 0-vowel prefix completion must stay EN",
                chkdWithEchoRes.willAutocorrect);
        assertEquals("chkd", chkdWithEchoRes.suggestions.get(0).text);
        assertEquals(1, fakeOps.recordedQueries.size());
        assertEquals("en", fakeOps.recordedQueries.get(0).locale);

        // 2. Strict prefix completion with >=6 consecutive consonants ("latchstrin" -> ["latchstring"],
        //    additionalForms=[]): must stay EN even though isPlausibleTargetWord rejects 6-consonant runs.
        assertFalse(YandexT9Engine.isPlausibleTargetWord("latchstring", "en"));
        String latchRu = YandexT9Engine.remapCrossLayout("latchstrin", "en", "ru");
        assertNotNull(latchRu);
        fakeOps.routedResponses.put("en:latchstrin", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("latchstring", 1, "main", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("ru:" + latchRu, YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem(
                                        latchRu, 1, "main", Collections.singletonList(latchRu + "а"))),
                        false, null, false)));
        fakeOps.recordedQueries.clear();
        YandexT9ProtoModels.SuggestionsResult latchRes = engine.querySuggestions(
                "en", "latchstrin", buildTapPointsForKeys(enKeys, "latchstrin"),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertFalse(latchRes.willAutocorrect);
        assertEquals("latchstring", latchRes.suggestions.get(0).text);
        assertEquals("Protected long consonant-cluster prefix must issue only the primary EN query",
                1, fakeOps.recordedQueries.size());
        assertEquals("en", fakeOps.recordedQueries.get(0).locale);

        // 3. 5-char 1-edit and 6-char 2-edit prefix-4 typos of uninflected 0-vowel short
        //    abbreviations (len <= 4): "https" -> ["http"], "ctrrl" -> ["ctrl"], and
        //    "httpss" -> ["http"] must stay protected as PRIMARY_MATCH_STRONG_REAL.
        String[][] abbrevCases = {{"https", "http"}, {"ctrrl", "ctrl"}, {"httpss", "http"}};
        for (int i = 0; i < abbrevCases.length; i++) {
            String typo = abbrevCases[i][0];
            String abbrev = abbrevCases[i][1];
            String compWord = YandexT9Engine.remapCrossLayout(typo, "en", "ru");
            assertNotNull(compWord);
            fakeOps.routedResponses.put("en:" + typo, YandexT9ProtoModels.encodeGetSuggestionsResult(
                    new YandexT9ProtoModels.SuggestionsResult(
                            Collections.singletonList(
                                    new YandexT9ProtoModels.SuggestionItem(abbrev, 1, "main", null)),
                            false, null, false)));
            fakeOps.routedResponses.put("ru:" + compWord, YandexT9ProtoModels.encodeGetSuggestionsResult(
                    new YandexT9ProtoModels.SuggestionsResult(
                            Collections.singletonList(
                                    new YandexT9ProtoModels.SuggestionItem(
                                            compWord, 1, "main", Collections.singletonList(compWord + "а"))),
                            false, null, false)));
            fakeOps.recordedQueries.clear();
            YandexT9ProtoModels.SuggestionsResult abbrevRes = engine.querySuggestions(
                    "en", typo, buildTapPointsForKeys(enKeys, typo),
                    Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
            assertFalse("Typo of short abbreviation " + abbrev + " must stay EN",
                    abbrevRes.willAutocorrect);
            assertEquals(abbrev, abbrevRes.suggestions.get(0).text);
            assertEquals("Protected short abbreviation typo must issue only the primary EN query",
                    1, fakeOps.recordedQueries.size());
            assertEquals("en", fakeOps.recordedQueries.get(0).locale);
        }

        // 4. Intentional inputLen >= 5 boundary preserved in isStrongNonIdenticalActiveMatch:
        //    4-char wrong-layout "ktjd" with a 3-char 0-vowel 1-edit primary candidate ["ktj"]
        //    (additionalForms=[]) must NOT be blocked and MUST still recover to RU "дела".
        assertEquals("дела", YandexT9Engine.remapCrossLayout("ktjd", "en", "ru"));
        fakeOps.routedResponses.put("en:ktjd", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("ktj", 1, "main", null)),
                        false, null, false)));
        fakeOps.routedResponses.put("ru:дела", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem(
                                        "дела", 1, "main", Collections.singletonList("дел"))),
                        false, null, false)));
        YandexT9ProtoModels.SuggestionsResult ktjdRes = engine.querySuggestions(
                "en", "ktjd", buildTapPointsForKeys(enKeys, "ktjd"),
                Collections.<String>emptyList(), false, "", "org.telegram.messenger", false);
        assertTrue("4-char wrong-layout word with 3-char 1-edit candidate must still recover to дела",
                ktjdRes.willAutocorrect);
        assertEquals("дела", ktjdRes.suggestions.get(0).text);

        // 5. Zero regression on bettergboard_test5.mp4: 6-char non-prefix consonant gibberish
        //    primary ["Fgvstk"] (and bare echo + ["Fgvstk"]) with additionalForms=[] must STILL
        //    let "Fgvsrb" recover to "Привет" via cross-layout!
        List<YandexT9ProtoModels.TouchPoint> videoPoints = Arrays.asList(
                new YandexT9ProtoModels.TouchPoint(Math.round(0.394f * 1080), 790, 0, 0),
                new YandexT9ProtoModels.TouchPoint(Math.round(0.477f * 1080), 790, 80, 0),
                new YandexT9ProtoModels.TouchPoint(Math.round(0.471f * 1080), 927, 160, 0),
                new YandexT9ProtoModels.TouchPoint(Math.round(0.214f * 1080), 790, 240, 0),
                new YandexT9ProtoModels.TouchPoint(Math.round(0.382f * 1080), 651, 320, 0),
                new YandexT9ProtoModels.TouchPoint(Math.round(0.572f * 1080), 927, 400, 0)
        );
        fakeOps.routedResponses.put("ru:привет", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem(
                                        "привет", 1, "main", Collections.singletonList("привета"))),
                        false, null, false)));
        fakeOps.routedResponses.put("en:fgvsrb", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("Fgvstk", 1, "main", null)),
                        false, null, false)));
        YandexT9ProtoModels.SuggestionsResult fgvsrbOnlyGibberish = engine.querySuggestions(
                "en", "Fgvsrb", videoPoints,
                Collections.<String>emptyList(), true, "", "org.telegram.messenger", false);
        assertTrue("Fgvsrb with primary [Fgvstk] must still recover to Привет",
                fgvsrbOnlyGibberish.willAutocorrect);
        assertEquals("Привет", fgvsrbOnlyGibberish.suggestions.get(0).text);

        fakeOps.routedResponses.put("en:fgvsrb", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Arrays.asList(
                                new YandexT9ProtoModels.SuggestionItem("Fgvsrb", 0, "", null),
                                new YandexT9ProtoModels.SuggestionItem("Fgvstk", 1, "main", null)),
                        false, null, false)));
        YandexT9ProtoModels.SuggestionsResult fgvsrbEchoAndGibberish = engine.querySuggestions(
                "en", "Fgvsrb", videoPoints,
                Collections.<String>emptyList(), true, "", "org.telegram.messenger", false);
        assertTrue("Fgvsrb with primary [Fgvsrb, Fgvstk] must still recover to Привет",
                fgvsrbEchoAndGibberish.willAutocorrect);
        assertEquals("Привет", fgvsrbEchoAndGibberish.suggestions.get(0).text);

        engine.release();
        assertEquals(fakeOps.createdProximityHandles.size(), fakeOps.releasedProximityHandles.size());
    }

    @Test
    public void runSelfTestSkipsWhenTempProximityFailsWithoutPollutingLiveCompanionCache()
            throws Exception {
        int[] rowYs = {594, 733, 870};
        int[] rowHs = {114, 113, 114};

        // Scenario A: EN temp proximity returns 0L while RU temp proximity succeeds, with a live
        // 3-row RU layout synced (so resolveCompanionLayoutLocked("ru", "en") WOULD synthesize &
        // cache "live_ru_1080x1216_mobile_synth_en" in live companionProximityCache if invoked!).
        TestFixture enFailFixture = createFixture(true, true, true);
        FakeNativeOps enFailOps = enFailFixture.ops;
        YandexT9Engine enFailEngine = enFailFixture.engine;

        List<YandexT9ProtoModels.KeyRect> liveRuKeys = buildMobileKeys("ru", 1080, rowYs, rowHs);
        enFailEngine.updateKeyboardLayout("ru", "live_ru_1080x1216", 1080, 1216, 83, 114, liveRuKeys);
        long liveRuHandle = enFailOps.createdProximityHandles.get(0);

        // Return non-autocorrect bare echo for Case 1 ("привкт") so Case 1 enters
        // tryCrossLayoutFallbackLocked and proves activeGeometryOverride isolates live caches too.
        enFailOps.routedResponses.put("ru:привкт", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("привкт", 0, "", null)),
                        false, null, false)));
        enFailOps.routedResponses.put("ru:", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("привет", 1, "main", null)),
                        true, null, false)));
        enFailOps.zeroProximityLayoutIds.add("selftest_en_1080x720");
        enFailOps.recordedQueries.clear();

        String enFailReport = enFailEngine.runSelfTest();
        assertTrue(enFailReport, enFailReport.contains("Proximity(en): handle=0"));
        assertTrue(enFailReport, enFailReport.contains("1. RU typo (привкт): OK"));
        assertTrue(enFailReport,
                enFailReport.contains("2. RU->EN cross-layout (оужжз): SKIP (temp proximity failed)"));
        assertTrue(enFailReport,
                enFailReport.contains("3. EN typo (helo): SKIP (temp proximity failed)"));
        assertTrue(enFailReport,
                enFailReport.contains("4. EN->RU cross-layout (fgvstb): SKIP (temp proximity failed)"));
        assertTrue(enFailReport, enFailReport.contains("5. RU swipe (привет): OK"));
        assertEquals("Self-test must never synthesize live companion proximity",
                Arrays.asList("live_ru_1080x1216", "selftest_ru_1080x720", "selftest_en_1080x720"),
                enFailOps.createdProximityLayoutIds);
        for (int i = 0; i < enFailOps.createdProximityLayoutIds.size(); i++) {
            String id = enFailOps.createdProximityLayoutIds.get(i);
            assertFalse("Self-test must never synthesize live companion proximity: " + id,
                    id.contains("_mobile_synth_"));
        }
        for (int i = 0; i < enFailOps.recordedQueries.size(); i++) {
            assertFalse("Self-test must not query EN when EN temp proximity failed",
                    "en".equals(enFailOps.recordedQueries.get(i).locale));
            assertFalse("Self-test must not use live RU proximity handle",
                    enFailOps.recordedQueries.get(i).proximityHandle == liveRuHandle);
        }
        assertEquals("Only live RU + temp RU handles should have non-zero handles",
                2, enFailOps.createdProximityHandles.size());
        assertEquals("Only temp RU handle should be released after self-test",
                1, enFailOps.releasedProximityHandles.size());
        assertFalse(enFailOps.releasedProximityHandles.contains(liveRuHandle));

        // Prove live companionProximityCache was genuinely empty after runSelfTest(): resolving
        // live RU->EN now synthesizes "live_ru_1080x1216_mobile_synth_en" on demand.
        YandexT9Engine.CompanionResolution postSelfTestComp =
                enFailEngine.resolveCompanionLayoutForTest("ru", "en");
        assertNotNull(postSelfTestComp);
        assertEquals("live_ru_1080x1216_mobile_synth_en", postSelfTestComp.geometry.layoutId);
        assertEquals(3, enFailOps.createdProximityHandles.size());
        enFailEngine.release();
        assertEquals(enFailOps.createdProximityHandles.size(),
                enFailOps.releasedProximityHandles.size());

        // Scenario B: RU temp proximity returns 0L while EN temp proximity succeeds, with a live
        // 3-row EN layout synced.
        TestFixture ruFailFixture = createFixture(true, true, true);
        FakeNativeOps ruFailOps = ruFailFixture.ops;
        YandexT9Engine ruFailEngine = ruFailFixture.engine;

        List<YandexT9ProtoModels.KeyRect> liveEnKeys = buildMobileKeys("en", 1080, rowYs, rowHs);
        ruFailEngine.updateKeyboardLayout("en", "live_en_1080x1216", 1080, 1216, 93, 114, liveEnKeys);
        long liveEnHandle = ruFailOps.createdProximityHandles.get(0);

        ruFailOps.routedResponses.put("en:helo", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("helo", 0, "", null)),
                        false, null, false)));
        ruFailOps.zeroProximityLayoutIds.add("selftest_ru_1080x720");
        ruFailOps.recordedQueries.clear();

        String ruFailReport = ruFailEngine.runSelfTest();
        assertTrue(ruFailReport, ruFailReport.contains("Proximity(ru): handle=0"));
        assertTrue(ruFailReport,
                ruFailReport.contains("1. RU typo (привкт): SKIP (temp proximity failed)"));
        assertTrue(ruFailReport,
                ruFailReport.contains("2. RU->EN cross-layout (оужжз): SKIP (temp proximity failed)"));
        assertTrue(ruFailReport, ruFailReport.contains("3. EN typo (helo): OK"));
        assertTrue(ruFailReport,
                ruFailReport.contains("4. EN->RU cross-layout (fgvstb): SKIP (temp proximity failed)"));
        assertTrue(ruFailReport,
                ruFailReport.contains("5. RU swipe (привет): SKIP (temp proximity failed)"));
        assertEquals("Self-test must never synthesize live companion proximity",
                Arrays.asList("live_en_1080x1216", "selftest_ru_1080x720", "selftest_en_1080x720"),
                ruFailOps.createdProximityLayoutIds);
        for (int i = 0; i < ruFailOps.createdProximityLayoutIds.size(); i++) {
            String id = ruFailOps.createdProximityLayoutIds.get(i);
            assertFalse("Self-test must never synthesize live companion proximity: " + id,
                    id.contains("_mobile_synth_"));
        }
        for (int i = 0; i < ruFailOps.recordedQueries.size(); i++) {
            assertFalse("Self-test must not query RU when RU temp proximity failed",
                    "ru".equals(ruFailOps.recordedQueries.get(i).locale));
            assertFalse("Self-test must not use live EN proximity handle",
                    ruFailOps.recordedQueries.get(i).proximityHandle == liveEnHandle);
        }
        assertEquals(2, ruFailOps.createdProximityHandles.size());
        assertEquals(1, ruFailOps.releasedProximityHandles.size());
        assertFalse(ruFailOps.releasedProximityHandles.contains(liveEnHandle));
        ruFailEngine.release();
        assertEquals(ruFailOps.createdProximityHandles.size(),
                ruFailOps.releasedProximityHandles.size());

        // Scenario C: Both RU and EN temp proximities return 0L -> all 5 cases skip cleanly,
        // zero queries run, zero live cache touched.
        TestFixture bothFailFixture = createFixture(true, true, true);
        FakeNativeOps bothFailOps = bothFailFixture.ops;
        YandexT9Engine bothFailEngine = bothFailFixture.engine;

        bothFailEngine.updateKeyboardLayout("en", "live_en_1080x1216", 1080, 1216, 93, 114, liveEnKeys);
        bothFailOps.zeroProximityLayoutIds.add("selftest_ru_1080x720");
        bothFailOps.zeroProximityLayoutIds.add("selftest_en_1080x720");
        bothFailOps.recordedQueries.clear();

        String bothFailReport = bothFailEngine.runSelfTest();
        assertTrue(bothFailReport,
                bothFailReport.contains("1. RU typo (привкт): SKIP (temp proximity failed)"));
        assertTrue(bothFailReport,
                bothFailReport.contains("2. RU->EN cross-layout (оужжз): SKIP (temp proximity failed)"));
        assertTrue(bothFailReport,
                bothFailReport.contains("3. EN typo (helo): SKIP (temp proximity failed)"));
        assertTrue(bothFailReport,
                bothFailReport.contains("4. EN->RU cross-layout (fgvstb): SKIP (temp proximity failed)"));
        assertTrue(bothFailReport,
                bothFailReport.contains("5. RU swipe (привет): SKIP (temp proximity failed)"));
        assertEquals(
                Arrays.asList("live_en_1080x1216", "selftest_ru_1080x720", "selftest_en_1080x720"),
                bothFailOps.createdProximityLayoutIds);
        assertTrue("No native suggestion queries should run when all temp proximities fail",
                bothFailOps.recordedQueries.isEmpty());
        assertEquals(1, bothFailOps.createdProximityHandles.size());
        assertEquals(0, bothFailOps.releasedProximityHandles.size());
        bothFailEngine.release();
        assertEquals(bothFailOps.createdProximityHandles.size(),
                bothFailOps.releasedProximityHandles.size());

        // Scenario D (Path A live-borrowing isolation): Both live RU and live EN layouts are synced
        // before runSelfTest(), and EN temp proximity fails. Self-test must NOT borrow live EN
        // proximity handle via Path A either!
        TestFixture dualLiveFixture = createFixture(true, true, true);
        FakeNativeOps dualLiveOps = dualLiveFixture.ops;
        YandexT9Engine dualLiveEngine = dualLiveFixture.engine;

        dualLiveEngine.updateKeyboardLayout("ru", "live_ru_1080x1216", 1080, 1216, 83, 114, liveRuKeys);
        dualLiveEngine.updateKeyboardLayout("en", "live_en_1080x1216", 1080, 1216, 93, 114, liveEnKeys);
        long dualLiveRuHandle = dualLiveOps.createdProximityHandles.get(0);
        long dualLiveEnHandle = dualLiveOps.createdProximityHandles.get(1);

        dualLiveOps.routedResponses.put("ru:привкт", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("привкт", 0, "", null)),
                        false, null, false)));
        dualLiveOps.routedResponses.put("ru:", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("привет", 1, "main", null)),
                        true, null, false)));
        dualLiveOps.zeroProximityLayoutIds.add("selftest_en_1080x720");
        dualLiveOps.recordedQueries.clear();

        String dualLiveReport = dualLiveEngine.runSelfTest();
        assertTrue(dualLiveReport, dualLiveReport.contains("1. RU typo (привкт): OK"));
        assertTrue(dualLiveReport,
                dualLiveReport.contains("2. RU->EN cross-layout (оужжз): SKIP (temp proximity failed)"));
        assertTrue(dualLiveReport,
                dualLiveReport.contains("4. EN->RU cross-layout (fgvstb): SKIP (temp proximity failed)"));
        for (int i = 0; i < dualLiveOps.recordedQueries.size(); i++) {
            RecordedQuery q = dualLiveOps.recordedQueries.get(i);
            assertFalse("Self-test must not query EN when EN temp proximity failed",
                    "en".equals(q.locale));
            assertFalse("Self-test must not borrow live RU handle",
                    q.proximityHandle == dualLiveRuHandle);
            assertFalse("Self-test must not borrow live EN handle via Path A",
                    q.proximityHandle == dualLiveEnHandle);
        }
        dualLiveEngine.release();
        assertEquals(dualLiveOps.createdProximityHandles.size(),
                dualLiveOps.releasedProximityHandles.size());

        // Scenario E: When both temp proximities succeed with real cross-layout routing, Cases 2 & 4
        // recover "hello" and "привет" using ONLY temp handles without touching live caches.
        TestFixture bothOkFixture = createFixture(true, true, true);
        FakeNativeOps bothOkOps = bothOkFixture.ops;
        YandexT9Engine bothOkEngine = bothOkFixture.engine;

        bothOkEngine.updateKeyboardLayout("ru", "live_ru_1080x1216", 1080, 1216, 83, 114, liveRuKeys);
        long bothOkLiveRuHandle = bothOkOps.createdProximityHandles.get(0);

        bothOkOps.routedResponses.put("ru:привкт", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("привет", 1, "main", null)),
                        true, null, false)));
        bothOkOps.routedResponses.put("ru:оужжз", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("оужжз", 0, "", null)),
                        false, null, false)));
        bothOkOps.routedResponses.put("en:hello", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem(
                                        "hello", 1, "main", Collections.singletonList("hello's"))),
                        false, null, false)));
        bothOkOps.routedResponses.put("en:helo", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("hello", 1, "main", null)),
                        true, null, false)));
        bothOkOps.routedResponses.put("en:fgvstb", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("fgvstb", 0, "", null)),
                        false, null, false)));
        bothOkOps.routedResponses.put("ru:привет", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem(
                                        "привет", 1, "main", Collections.singletonList("привета"))),
                        false, null, false)));
        bothOkOps.routedResponses.put("ru:", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("привет", 1, "main", null)),
                        true, null, false)));
        bothOkOps.recordedQueries.clear();

        String bothOkReport = bothOkEngine.runSelfTest();
        String case2Line = null;
        String case4Line = null;
        String[] reportLines = bothOkReport.split("\n");
        for (int i = 0; i < reportLines.length; i++) {
            if (reportLines[i].startsWith("2. RU->EN cross-layout (оужжз):")) {
                case2Line = reportLines[i];
            } else if (reportLines[i].startsWith("4. EN->RU cross-layout (fgvstb):")) {
                case4Line = reportLines[i];
            }
        }
        assertNotNull(bothOkReport, case2Line);
        assertNotNull(bothOkReport, case4Line);
        assertTrue(case2Line, case2Line.contains(": OK (") && case2Line.contains("ac=true -> [hello]"));
        assertTrue(case4Line, case4Line.contains(": OK (") && case4Line.contains("ac=true -> [привет]"));
        assertEquals(
                Arrays.asList("live_ru_1080x1216", "selftest_ru_1080x720", "selftest_en_1080x720"),
                bothOkOps.createdProximityLayoutIds);
        long tempRuHandle = bothOkOps.createdProximityHandles.get(1);
        long tempEnHandle = bothOkOps.createdProximityHandles.get(2);
        RecordedQuery selfTestHelloQuery = findLastRecordedQuery(bothOkOps, "en", "hello");
        RecordedQuery selfTestPrivetQuery = findLastRecordedQuery(bothOkOps, "ru", "привет");
        assertNotNull("Case 2 must query EN companion with remapped 'hello'", selfTestHelloQuery);
        assertNotNull("Case 4 must query RU companion with remapped 'привет'", selfTestPrivetQuery);
        assertEquals("Case 2 companion query must use temp EN proximity handle",
                tempEnHandle, selfTestHelloQuery.proximityHandle);
        assertEquals("Case 4 companion query must use temp RU proximity handle",
                tempRuHandle, selfTestPrivetQuery.proximityHandle);
        for (int i = 0; i < bothOkOps.recordedQueries.size(); i++) {
            assertFalse("Self-test cross-layout must not use live RU proximity handle",
                    bothOkOps.recordedQueries.get(i).proximityHandle == bothOkLiveRuHandle);
        }
        assertEquals(3, bothOkOps.createdProximityHandles.size());
        assertEquals(2, bothOkOps.releasedProximityHandles.size());
        bothOkEngine.release();
        assertEquals(bothOkOps.createdProximityHandles.size(),
                bothOkOps.releasedProximityHandles.size());
    }

    @Test
    public void isKnownDictionaryWordMultiWordSplitRecordingAndClearPersonalDictionaries()
            throws Exception {
        TestFixture fixture = createFixture(true, false, false);
        FakeNativeOps ops = fixture.ops;
        YandexT9Engine engine = fixture.engine;
        assertTrue(engine.ensureLoadedForLocale("ru"));

        // 1. isKnownDictionaryWord: len>=3 uses cached duplicate-last-char probe.
        ops.routedResponses.put("ru:приветт", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("привет", 1, "main", null)),
                        true, null, false)));
        ops.routedResponses.put("ru:прмветт", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("привет", 1, "main", null)),
                        true, null, false)));
        ops.routedResponses.put("ru:да", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("да", 1, "main", null)),
                        false, null, false)));
        ops.routedResponses.put("ru:ыы", YandexT9ProtoModels.encodeGetSuggestionsResult(
                new YandexT9ProtoModels.SuggestionsResult(
                        Collections.singletonList(
                                new YandexT9ProtoModels.SuggestionItem("ыы", 0, "", null)),
                        false, null, false)));

        assertTrue(engine.isKnownDictionaryWord("ru", "Привет"));
        int callsAfterFirstProbe = ops.suggestionsCalls;
        assertTrue("Second check must hit duplicateCharProbeCache with 0 native calls",
                engine.isKnownDictionaryWord("ru", "привет"));
        assertEquals(callsAfterFirstProbe, ops.suggestionsCalls);

        assertFalse("OOV typo 'прмвет' must fail membership probe",
                engine.isKnownDictionaryWord("ru", "прмвет"));
        assertTrue("Short 2-char word with metadata must be recognized",
                engine.isKnownDictionaryWord("ru", "да"));
        assertFalse("Short 2-char bare OOV echo must be rejected",
                engine.isKnownDictionaryWord("ru", "ыы"));
        int callsBeforeInvalid = ops.suggestionsCalls;
        assertFalse(engine.isKnownDictionaryWord("ru", "баг рунета"));
        assertFalse(engine.isKnownDictionaryWord("ru", "1234"));
        assertFalse(engine.isKnownDictionaryWord("ru", ""));
        assertEquals("Invalid non-word tokens must be rejected without native calls",
                callsBeforeInvalid, ops.suggestionsCalls);

        // 2. recordAcceptedWord splits multi-word phrases into sequential tokens and filters out
        //    non-word / emoji tokens instead of storing a space-containing unigram in personal_ru.dict!
        engine.recordAcceptedWord("ru", "багрунета", "баг рунета", "это", false);
        assertEquals(2, ops.personalPatchCalls);
        assertEquals(Arrays.asList("это->баг", "баг->рунета"), ops.recordedPersonalPatches);
        ops.recordedPersonalPatches.clear();
        engine.recordAcceptedWord("ru", "баг", "баг 😊 123 рунета", "это", false);
        assertEquals(Arrays.asList("это->баг", "->рунета"), ops.recordedPersonalPatches);

        // 3. clearPersonalDictionaries closes open dicts without saving dirty state, deletes
        //    personal dict files on disk, bumps clear epoch, clears probe cache, and reopens
        //    previously active locales so live split-screen keyboard sessions keep working.
        File personalFile = fixture.assets.getPersonalDictFile("ru");
        assertNotNull(personalFile);
        writeFile(personalFile, "STALE_PERSONAL".getBytes(StandardCharsets.UTF_8));
        assertTrue(personalFile.isFile());

        int savesBeforeClear = ops.savePersonalCalls;
        long epochBefore = engine.getPersonalDictClearEpoch();
        assertTrue(engine.clearPersonalDictionaries());
        assertEquals("clearPersonalDictionaries must NOT flush dirty state before deleting",
                savesBeforeClear, ops.savePersonalCalls);
        assertFalse("Persisted personal_ru.dict must be deleted", personalFile.exists());
        assertTrue("Previously open locale must be reopened cleanly for split-screen sessions",
                engine.isLocaleReadyFast("ru"));
        assertEquals(1, ops.closedDictionaryHandles.size());
        assertEquals(epochBefore + 1L, engine.getPersonalDictClearEpoch());
        assertTrue("Clearing again when personal dir is already empty must still succeed",
                engine.clearPersonalDictionaries());
        assertEquals(epochBefore + 2L, engine.getPersonalDictClearEpoch());
    }

    private TestFixture createFixture(boolean hasRu, boolean hasEn, boolean hasMultiAutocc)
            throws IOException {
        List<String> downloaded = new ArrayList<>();
        if (hasRu) {
            downloaded.add("ru");
        }
        if (hasEn) {
            downloaded.add("en");
        }
        return createFixtureWithLanguages(downloaded, hasMultiAutocc);
    }

    private TestFixture createFixtureWithLanguages(List<String> downloadedLangs, boolean hasMultiAutocc)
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
        for (String code : Arrays.asList("ru", "en", "uk")) {
            langs.put(code, new YandexT9AssetCatalog.LanguagePack(
                    code,
                    new YandexT9AssetCatalog.AssetFileEntry(
                            "", "", dummyDict.length, dummyDict.length, "main_" + code, true),
                    null
            ));
        }
        for (String code : downloadedLangs) {
            writeFile(new File(new File(new File(dataDir, "dicts"), code), "main_" + code), dummyDict);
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
        return new TestFixture(engine, ops, assets);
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
        final YandexT9AssetManager assets;

        TestFixture(YandexT9Engine engine, FakeNativeOps ops, YandexT9AssetManager assets) {
            this.engine = engine;
            this.ops = ops;
            this.assets = assets;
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

    private static List<YandexT9ProtoModels.KeyRect> buildMobileKeys(
            String locale,
            int width,
            int[] rowYs,
            int[] rowHeights
    ) {
        return buildMobileKeysInSpan(locale, 0f, width, rowYs, rowHeights);
    }

    private static List<YandexT9ProtoModels.KeyRect> buildMobileKeysInSpan(
            String locale,
            float originX,
            float spanWidth,
            int[] rowYs,
            int[] rowHeights
    ) {
        String[] rows = "ru".equals(locale)
                ? new String[]{"йцукенгшщзх", "фывапролджэ", "ячсмитьбю"}
                : new String[]{"qwertyuiop", "asdfghjkl", "zxcvbnm"};
        float[] lefts = "ru".equals(locale)
                ? new float[]{0.0055f, 0.0055f, 0.115f}
                : new float[]{0.005f, 0.0545f, 0.1535f};
        float[] rights = "ru".equals(locale)
                ? new float[]{0.9945f, 0.9945f, 0.885f}
                : new float[]{0.995f, 0.9455f, 0.8465f};
        List<YandexT9ProtoModels.KeyRect> out = new ArrayList<>(31);
        for (int r = 0; r < 3; r++) {
            int n = rows[r].length();
            float leftPx = originX + lefts[r] * spanWidth;
            float pitch = ((rights[r] - lefts[r]) * spanWidth) / n;
            int keyW = Math.max(1, Math.round(pitch * 0.85f));
            for (int i = 0; i < n; i++) {
                char ch = rows[r].charAt(i);
                float cx = leftPx + (i + 0.5f) * pitch;
                int x = Math.round(cx - keyW * 0.5f);
                out.add(new YandexT9ProtoModels.KeyRect(x, rowYs[r], keyW, rowHeights[r], ch, null));
            }
        }
        return out;
    }

    private static List<YandexT9ProtoModels.KeyRect> buildSplitMobileKeys(
            String locale,
            int totalWidth,
            int centerGapPx,
            int[] rowYs,
            int[] rowHeights
    ) {
        String[][] halves = "ru".equals(locale)
                ? new String[][]{
                        {"йцукен", "гшщзх"},
                        {"фывапр", "олджэ"},
                        {"ячсми", "тьбю"}
                }
                : new String[][]{
                        {"qwert", "yuiop"},
                        {"asdfg", "hjkl"},
                        {"zxcv", "bnm"}
                };
        int sideMargin = 10;
        float halfSpan = (totalWidth - centerGapPx - 2 * sideMargin) * 0.5f;
        float leftOrigin = sideMargin;
        float rightOrigin = sideMargin + halfSpan + centerGapPx;
        List<YandexT9ProtoModels.KeyRect> out = new ArrayList<>(31);
        for (int r = 0; r < 3; r++) {
            String leftChars = halves[r][0];
            String rightChars = halves[r][1];
            float leftPitch = halfSpan / leftChars.length();
            int leftW = Math.max(1, Math.round(leftPitch * 0.85f));
            for (int i = 0; i < leftChars.length(); i++) {
                float cx = leftOrigin + (i + 0.5f) * leftPitch;
                int x = Math.round(cx - leftW * 0.5f);
                out.add(new YandexT9ProtoModels.KeyRect(
                        x, rowYs[r], leftW, rowHeights[r], leftChars.charAt(i), null));
            }
            float rightPitch = halfSpan / rightChars.length();
            int rightW = Math.max(1, Math.round(rightPitch * 0.85f));
            for (int i = 0; i < rightChars.length(); i++) {
                float cx = rightOrigin + (i + 0.5f) * rightPitch;
                int x = Math.round(cx - rightW * 0.5f);
                out.add(new YandexT9ProtoModels.KeyRect(
                        x, rowYs[r], rightW, rowHeights[r], rightChars.charAt(i), null));
            }
        }
        return out;
    }

    private static List<YandexT9ProtoModels.TouchPoint> buildTapPointsForKeys(
            List<YandexT9ProtoModels.KeyRect> keys,
            String word
    ) {
        List<YandexT9ProtoModels.TouchPoint> pts = new ArrayList<>(word.length());
        for (int i = 0; i < word.length(); i++) {
            char lower = Character.toLowerCase(word.charAt(i));
            YandexT9ProtoModels.KeyRect matched = null;
            for (int j = 0; j < keys.size(); j++) {
                if (Character.toLowerCase(keys.get(j).charCode) == lower) {
                    matched = keys.get(j);
                    break;
                }
            }
            assertNotNull("Missing key for char '" + lower + "'", matched);
            pts.add(new YandexT9ProtoModels.TouchPoint(
                    matched.x + (matched.width / 2),
                    matched.y + (matched.height / 2),
                    i * 80,
                    0
            ));
        }
        return pts;
    }

    private static RecordedQuery findLastRecordedQuery(
            FakeNativeOps ops,
            String locale,
            String exactInput
    ) {
        for (int i = ops.recordedQueries.size() - 1; i >= 0; i--) {
            RecordedQuery q = ops.recordedQueries.get(i);
            if (locale.equals(q.locale) && exactInput.equals(q.input)) {
                return q;
            }
        }
        return null;
    }

    private static final class RecordedQuery {
        final String locale;
        final String input;
        final long proximityHandle;
        final int pointCount;

        RecordedQuery(String locale, String input, long proximityHandle, int pointCount) {
            this.locale = locale;
            this.input = input;
            this.proximityHandle = proximityHandle;
            this.pointCount = pointCount;
        }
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
        final List<String> createdProximityLayoutIds = new ArrayList<>();
        final Set<String> zeroProximityLayoutIds = new HashSet<>();
        final List<Long> releasedProximityHandles = new ArrayList<>();
        final List<String> queriedKeys = new ArrayList<>();
        final List<RecordedQuery> recordedQueries = new ArrayList<>();
        final Map<String, byte[]> routedResponses = new LinkedHashMap<>();
        final List<String> recordedPersonalPatches = new ArrayList<>();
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
            String prev = "";
            String word = "";
            if (patch != null && patch.length > 0) {
                YandexProtoWire.Reader r = new YandexProtoWire.Reader(patch);
                while (r.hasRemaining()) {
                    int tag = r.readTag();
                    int field = YandexProtoWire.getFieldNumber(tag);
                    if (field == 2) {
                        YandexProtoWire.Reader sub = r.readSubmessage();
                        while (sub.hasRemaining()) {
                            int sTag = sub.readTag();
                            if (YandexProtoWire.getFieldNumber(sTag) == 1) {
                                prev = sub.readString();
                            } else {
                                sub.skipField(sTag);
                            }
                        }
                    } else if (field == 3) {
                        word = r.readString();
                    } else {
                        r.skipField(tag);
                    }
                }
            }
            recordedPersonalPatches.add(prev + "->" + word);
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
            String layoutId = "";
            if (keyboardDescription != null) {
                YandexProtoWire.Reader r = new YandexProtoWire.Reader(keyboardDescription);
                while (r.hasRemaining()) {
                    int tag = r.readTag();
                    if (YandexProtoWire.getFieldNumber(tag) == 7) {
                        layoutId = r.readString();
                    } else {
                        r.skipField(tag);
                    }
                }
            }
            createdProximityLayoutIds.add(layoutId);
            if (zeroProximityLayoutIds.contains(layoutId)) {
                return YandexT9ProtoModels.encodeProximityInfo(0L);
            }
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
            String reqLocale = "";
            String reqInput = "";
            long reqProx = 0L;
            int reqPoints = 0;
            YandexProtoWire.Reader r = new YandexProtoWire.Reader(request);
            while (r.hasRemaining()) {
                int tag = r.readTag();
                int field = YandexProtoWire.getFieldNumber(tag);
                if (field == 2) {
                    reqLocale = r.readString();
                } else if (field == 3) {
                    reqProx = YandexT9ProtoModels.decodeProximityInfo(r.readBytes());
                } else if (field == 4) {
                    reqPoints++;
                    r.skipField(tag);
                } else if (field == 5) {
                    reqInput = r.readString();
                } else {
                    r.skipField(tag);
                }
            }
            recordedQueries.add(new RecordedQuery(reqLocale, reqInput, reqProx, reqPoints));
            if (!routedResponses.isEmpty()) {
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
