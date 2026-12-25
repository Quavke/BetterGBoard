package dev.jason.gboardpatches.extension.yandext9.engine;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

import dev.jason.gboardpatches.extension.yandext9.assets.YandexNativeLibraryLoader;
import dev.jason.gboardpatches.extension.yandext9.assets.YandexT9AssetManager;
import dev.jason.gboardpatches.extension.yandext9.settings.YandexT9Settings;
import ru.yandex.androidkeyboard.nativecode.Native;

/**
 * Thread-safe native Yandex T9 prediction, autocorrect, swipe, and bilingual {@code multi_autocc}
 * engine wrapper over {@code libjni_ykeyboard3.so}.
 *
 * <p>Every public entrypoint catches {@link Throwable} so native or storage faults never crash
 * the host Gboard process and cleanly degrade to stock Gboard behavior.
 */
public final class YandexT9Engine {
    private static final String TAG = "YandexT9Engine";
    private static final int MAX_POINTER_POINTS = 600;
    private static final int DEFAULT_AUTOCORRECT_TYPE = 1;

    interface NativeOps {
        void loadLibrary(File nativeLibDir);

        void multiAutoccInit(byte[] request);

        byte[] openDictionary(byte[] openParams);

        void closeDictionary(byte[] handle);

        void addPersonalNGramCount(byte[] patch);

        byte[] savePersonalDictionary(byte[] params);

        byte[] createProximityInfo(byte[] keyboardDescription);

        void releaseProximityInfo(byte[] proximityInfo);

        byte[] getSuggestions(byte[] request);
    }

    private static final NativeOps JNI_NATIVE_OPS = new NativeOps() {
        @Override
        public void loadLibrary(File nativeLibDir) {
            YandexNativeLibraryLoader.loadT9(nativeLibDir);
        }

        @Override
        public void multiAutoccInit(byte[] request) {
            Native.MultiAutocc.init(request);
        }

        @Override
        public byte[] openDictionary(byte[] openParams) {
            return Native.BinaryDictionary.open(openParams);
        }

        @Override
        public void closeDictionary(byte[] handle) {
            Native.BinaryDictionary.close(handle);
        }

        @Override
        public void addPersonalNGramCount(byte[] patch) {
            Native.BinaryDictionary.addPersonalNGramCount(patch);
        }

        @Override
        public byte[] savePersonalDictionary(byte[] params) {
            return Native.BinaryDictionary.savePersonalDictionary(params);
        }

        @Override
        public byte[] createProximityInfo(byte[] keyboardDescription) {
            return Native.ProximityInfo.create(keyboardDescription);
        }

        @Override
        public void releaseProximityInfo(byte[] proximityInfo) {
            Native.ProximityInfo.release(proximityInfo);
        }

        @Override
        public byte[] getSuggestions(byte[] request) {
            return Native.DictionaryFacilitator.getSuggestions(request);
        }
    };

    private static final class OpenedDictionary {
        final String locale;
        final long handle;
        final File personalDictFile;
        boolean dirty;

        OpenedDictionary(String locale, long handle, File personalDictFile) {
            this.locale = locale;
            this.handle = handle;
            this.personalDictFile = personalDictFile;
        }
    }

    private static final class ProximityKey {
        final String locale;
        final String layoutId;
        final int width;
        final int height;
        final int mostCommonKeyWidth;
        final int mostCommonKeyHeight;
        final int keysHash;

