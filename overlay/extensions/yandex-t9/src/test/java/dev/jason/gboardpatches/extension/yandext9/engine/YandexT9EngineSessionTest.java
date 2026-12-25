package dev.jason.gboardpatches.extension.yandext9.engine;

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
import dev.jason.gboardpatches.extension.yandext9.proto.YandexProtoWire;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class YandexT9EngineSessionTest {

    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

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

        // Query suggestions: must send BOTH ru and en DT_MAIN dictionary sessions!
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
                "ru", "ghbdtn", points, Collections.singletonList("всем"),
                false, "всем ghbdtn", "org.telegram.messenger", false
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

        assertEquals(2, sentHandles.size());
        assertEquals(
                Arrays.asList(YandexT9ProtoModels.DT_MAIN, YandexT9ProtoModels.DT_MAIN),
                sentTypes
        );
        assertEquals(fakeOps.createdProximityHandles.get(1).longValue(), sentProx);
        assertEquals("ghbdtn", sentInput);

        // Record accepted word: failed empty-byte TResult{Success=false} must keep dirty=true for retry
        engine.recordAcceptedWord("ru", "ghbdtn", "привет", "всем", false);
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

    private static final class FakeNativeOps implements YandexT9Engine.NativeOps {
        int loadLibraryCalls;
        int multiAutoccInitCalls;
        long nextDictHandle = 100L;
        long nextProxHandle = 500L;
        final List<String> openedLanguages = new ArrayList<>();
        final List<Long> closedDictionaryHandles = new ArrayList<>();
        final List<Long> createdProximityHandles = new ArrayList<>();
        final List<Long> releasedProximityHandles = new ArrayList<>();
        int personalPatchCalls;
        int savePersonalCalls;
        boolean savePersonalReturnsSuccess = true;
        byte[] lastSuggestionsRequest;
        byte[] nextSuggestionsResponse = new byte[0];
        boolean throwOnSuggestions;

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
            lastSuggestionsRequest = request;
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
}