        ProximityKey(
                String locale,
                String layoutId,
                int width,
                int height,
                int mostCommonKeyWidth,
                int mostCommonKeyHeight,
                int keysHash
        ) {
            this.locale = locale != null ? locale : "";
            this.layoutId = layoutId != null ? layoutId : "";
            this.width = width;
            this.height = height;
            this.mostCommonKeyWidth = mostCommonKeyWidth;
            this.mostCommonKeyHeight = mostCommonKeyHeight;
            this.keysHash = keysHash;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof ProximityKey)) {
                return false;
            }
            ProximityKey that = (ProximityKey) other;
            return width == that.width
                    && height == that.height
                    && mostCommonKeyWidth == that.mostCommonKeyWidth
                    && mostCommonKeyHeight == that.mostCommonKeyHeight
                    && keysHash == that.keysHash
                    && Objects.equals(locale, that.locale)
                    && Objects.equals(layoutId, that.layoutId);
        }

        @Override
        public int hashCode() {
            int result = locale.hashCode();
            result = 31 * result + layoutId.hashCode();
            result = 31 * result + width;
            result = 31 * result + height;
            result = 31 * result + mostCommonKeyWidth;
            result = 31 * result + mostCommonKeyHeight;
            result = 31 * result + keysHash;
            return result;
        }
    }

    private static final class CachedProximity {
        final ProximityKey key;
        final long handle;

        CachedProximity(ProximityKey key, long handle) {
            this.key = key;
            this.handle = handle;
        }
    }

    private static volatile YandexT9Engine instance;

    private final Context appContext;
    private final YandexT9AssetManager assetManager;
    private final NativeOps nativeOps;
    private final ExecutorService saveExecutor;
    private final Object lock = new Object();

    private boolean nativeLoaded;
    private boolean multiAutoccInitialized;
    private final Map<String, OpenedDictionary> openedDictionaries = new LinkedHashMap<>();
    private final Map<String, CachedProximity> proximityCache = new LinkedHashMap<>();

    private YandexT9Engine(
            Context appContext,
            YandexT9AssetManager assetManager,
            NativeOps nativeOps,
            ExecutorService saveExecutor
    ) {
        this.appContext = appContext;
        this.assetManager = assetManager;
        this.nativeOps = nativeOps;
        this.saveExecutor = saveExecutor;
    }

    /** Package-private constructor for JVM unit testing without JNI or Android Context. */
    YandexT9Engine(
            YandexT9AssetManager assetManager,
            NativeOps nativeOps,
            ExecutorService saveExecutor
    ) {
        this(null, assetManager, nativeOps, saveExecutor);
    }

    public static YandexT9Engine getInstance(Context context) {
        YandexT9Engine current = instance;
        if (current != null) {
            return current;
        }
        synchronized (YandexT9Engine.class) {
            current = instance;
            if (current != null) {
                return current;
            }
            Context appCtx = context != null && context.getApplicationContext() != null
                    ? context.getApplicationContext()
                    : context;
            if (appCtx == null) {
                throw new IllegalArgumentException("Context must not be null");
            }
            YandexT9AssetManager assets = YandexT9AssetManager.getInstance(appCtx);
            ExecutorService executor = Executors.newSingleThreadExecutor(new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "YandexT9-PersonalDictSave");
                    t.setDaemon(true);
                    return t;
                }
            });
            current = new YandexT9Engine(appCtx, assets, JNI_NATIVE_OPS, executor);
            instance = current;
            return current;
        }
    }

    public boolean ensureLoadedForLocale(String locale) {
        try {
            if (assetManager == null || !assetManager.isCoreEngineReady()) {
                return false;
            }
            String lang = normalizeLocale(locale);
            if (lang == null) {
                return false;
            }
            if (!assetManager.isLanguageDownloaded(lang)) {
                synchronized (lock) {
                    closeDictionaryLocked(lang);
                }
                return false;
            }
            synchronized (lock) {
                if (!ensureNativeLoadedLocked()) {
                    return false;
                }
                ensureMultiAutoccInitializedLocked();
                if (!openDictionaryIfNeededLocked(lang)) {
                    return false;
                }
                // Warm companion dictionary for RU <-> EN bilingual multi_autocc if downloaded.
                String companion = companionBilingualLocale(lang);
                if (companion != null
                        && multiAutoccInitialized
                        && isMultiAutoccEnabled()
                        && assetManager.isLanguageDownloaded(companion)) {
                    openDictionaryIfNeededLocked(companion);
                }
                return openedDictionaries.containsKey(lang);
            }
        } catch (Throwable t) {
            safeLogWarn("ensureLoadedForLocale failed for " + locale + ": " + t.getMessage());
            return false;
        }
    }

    public void updateKeyboardLayout(
            String locale,
            String layoutId,
            int width,
            int height,
            int mostCommonKeyWidth,
            int mostCommonKeyHeight,
            List<YandexT9ProtoModels.KeyRect> keys
    ) {
        try {
            if (width <= 0 || height <= 0 || keys == null || keys.isEmpty()) {
                return;
            }
            String lang = normalizeLocale(locale);
            if (lang == null) {
                return;
            }
            if (!ensureLoadedForLocale(lang)) {
                return;
            }
            String resolvedLayoutId = layoutId != null ? layoutId : (lang + "_default");
            int keysHash = computeKeysHash(keys);
            ProximityKey newKey = new ProximityKey(
                    lang,
                    resolvedLayoutId,
                    width,
                    height,
                    mostCommonKeyWidth,
                    mostCommonKeyHeight,
                    keysHash
            );
            synchronized (lock) {
                CachedProximity existing = proximityCache.get(lang);
                if (existing != null && existing.handle != 0L && newKey.equals(existing.key)) {
                    return;
                }
                if (existing != null && existing.handle != 0L) {
                    releaseProximityHandleQuietly(existing.handle);
                    proximityCache.remove(lang);
                }
                byte[] descPayload = YandexT9ProtoModels.encodeKeyboardDescription(
                        lang,
                        width,
                        height,
                        mostCommonKeyWidth,
                        mostCommonKeyHeight,
                        keys,
                        resolvedLayoutId
                );
                byte[] resp = nativeOps.createProximityInfo(descPayload);
                long newHandle = YandexT9ProtoModels.decodeProximityInfo(resp);
                if (newHandle != 0L) {
                    proximityCache.put(lang, new CachedProximity(newKey, newHandle));
                }
            }
        } catch (Throwable t) {
            safeLogWarn("updateKeyboardLayout failed for " + locale + ": " + t.getMessage());
        }
    }

    public YandexT9ProtoModels.SuggestionsResult querySuggestions(
            String locale,
            String typedInput,
            List<YandexT9ProtoModels.TouchPoint> points,
            List<String> prevWords,
            boolean startOfSentence,
            String fullContext,
            String packageName,
            boolean isSwipe
    ) {
        try {
            String lang = normalizeLocale(locale);
            if (lang == null || !ensureLoadedForLocale(lang)) {
                return YandexT9ProtoModels.SuggestionsResult.empty();
            }
            synchronized (lock) {
                OpenedDictionary primary = openedDictionaries.get(lang);
                if (primary == null || primary.handle == 0L) {
                    return YandexT9ProtoModels.SuggestionsResult.empty();
                }

                List<YandexT9ProtoModels.DictionarySession> sessions = new ArrayList<>(2);
                sessions.add(new YandexT9ProtoModels.DictionarySession(
                        primary.handle,
                        YandexT9ProtoModels.DT_MAIN
                ));

                String companion = companionBilingualLocale(lang);
                if (companion != null
                        && multiAutoccInitialized
                        && isMultiAutoccEnabled()
                        && assetManager.isLanguageDownloaded(companion)) {
                    openDictionaryIfNeededLocked(companion);
                    OpenedDictionary secondary = openedDictionaries.get(companion);
                    if (secondary != null && secondary.handle != 0L) {
                        sessions.add(new YandexT9ProtoModels.DictionarySession(
                                secondary.handle,
                                YandexT9ProtoModels.DT_MAIN
                        ));
                    }
                }

                CachedProximity proximity = proximityCache.get(lang);
                long proximityHandle = proximity != null ? proximity.handle : 0L;

                YandexT9ProtoModels.GetSuggestionsRequest request =
                        new YandexT9ProtoModels.GetSuggestionsRequest();
                request.dictionarySessions = sessions;
                request.locale = lang;
                request.proximityInfoHandle = proximityHandle;
                request.points = boundPoints(points);
                request.input = isSwipe ? "" : (typedInput != null ? typedInput : "");
                request.prevWordsInfo = buildPrevWordsInfo(prevWords, startOfSentence);
                request.packageName = packageName != null ? packageName : "";
                request.isUrgent = true;
                request.fullContext = fullContext != null ? fullContext : "";

                byte[] reqBytes = YandexT9ProtoModels.encodeGetSuggestionsRequest(request);
                byte[] respBytes = nativeOps.getSuggestions(reqBytes);
                return YandexT9ProtoModels.decodeGetSuggestionsResult(respBytes);
            }
        } catch (Throwable t) {
            safeLogWarn("querySuggestions failed for " + locale + ": " + t.getMessage());
            return YandexT9ProtoModels.SuggestionsResult.empty();
        }
    }

    public void recordAcceptedWord(
            String locale,
            String typedWord,
            String acceptedWord,
            String prevWord,
            boolean isSwipe
    ) {
        try {
            if (acceptedWord == null || acceptedWord.trim().isEmpty()) {
                return;
            }
            String lang = normalizeLocale(locale);
            if (lang == null) {
                return;
            }
            synchronized (lock) {
                OpenedDictionary dict = openedDictionaries.get(lang);
                if (dict == null || dict.handle == 0L) {
                    return;
                }
                List<YandexT9ProtoModels.WordInfo> prevList = null;
                if (prevWord != null && !prevWord.trim().isEmpty()) {
                    prevList = Collections.singletonList(
                            new YandexT9ProtoModels.WordInfo(prevWord.trim(), false));
                }
                byte[] patchBytes = YandexT9ProtoModels.encodeDictionaryPatch(
                        dict.handle,
                        prevList,
                        acceptedWord.trim(),
                        1
                );
                nativeOps.addPersonalNGramCount(patchBytes);
                dict.dirty = true;
            }
        } catch (Throwable t) {
            safeLogWarn("recordAcceptedWord failed for " + locale + ": " + t.getMessage());
        }
    }

    public void savePersonalDictionariesAsync() {
        try {
            final List<String> dirtyLocales = new ArrayList<>();
            synchronized (lock) {
                for (OpenedDictionary dict : openedDictionaries.values()) {
                    if (dict.dirty && dict.handle != 0L && dict.personalDictFile != null) {
                        dirtyLocales.add(dict.locale);
                    }
                }
            }
            if (dirtyLocales.isEmpty() || saveExecutor == null || saveExecutor.isShutdown()) {
                return;
            }
            saveExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    saveLocalesNow(dirtyLocales);
                }
            });
        } catch (Throwable t) {
            safeLogWarn("savePersonalDictionariesAsync failed: " + t.getMessage());
        }
    }

    public void release() {
        try {
            synchronized (lock) {
                for (OpenedDictionary dict : openedDictionaries.values()) {
                    if (dict.dirty && dict.handle != 0L && dict.personalDictFile != null) {
                        saveSingleDictionaryLocked(dict);
                    }
                }
                for (CachedProximity cached : proximityCache.values()) {
                    if (cached != null && cached.handle != 0L) {
                        releaseProximityHandleQuietly(cached.handle);
                    }
                }
                proximityCache.clear();

                for (OpenedDictionary dict : openedDictionaries.values()) {
                    if (dict != null && dict.handle != 0L) {
                        try {
                            nativeOps.closeDictionary(
                                    YandexT9ProtoModels.encodeDictionaryNativeHandle(dict.handle));
                        } catch (Throwable ignored) {
                            // Ignore native close failure during teardown.
                        }
                    }
                }
                openedDictionaries.clear();
            }
        } catch (Throwable t) {
            safeLogWarn("release failed: " + t.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // Internal helpers
    // -------------------------------------------------------------------------

    private boolean ensureNativeLoadedLocked() {
        if (nativeLoaded) {
            return true;
        }
        try {
            nativeOps.loadLibrary(assetManager.getNativeLibDir());
            nativeLoaded = true;
            return true;
        } catch (Throwable t) {
            safeLogWarn("Failed to load Yandex T9 native library: " + t.getMessage());
            return false;
        }
    }

    private void ensureMultiAutoccInitializedLocked() {
        if (multiAutoccInitialized || !assetManager.isMultiAutoccDownloaded()) {
            return;
        }
        File multiAutoccFile = assetManager.getMultiAutoccFile();
        if (multiAutoccFile == null || !multiAutoccFile.isFile()) {
            return;
        }
        try {
            byte[] payload = YandexT9ProtoModels.encodeMultiAutoccInitRequest(
                    multiAutoccFile.getAbsolutePath());
            nativeOps.multiAutoccInit(payload);
            multiAutoccInitialized = true;
        } catch (Throwable t) {
            safeLogWarn("MultiAutocc init failed: " + t.getMessage());
        }
    }

    private boolean openDictionaryIfNeededLocked(String lang) {
        OpenedDictionary existing = openedDictionaries.get(lang);
        if (existing != null && existing.handle != 0L) {
            return true;
        }
        File mainFile = assetManager.getMainDictFile(lang);
        if (mainFile == null || !mainFile.isFile()) {
            return false;
        }
        File personalFile = assetManager.getPersonalDictFile(lang);
        if (personalFile != null) {
            File personalDir = personalFile.getParentFile();
            if (personalDir != null && !personalDir.exists()) {
                personalDir.mkdirs();
            }
        }
        File blacklistFile = assetManager.getBlacklistFile(lang);

        YandexT9ProtoModels.DictionaryOpenParams openParams =
                new YandexT9ProtoModels.DictionaryOpenParams();
        openParams.sourceDir = mainFile.getAbsolutePath();
        openParams.isUpdatable = true;
        if (personalFile != null) {
            openParams.personalDictFilename = personalFile.getAbsolutePath();
        }
        openParams.autocorrectType = DEFAULT_AUTOCORRECT_TYPE;
        openParams.enablePersonalization = true;
        openParams.language = lang;
        openParams.enableGeometricFeatures = true;
        if (blacklistFile != null && blacklistFile.isFile()) {
            openParams.additionalBlacklistPath = blacklistFile.getAbsolutePath();
        }
        openParams.enableAdditionalForms = true;
        openParams.tapModelPredictFlags = YandexT9ProtoModels.TPF_PREDICT_BOTH;

        try {
            byte[] req = YandexT9ProtoModels.encodeDictionaryOpenParams(openParams);
            byte[] resp = nativeOps.openDictionary(req);
            long handle = YandexT9ProtoModels.decodeDictionaryNativeHandle(resp);
            if (handle == 0L) {
                return false;
            }
            openedDictionaries.put(lang, new OpenedDictionary(lang, handle, personalFile));
            return true;
        } catch (Throwable t) {
            safeLogWarn("openDictionary failed for " + lang + ": " + t.getMessage());
            return false;
        }
    }

    private void saveLocalesNow(List<String> locales) {
        synchronized (lock) {
            for (int i = 0; i < locales.size(); i++) {
                OpenedDictionary dict = openedDictionaries.get(locales.get(i));
                if (dict != null && dict.dirty && dict.handle != 0L && dict.personalDictFile != null) {
                    saveSingleDictionaryLocked(dict);
                }
            }
        }
    }

    private void saveSingleDictionaryLocked(OpenedDictionary dict) {
        try {
            File parent = dict.personalDictFile.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            byte[] params = YandexT9ProtoModels.encodePersonalDictionarySaveParams(
                    dict.handle,
                    dict.personalDictFile.getAbsolutePath()
            );
            byte[] resp = nativeOps.savePersonalDictionary(params);
            YandexT9ProtoModels.NativeResult res = YandexT9ProtoModels.decodeResult(resp);
            if (res.success) {
                dict.dirty = false;
            }
        } catch (Throwable t) {
            safeLogWarn("savePersonalDictionary failed for " + dict.locale + ": " + t.getMessage());
        }
    }

    private void closeDictionaryLocked(String lang) {
        OpenedDictionary removed = openedDictionaries.remove(lang);
        if (removed != null && removed.handle != 0L) {
            try {
                nativeOps.closeDictionary(
                        YandexT9ProtoModels.encodeDictionaryNativeHandle(removed.handle));
            } catch (Throwable ignored) {
                // Best-effort close.
            }
        }
    }

    private void releaseProximityHandleQuietly(long handle) {
        try {
            nativeOps.releaseProximityInfo(YandexT9ProtoModels.encodeProximityInfo(handle));
        } catch (Throwable ignored) {
            // Best-effort cleanup.
        }
    }

    private boolean isMultiAutoccEnabled() {
        if (appContext == null) {
            return true;
        }
        return YandexT9Settings.isMultiAutoccEnabled(appContext);
    }

    private String normalizeLocale(String locale) {
        if (locale == null) {
            return null;
        }
        String trimmed = locale.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (assetManager != null) {
            String resolved = assetManager.getCatalog().resolveLanguageCode(trimmed);
            if (resolved != null) {
                return resolved;
            }
        }
        String normalized = trimmed.replace('_', '-').toLowerCase(Locale.ROOT);
        int sep = normalized.indexOf('-');
        return sep > 0 ? normalized.substring(0, sep) : normalized;
    }

    private static String companionBilingualLocale(String lang) {
        if ("ru".equals(lang)) {
            return "en";
        }
        if ("en".equals(lang)) {
            return "ru";
        }
        return null;
    }

    private static List<YandexT9ProtoModels.TouchPoint> boundPoints(
            List<YandexT9ProtoModels.TouchPoint> points
    ) {
        if (points == null || points.isEmpty()) {
            return Collections.emptyList();
        }
        if (points.size() <= MAX_POINTER_POINTS) {
            return points;
        }
        // Downsample uniformly when a very long swipe exceeds the native 600-point budget.
        List<YandexT9ProtoModels.TouchPoint> sampled = new ArrayList<>(MAX_POINTER_POINTS);
        int size = points.size();
        for (int i = 0; i < MAX_POINTER_POINTS; i++) {
            int idx = (int) (((long) i * (size - 1)) / (MAX_POINTER_POINTS - 1));
            sampled.add(points.get(idx));
        }
        return sampled;
    }

    private static List<YandexT9ProtoModels.WordInfo> buildPrevWordsInfo(
            List<String> prevWords,
            boolean startOfSentence
    ) {
        List<YandexT9ProtoModels.WordInfo> list = new ArrayList<>();
        if (prevWords != null) {
            for (int i = 0; i < prevWords.size(); i++) {
                String word = prevWords.get(i);
                if (word != null && !word.isEmpty()) {
                    list.add(new YandexT9ProtoModels.WordInfo(
                            word,
                            startOfSentence && list.isEmpty()
                    ));
                }
            }
        }
        if (list.isEmpty() && startOfSentence) {
            list.add(new YandexT9ProtoModels.WordInfo("", true));
        }
        return list;
    }

    private static int computeKeysHash(List<YandexT9ProtoModels.KeyRect> keys) {
        int hash = 1;
        for (int i = 0; i < keys.size(); i++) {
            YandexT9ProtoModels.KeyRect k = keys.get(i);
            if (k == null) {
                hash = 31 * hash;
                continue;
            }
            hash = 31 * hash + k.x;
            hash = 31 * hash + k.y;
            hash = 31 * hash + k.width;
            hash = 31 * hash + k.height;
            hash = 31 * hash + k.charCode;
            if (k.moreKeys != null) {
                for (int mk : k.moreKeys) {
                    hash = 31 * hash + mk;
                }
            }
        }
        return hash;
    }

    private static void safeLogWarn(String message) {
        try {
            Log.w(TAG, message);
        } catch (Throwable ignored) {
            // Ignore stubbed android.util.Log during pure-JVM unit tests.
        }
    }
}
