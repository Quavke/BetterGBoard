package dev.jason.gboardpatches.extension.yandext9.engine;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

import dev.jason.gboardpatches.extension.yandext9.assets.YandexNativeLibraryLoader;
import dev.jason.gboardpatches.extension.yandext9.assets.YandexT9AssetManager;
import dev.jason.gboardpatches.extension.yandext9.diagnostics.YandexT9Diagnostics;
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
    public static final int MAX_FUZZY_QUERY_LENGTH = 24;

    private static final String TAG = "YandexT9Engine";
    private static final int MAX_POINTER_POINTS = 600;
    private static final int MAX_PROBE_CACHE_ENTRIES = 256;
    private static final int DEFAULT_AUTOCORRECT_TYPE = 0;
    private static final int SELFTEST_WIDTH = 1080;
    private static final int SELFTEST_HEIGHT = 720;
    private static final int SELFTEST_KEY_HEIGHT = 140;
    private static final String EN_BIJECTIVE_ALPHABET = "qwertyuiopasdfghjklzxcvbnm";
    private static final String RU_BIJECTIVE_ALPHABET = "йцукенгшщзфывапролдячсмить";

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

    private static final class CachedLayoutGeometry {
        final String layoutId;
        final int width;
        final int height;
        final int mostCommonKeyWidth;
        final int mostCommonKeyHeight;
        final int keysHash;
        final List<YandexT9ProtoModels.KeyRect> keys;

        CachedLayoutGeometry(
                String layoutId,
                int width,
                int height,
                int mostCommonKeyWidth,
                int mostCommonKeyHeight,
                int keysHash,
                List<YandexT9ProtoModels.KeyRect> keys
        ) {
            this.layoutId = layoutId;
            this.width = width;
            this.height = height;
            this.mostCommonKeyWidth = mostCommonKeyWidth;
            this.mostCommonKeyHeight = mostCommonKeyHeight;
            this.keysHash = keysHash;
            this.keys = Collections.unmodifiableList(new ArrayList<>(keys));
        }
    }

    private static final class BoundedProbeCache extends LinkedHashMap<String, Boolean> {
        private static final long serialVersionUID = 1L;
        private final int maxEntries;

        BoundedProbeCache(int maxEntries) {
            super(64, 0.75f, true);
            this.maxEntries = maxEntries;
        }

        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
            return size() > maxEntries;
        }
    }

    private static volatile YandexT9Engine instance;

    private final Context appContext;
    private final YandexT9AssetManager assetManager;
    private final NativeOps nativeOps;
    private final ExecutorService saveExecutor;
    private final Object lock = new Object();

    private boolean nativeLoaded;
    private volatile boolean nativeLoadedFast;
    private String lastNativeLoadError = "";
    private boolean multiAutoccInitialized;
    private final Map<String, OpenedDictionary> openedDictionaries = new LinkedHashMap<>();
    private final ConcurrentHashMap<String, Boolean> openedLocalesFast = new ConcurrentHashMap<>();
    private final Map<String, CachedProximity> proximityCache = new LinkedHashMap<>();
    private final Map<String, CachedLayoutGeometry> layoutGeometries = new LinkedHashMap<>();
    private final Map<String, CachedProximity> companionProximityCache = new LinkedHashMap<>();
    private final Map<String, Boolean> duplicateCharProbeCache =
            new BoundedProbeCache(MAX_PROBE_CACHE_ENTRIES);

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

    /**
     * Lock-free fast check for whether native library loading has succeeded. Safe on Main UI thread.
     */
    public boolean isNativeLoadedFast() {
        return nativeLoadedFast;
    }

    /**
     * Lock-free fast check for whether {@code locale}'s dictionary is already open and ready.
     * Never acquires {@code lock} and never touches disk (uses cached {@link YandexT9AssetManager}).
     */
    public boolean isLocaleReadyFast(String locale) {
        String lang = normalizeLocale(locale);
        if (lang == null) {
            return false;
        }
        if (!Boolean.TRUE.equals(openedLocalesFast.get(lang))) {
            return false;
        }
        if (assetManager != null
                && (!assetManager.isCoreEngineReady() || !assetManager.isLanguageDownloaded(lang))) {
            openedLocalesFast.remove(lang);
            return false;
        }
        return true;
    }

    /**
     * Triggers off-UI-thread dictionary opening for {@code locale} when not already ready.
     */
    public void ensureLoadedForLocaleAsync(final String locale) {
        if (isLocaleReadyFast(locale)) {
            return;
        }
        if (saveExecutor == null || saveExecutor.isShutdown()) {
            return;
        }
        try {
            saveExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    ensureLoadedForLocale(locale);
                }
            });
        } catch (Throwable t) {
            safeLogWarn("ensureLoadedForLocaleAsync failed for " + locale + ": " + t.getMessage());
            YandexT9Diagnostics.recordError("ensureLoadedForLocaleAsync:" + locale, t);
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
            YandexT9Diagnostics.recordError("ensureLoadedForLocale:" + locale, t);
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
                layoutGeometries.put(lang, new CachedLayoutGeometry(
                        resolvedLayoutId,
                        width,
                        height,
                        mostCommonKeyWidth,
                        mostCommonKeyHeight,
                        keysHash,
                        keys
                ));
                CachedProximity existing = proximityCache.get(lang);
                if (existing != null && existing.handle != 0L && newKey.equals(existing.key)) {
                    return;
                }
                if (existing != null && existing.handle != 0L) {
                    releaseProximityHandleQuietly(existing.handle);
                    proximityCache.remove(lang);
                }
                String companion = companionBilingualLocale(lang);
                if (companion != null) {
                    String compCacheKey = companionProximityCacheKey(lang, companion);
                    CachedProximity oldComp = companionProximityCache.remove(compCacheKey);
                    if (oldComp != null && oldComp.handle != 0L) {
                        releaseProximityHandleQuietly(oldComp.handle);
                    }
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
                YandexT9Diagnostics.recordProximity(lang, newHandle, keys.size());
                if (newHandle != 0L) {
                    proximityCache.put(lang, new CachedProximity(newKey, newHandle));
                } else {
                    safeLogWarn("createProximityInfo returned handle=0 for " + lang);
                }
            }
        } catch (Throwable t) {
            safeLogWarn("updateKeyboardLayout failed for " + locale + ": " + t.getMessage());
            YandexT9Diagnostics.recordError("updateKeyboardLayout:" + locale, t);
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
        return querySuggestions(
                locale,
                typedInput,
                points,
                prevWords,
                startOfSentence,
                fullContext,
                packageName,
                isSwipe,
                YandexT9ProtoModels.CAP_MODE_LOWER,
                isAutocorrectEnabledDefault()
        );
    }

    public YandexT9ProtoModels.SuggestionsResult querySuggestions(
            String locale,
            String typedInput,
            List<YandexT9ProtoModels.TouchPoint> points,
            List<String> prevWords,
            boolean startOfSentence,
            String fullContext,
            String packageName,
            boolean isSwipe,
            int capitalizationMode,
            boolean autocorrectEnabled
    ) {
        try {
            String lang = normalizeLocale(locale);
            if (lang == null || !ensureLoadedForLocale(lang)) {
                return YandexT9ProtoModels.SuggestionsResult.empty();
            }
            synchronized (lock) {
                CachedProximity proximity = proximityCache.get(lang);
                long proximityHandle = proximity != null ? proximity.handle : 0L;
                return querySuggestionsWithProximityLocked(
                        lang,
                        proximityHandle,
                        0L,
                        typedInput,
                        points,
                        prevWords,
                        startOfSentence,
                        fullContext,
                        packageName,
                        isSwipe,
                        capitalizationMode,
                        autocorrectEnabled
                );
            }
        } catch (Throwable t) {
            safeLogWarn("querySuggestions failed for " + locale + ": " + t.getMessage());
            YandexT9Diagnostics.recordError("querySuggestions:" + locale, t);
            return YandexT9ProtoModels.SuggestionsResult.empty();
        }
    }

    /**
     * Pure-Java bijective 26-letter ЙЦУКЕН ↔ QWERTY cross-layout remapper preserving per-character
     * case. Returns {@code null} for unsupported locale pairs or if any character falls outside the
     * 26-letter bijective map (so Russian letters like ж/х/ъ/э/б/ю/ё, digits, or punctuation are
     * never garbled).
     */
    public static String remapCrossLayout(String input, String fromLocale, String toLocale) {
        if (input == null || input.isEmpty()) {
            return null;
        }
        String from = extractBaseLocale(fromLocale);
        String to = extractBaseLocale(toLocale);
        String sourceAlphabet;
        String targetAlphabet;
        if ("ru".equals(from) && "en".equals(to)) {
            sourceAlphabet = RU_BIJECTIVE_ALPHABET;
            targetAlphabet = EN_BIJECTIVE_ALPHABET;
        } else if ("en".equals(from) && "ru".equals(to)) {
            sourceAlphabet = EN_BIJECTIVE_ALPHABET;
            targetAlphabet = RU_BIJECTIVE_ALPHABET;
        } else {
            return null;
        }

        StringBuilder out = new StringBuilder(input.length());
        for (int i = 0; i < input.length(); i++) {
            char ch = input.charAt(i);
            boolean upper = Character.isUpperCase(ch);
            char lower = Character.toLowerCase(ch);
            int idx = sourceAlphabet.indexOf(lower);
            if (idx < 0) {
                return null;
            }
            char mapped = targetAlphabet.charAt(idx);
            out.append(upper ? Character.toUpperCase(mapped) : mapped);
        }
        return out.toString();
    }

    private YandexT9ProtoModels.SuggestionsResult querySuggestionsWithProximityLocked(
            String lang,
            long proximityHandle,
            long companionProximityOverride,
            String typedInput,
            List<YandexT9ProtoModels.TouchPoint> points,
            List<String> prevWords,
            boolean startOfSentence,
            String fullContext,
            String packageName,
            boolean isSwipe,
            int capitalizationMode,
            boolean autocorrectEnabled
    ) {
        OpenedDictionary primary = openedDictionaries.get(lang);
        if (primary == null || primary.handle == 0L) {
            return YandexT9ProtoModels.SuggestionsResult.empty();
        }

        String safeInput = isSwipe ? "" : (typedInput != null ? typedInput : "");
        if (!isSwipe && safeInput.length() > MAX_FUZZY_QUERY_LENGTH) {
            YandexT9ProtoModels.SuggestionsResult verbatimOnly =
                    new YandexT9ProtoModels.SuggestionsResult(
                            Collections.singletonList(
                                    new YandexT9ProtoModels.SuggestionItem(safeInput, 0, "", null)),
                            false,
                            Collections.<String>emptyList(),
                            false
                    );
            YandexT9Diagnostics.recordSuggestions(lang, safeInput, 1, false, false);
            return verbatimOnly;
        }
        List<YandexT9ProtoModels.TouchPoint> boundedPoints = boundPoints(points);
        List<YandexT9ProtoModels.WordInfo> prevWordsInfo =
                buildPrevWordsInfo(prevWords, startOfSentence);
        List<Integer> optionsArray = YandexT9ProtoModels.buildOptionsArray(
                isSwipe,
                capitalizationMode,
                autocorrectEnabled
        );

        // Always isolate the primary query to the active dictionary session so next-word, swipe,
        // and same-script tap predictions never leak words from an inactive companion language.
        YandexT9ProtoModels.SuggestionsResult primaryResult = querySingleDictionaryLocked(
                primary,
                lang,
                proximityHandle,
                safeInput,
                boundedPoints,
                prevWordsInfo,
                optionsArray,
                packageName,
                fullContext
        );

        YandexT9ProtoModels.SuggestionsResult finalResult = primaryResult;
        if (!isSwipe && safeInput.length() >= 3 && isMultiAutoccEnabled()) {
            YandexT9ProtoModels.SuggestionsResult crossLayoutResult = tryCrossLayoutFallbackLocked(
                    lang,
                    safeInput,
                    primaryResult,
                    companionProximityOverride,
                    boundedPoints,
                    prevWordsInfo,
                    optionsArray,
                    packageName,
                    fullContext,
                    capitalizationMode,
                    autocorrectEnabled
            );
            if (crossLayoutResult != null) {
                finalResult = crossLayoutResult;
            }
        }

        // Never flag an exact character-for-character match as willAutocorrect=true.
        if (!isSwipe
                && !safeInput.isEmpty()
                && finalResult.willAutocorrect
                && !finalResult.suggestions.isEmpty()
                && finalResult.suggestions.get(0) != null
                && safeInput.equals(finalResult.suggestions.get(0).text)) {
            finalResult = new YandexT9ProtoModels.SuggestionsResult(
                    finalResult.suggestions,
                    false,
                    finalResult.emojis,
                    finalResult.isBlocked
            );
        }

        YandexT9Diagnostics.recordSuggestions(
                lang,
                isSwipe ? "<swipe>" : safeInput,
                finalResult.suggestions.size(),
                finalResult.willAutocorrect,
                isSwipe
        );
        return finalResult;
    }

    private YandexT9ProtoModels.SuggestionsResult querySingleDictionaryLocked(
            OpenedDictionary dict,
            String locale,
            long proximityHandle,
            String input,
            List<YandexT9ProtoModels.TouchPoint> boundedPoints,
            List<YandexT9ProtoModels.WordInfo> prevWordsInfo,
            List<Integer> optionsArray,
            String packageName,
            String fullContext
    ) {
        YandexT9ProtoModels.GetSuggestionsRequest request =
                new YandexT9ProtoModels.GetSuggestionsRequest();
        request.dictionarySessions = Collections.singletonList(
                new YandexT9ProtoModels.DictionarySession(
                        dict.handle,
                        YandexT9ProtoModels.DT_MAIN
                )
        );
        request.locale = locale;
        request.proximityInfoHandle = proximityHandle;
        request.points = boundedPoints;
        request.input = input != null ? input : "";
        request.prevWordsInfo = prevWordsInfo;
        request.optionsArray = optionsArray;
        request.packageName = packageName != null ? packageName : "";
        request.isUrgent = true;
        request.fullContext = fullContext != null ? fullContext : "";

        byte[] reqBytes = YandexT9ProtoModels.encodeGetSuggestionsRequest(request);
        byte[] respBytes = nativeOps.getSuggestions(reqBytes);
        return YandexT9ProtoModels.decodeGetSuggestionsResult(respBytes);
    }

    private YandexT9ProtoModels.SuggestionsResult tryCrossLayoutFallbackLocked(
            String activeLang,
            String typedInput,
            YandexT9ProtoModels.SuggestionsResult primaryResult,
            long companionProximityOverride,
            List<YandexT9ProtoModels.TouchPoint> boundedPoints,
            List<YandexT9ProtoModels.WordInfo> prevWordsInfo,
            List<Integer> optionsArray,
            String packageName,
            String fullContext,
            int capitalizationMode,
            boolean autocorrectEnabled
    ) {
        if (typedInput == null || typedInput.length() < 3) {
            return null;
        }
        String companion = companionBilingualLocale(activeLang);
        if (companion == null || !assetManager.isLanguageDownloaded(companion)) {
            return null;
        }
        // Layer 1: Never override a confident active-locale autocorrect or strong active-locale
        // word/prefix/morphological match (e.g. "последние" vs "последний", "сфе" vs "сфера").
        // Separate bare verbatim echoes (e.g. primary echoing OOV "руддщ", "ctujlyz", or
        // ["ghbdtn", "gbs"]) from real primary evidence so genuine RU<->EN recovery isn't blocked.
        if (primaryResult.willAutocorrect) {
            return null;
        }
        String typedLower = typedInput.toLowerCase(Locale.ROOT);
        int primaryMatchKind = classifyPrimaryMatch(primaryResult.suggestions, typedLower);
        if (primaryMatchKind == PRIMARY_MATCH_STRONG_REAL) {
            return null;
        }
        boolean primaryHadBareEcho = (primaryMatchKind == PRIMARY_MATCH_BARE_ECHO_ONLY);
        String remapped = remapCrossLayout(typedInput, activeLang, companion);
        if (remapped == null || remapped.isEmpty()) {
            return null;
        }
        if (!openDictionaryIfNeededLocked(companion)) {
            return null;
        }
        OpenedDictionary secondary = openedDictionaries.get(companion);
        if (secondary == null || secondary.handle == 0L) {
            return null;
        }

        long companionProx = companionProximityOverride != 0L
                ? companionProximityOverride
                : getOrCreateCompanionProximityLocked(activeLang, companion);

        YandexT9ProtoModels.SuggestionsResult companionResult = querySingleDictionaryLocked(
                secondary,
                companion,
                companionProx,
                remapped,
                boundedPoints,
                prevWordsInfo,
                optionsArray,
                packageName,
                fullContext
        );
        if (companionResult.suggestions.isEmpty()) {
            return null;
        }

        String remappedLower = remapped.toLowerCase(Locale.ROOT);
        YandexT9ProtoModels.SuggestionItem exactMatch = null;
        boolean companionHasStrictExtension = false;
        for (int i = 0; i < companionResult.suggestions.size(); i++) {
            YandexT9ProtoModels.SuggestionItem item = companionResult.suggestions.get(i);
            if (item == null || item.text == null || item.text.isEmpty()) {
                continue;
            }
            String candLower = item.text.toLowerCase(Locale.ROOT);
            if (exactMatch == null && candLower.equals(remappedLower)) {
                exactMatch = item;
            }
            // Strict extension ONLY (longer than remappedLower): used ONLY for non-autocorrect
            // completions in Branch (b), NEVER to confirm an echoed OOV non-word prefix like "пше"!
            if (candLower.length() > remappedLower.length() && candLower.startsWith(remappedLower)) {
                companionHasStrictExtension = true;
            }
            if (!companionHasStrictExtension && !item.additionalForms.isEmpty()) {
                for (int f = 0; f < item.additionalForms.size(); f++) {
                    String form = item.additionalForms.get(f);
                    if (form == null || form.isEmpty()) {
                        continue;
                    }
                    String formLower = form.toLowerCase(Locale.ROOT);
                    if (formLower.length() > remappedLower.length()
                            && formLower.startsWith(remappedLower)) {
                        companionHasStrictExtension = true;
                        break;
                    }
                }
            }
        }

        YandexT9ProtoModels.SuggestionsResult candidateCrossResult = null;

        // (a) Verified real companion dictionary word (NEVER accept an echoed OOV token like
        // "gjcktlybt" OR an echoed non-word prefix like "git"->"пше" even when "пшеница" exists!):
        //     Layer 2: must be phonotactically plausible in companion script.
        //     Layer 3: must be confirmed as a real dictionary word via morphological additionalForms
        //              OR duplicate-last-char dictionary membership probe ("helloo"->"hello",
        //              "thankss"->"thanks"; "пшее" never returns "пше", "gjcktlybtt" never
        //              returns "gjcktlybt"!).
        if (exactMatch != null
                && (!exactMatch.additionalForms.isEmpty()
                        || isPlausibleTargetWord(remappedLower, companion))) {
            boolean confirmedRealWord = !exactMatch.additionalForms.isEmpty()
                    || confirmWordViaDuplicateCharProbeLocked(
                            secondary,
                            companion,
                            companionProx,
                            remapped,
                            remappedLower,
                            boundedPoints,
                            prevWordsInfo,
                            capitalizationMode,
                            packageName,
                            fullContext
                    );
            if (confirmedRealWord) {
                List<YandexT9ProtoModels.SuggestionItem> promoted =
                        new ArrayList<>(companionResult.suggestions.size());
                promoted.add(new YandexT9ProtoModels.SuggestionItem(
                        remapped,
                        exactMatch.typeFlags,
                        exactMatch.tag,
                        exactMatch.additionalForms
                ));
                for (int i = 0; i < companionResult.suggestions.size(); i++) {
                    YandexT9ProtoModels.SuggestionItem item = companionResult.suggestions.get(i);
                    if (item == null || item.text == null || item.text.isEmpty()) {
                        continue;
                    }
                    if (item.text.toLowerCase(Locale.ROOT).equals(remappedLower)) {
                        continue;
                    }
                    promoted.add(applyCrossLayoutCase(item, remapped, capitalizationMode));
                }
                boolean willAc = autocorrectEnabled && typedInput.length() >= 3;
                candidateCrossResult = new YandexT9ProtoModels.SuggestionsResult(
                        promoted,
                        willAc,
                        companionResult.emojis,
                        companionResult.isBlocked
                );
            }
        }

        // (b) Wrong-layout typo (high-confidence 1-edit, len>=5, matching first char) or strict
        //     prefix completion (non-autocorrect suggestion bar only, e.g. "Оудд" -> "Jelly").
        //     Never surface or auto-commit unconfirmed echoed verbatim OOV strings or loose guesses!
        if (candidateCrossResult == null) {
            boolean strongCompanionTypo = companionResult.willAutocorrect
                    && typedInput.length() >= 5
                    && isStrongCompanionTypoCorrection(
                            companionResult.suggestions, remappedLower, companion);
            if (strongCompanionTypo || companionHasStrictExtension) {
                List<YandexT9ProtoModels.SuggestionItem> cased =
                        new ArrayList<>(companionResult.suggestions.size());
                for (int i = 0; i < companionResult.suggestions.size(); i++) {
                    YandexT9ProtoModels.SuggestionItem item = companionResult.suggestions.get(i);
                    if (item == null || item.text == null || item.text.isEmpty()) {
                        continue;
                    }
                    String candLower = item.text.toLowerCase(Locale.ROOT);
                    // Never surface an unconfirmed verbatim echo of remapped gibberish / non-word prefix.
                    if (candLower.equals(remappedLower)) {
                        continue;
                    }
                    if (item.additionalForms.isEmpty()
                            && !isPlausibleTargetWord(candLower, companion)) {
                        continue;
                    }
                    cased.add(applyCrossLayoutCase(item, remapped, capitalizationMode));
                }
                if (!cased.isEmpty()) {
                    boolean willAc = autocorrectEnabled && strongCompanionTypo;
                    candidateCrossResult = new YandexT9ProtoModels.SuggestionsResult(
                            cased,
                            willAc,
                            companionResult.emojis,
                            companionResult.isBlocked
                    );
                }
            }
        }

        if (candidateCrossResult == null) {
            return null;
        }

        // Lazy primary membership probe: if primary had a bare verbatim echo (which could be EITHER
        // a real active word like "git"/"кек"/"привет" OR an OOV echo like "руддщ"/"ctujlyz"),
        // verify active-language membership ONLY now that companion produced a candidate.
        // Active language always wins when confirmed (zero extra JNI calls on normal typing).
        if (primaryHadBareEcho) {
            OpenedDictionary primary = openedDictionaries.get(activeLang);
            CachedProximity primaryProxCached = proximityCache.get(activeLang);
            long primaryProx = primaryProxCached != null ? primaryProxCached.handle : 0L;
            if (primary != null && primary.handle != 0L
                    && confirmWordViaDuplicateCharProbeLocked(
                            primary,
                            activeLang,
                            primaryProx,
                            typedInput,
                            typedLower,
                            boundedPoints,
                            prevWordsInfo,
                            capitalizationMode,
                            packageName,
                            fullContext
                    )) {
                return null;
            }
        }

        return candidateCrossResult;
    }

    private boolean confirmWordViaDuplicateCharProbeLocked(
            OpenedDictionary secondary,
            String companion,
            long companionProx,
            String remapped,
            String remappedLower,
            List<YandexT9ProtoModels.TouchPoint> boundedPoints,
            List<YandexT9ProtoModels.WordInfo> prevWordsInfo,
            int capitalizationMode,
            String packageName,
            String fullContext
    ) {
        if (remapped == null || remapped.length() < 3
                || remappedLower == null || remappedLower.length() < 3) {
            return false;
        }
        String cacheKey = (companion != null ? companion : "") + '\0' + remappedLower;
        Boolean cached = duplicateCharProbeCache.get(cacheKey);
        if (cached != null) {
            return cached.booleanValue();
        }
        char lastChar = remapped.charAt(remapped.length() - 1);
        String probeInput = remapped + lastChar;
        List<YandexT9ProtoModels.TouchPoint> probePoints;
        if (boundedPoints != null && !boundedPoints.isEmpty()) {
            List<YandexT9ProtoModels.TouchPoint> extended =
                    new ArrayList<>(boundedPoints.size() + 1);
            extended.addAll(boundedPoints);
            YandexT9ProtoModels.TouchPoint lastPt =
                    boundedPoints.get(boundedPoints.size() - 1);
            extended.add(new YandexT9ProtoModels.TouchPoint(
                    lastPt.x,
                    lastPt.y,
                    lastPt.timestampMs + 60,
                    lastPt.pointerId
            ));
            probePoints = extended;
        } else {
            probePoints = Collections.emptyList();
        }
        List<Integer> probeOptions = YandexT9ProtoModels.buildOptionsArray(
                false, capitalizationMode, true);
        YandexT9ProtoModels.SuggestionsResult probeResult = querySingleDictionaryLocked(
                secondary,
                companion,
                companionProx,
                probeInput,
                probePoints,
                prevWordsInfo,
                probeOptions,
                packageName,
                fullContext
        );
        boolean confirmed = containsExactWord(probeResult.suggestions, remappedLower);
        duplicateCharProbeCache.put(cacheKey, Boolean.valueOf(confirmed));
        return confirmed;
    }

    private static boolean containsExactWord(
            List<YandexT9ProtoModels.SuggestionItem> suggestions,
            String targetLower
    ) {
        if (suggestions == null || suggestions.isEmpty() || targetLower == null || targetLower.isEmpty()) {
            return false;
        }
        for (int i = 0; i < suggestions.size(); i++) {
            YandexT9ProtoModels.SuggestionItem item = suggestions.get(i);
            if (item == null || item.text == null || item.text.isEmpty()) {
                continue;
            }
            if (item.text.toLowerCase(Locale.ROOT).equals(targetLower)) {
                return true;
            }
            for (int f = 0; f < item.additionalForms.size(); f++) {
                String form = item.additionalForms.get(f);
                if (form != null && form.toLowerCase(Locale.ROOT).equals(targetLower)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static final int PRIMARY_MATCH_NONE = 0;
    private static final int PRIMARY_MATCH_BARE_ECHO_ONLY = 1;
    private static final int PRIMARY_MATCH_STRONG_REAL = 2;

    /**
     * Classifies primary-locale suggestions into:
     * <ul>
     *   <li>{@link #PRIMARY_MATCH_STRONG_REAL}: verified dictionary evidence in the active locale
     *       (strict extension, morphological {@code additionalForms}, or close non-identical
     *       morphological neighbor like {@code "последние"} vs {@code "последний"}).</li>
     *   <li>{@link #PRIMARY_MATCH_BARE_ECHO_ONLY}: only an exact verbatim echo with empty
     *       {@code additionalForms} (could be either a real word like {@code "git"} or an OOV echo
     *       like {@code "руддщ"}/{@code "ctujlyz"}/{@code ["ghbdtn","gbs"]}).</li>
     *   <li>{@link #PRIMARY_MATCH_NONE}: no active-locale match.</li>
     * </ul>
     */
    private static int classifyPrimaryMatch(
            List<YandexT9ProtoModels.SuggestionItem> suggestions,
            String lowerInput
    ) {
        if (suggestions == null || suggestions.isEmpty() || lowerInput.isEmpty()) {
            return PRIMARY_MATCH_NONE;
        }
        boolean sawBareEcho = false;
        for (int i = 0; i < suggestions.size(); i++) {
            YandexT9ProtoModels.SuggestionItem item = suggestions.get(i);
            if (item == null || item.text == null || item.text.isEmpty()) {
                continue;
            }
            String candLower = item.text.toLowerCase(Locale.ROOT);
            if (candLower.equals(lowerInput)) {
                if (!item.additionalForms.isEmpty()) {
                    return PRIMARY_MATCH_STRONG_REAL;
                }
                sawBareEcho = true;
            } else if (isStrongNonIdenticalActiveMatch(lowerInput, candLower)) {
                return PRIMARY_MATCH_STRONG_REAL;
            }
            for (int f = 0; f < item.additionalForms.size(); f++) {
                String form = item.additionalForms.get(f);
                if (form == null || form.isEmpty()) {
                    continue;
                }
                String formLower = form.toLowerCase(Locale.ROOT);
                if (formLower.equals(lowerInput) || formLower.startsWith(lowerInput)) {
                    return PRIMARY_MATCH_STRONG_REAL;
                }
            }
        }
        return sawBareEcho ? PRIMARY_MATCH_BARE_ECHO_ONLY : PRIMARY_MATCH_NONE;
    }

    private static boolean isStrongNonIdenticalActiveMatch(String lowerInput, String candLower) {
        if (candLower.length() > lowerInput.length() && candLower.startsWith(lowerInput)) {
            return true;
        }
        int inputLen = lowerInput.length();
        if (inputLen >= 5 && levenshteinDistance(lowerInput, candLower) <= 1) {
            return true;
        }
        return inputLen >= 6
                && commonPrefixLength(lowerInput, candLower) >= 4
                && levenshteinDistance(lowerInput, candLower) <= 2;
    }

    private static boolean isStrongCompanionTypoCorrection(
            List<YandexT9ProtoModels.SuggestionItem> suggestions,
            String remappedLower,
            String companionLocale
    ) {
        if (suggestions == null || suggestions.isEmpty()
                || remappedLower == null || remappedLower.length() < 5) {
            return false;
        }
        YandexT9ProtoModels.SuggestionItem top = suggestions.get(0);
        if (top == null || top.text == null || top.text.isEmpty()) {
            return false;
        }
        String topLower = top.text.toLowerCase(Locale.ROOT);
        if (topLower.equals(remappedLower)) {
            return false;
        }
        if (top.additionalForms.isEmpty() && !isPlausibleTargetWord(topLower, companionLocale)) {
            return false;
        }
        if (topLower.charAt(0) != remappedLower.charAt(0)) {
            return false;
        }
        return levenshteinDistance(remappedLower, topLower) <= 1;
    }

    /**
     * Lightweight script/phonotactic plausibility guard rejecting obvious wrong-layout consonant
     * gibberish (e.g. {@code "gjcktlybt"} from Russian {@code "последние"}) before ever promoting
     * or autocorrecting a cross-layout candidate.
     */
    static boolean isPlausibleTargetWord(String wordLower, String targetLocale) {
        if (wordLower == null || wordLower.isEmpty()) {
            return false;
        }
        String base = extractBaseLocale(targetLocale);
        if (wordLower.length() < 3) {
            return true;
        }
        if ("en".equals(base)) {
            int vowels = 0;
            int consonantRun = 0;
            int maxConsonantRun = 0;
            for (int i = 0; i < wordLower.length(); i++) {
                char c = wordLower.charAt(i);
                if (!Character.isLetter(c)) {
                    consonantRun = 0;
                    continue;
                }
                if (c == 'a' || c == 'e' || c == 'i' || c == 'o' || c == 'u' || c == 'y') {
                    vowels++;
                    consonantRun = 0;
                } else {
                    consonantRun++;
                    if (consonantRun > maxConsonantRun) {
                        maxConsonantRun = consonantRun;
                    }
                }
            }
            return vowels >= 1 && maxConsonantRun < 6;
        }
        if ("ru".equals(base)) {
            int vowels = 0;
            int consonantRun = 0;
            int maxConsonantRun = 0;
            for (int i = 0; i < wordLower.length(); i++) {
                char c = wordLower.charAt(i);
                if (!Character.isLetter(c)) {
                    consonantRun = 0;
                    continue;
                }
                if ("аеёиоуыэюя".indexOf(c) >= 0) {
                    vowels++;
                    consonantRun = 0;
                } else if (c != 'ъ' && c != 'ь') {
                    consonantRun++;
                    if (consonantRun > maxConsonantRun) {
                        maxConsonantRun = consonantRun;
                    }
                }
            }
            return vowels >= 1 && maxConsonantRun < 6;
        }
        return true;
    }

    private static int commonPrefixLength(String a, String b) {
        int limit = Math.min(a.length(), b.length());
        int i = 0;
        while (i < limit && a.charAt(i) == b.charAt(i)) {
            i++;
        }
        return i;
    }

    private static int levenshteinDistance(String a, String b) {
        int m = a.length();
        int n = b.length();
        if (m == 0) {
            return n;
        }
        if (n == 0) {
            return m;
        }
        if (Math.abs(m - n) > 3) {
            return Math.abs(m - n);
        }
        int[] prev = new int[n + 1];
        int[] curr = new int[n + 1];
        for (int j = 0; j <= n; j++) {
            prev[j] = j;
        }
        for (int i = 1; i <= m; i++) {
            curr[0] = i;
            char ca = a.charAt(i - 1);
            for (int j = 1; j <= n; j++) {
                int cost = (ca == b.charAt(j - 1)) ? 0 : 1;
                int del = prev[j] + 1;
                int ins = curr[j - 1] + 1;
                int sub = prev[j - 1] + cost;
                curr[j] = Math.min(Math.min(del, ins), sub);
            }
            int[] tmp = prev;
            prev = curr;
            curr = tmp;
        }
        return prev[n];
    }

    private static YandexT9ProtoModels.SuggestionItem applyCrossLayoutCase(
            YandexT9ProtoModels.SuggestionItem item,
            String remappedInput,
            int capitalizationMode
    ) {
        String text = item.text;
        if (text == null || text.isEmpty()) {
            return item;
        }
        boolean allUpper = capitalizationMode == YandexT9ProtoModels.CAP_MODE_ALL_CAPS
                || isAllLettersUpper(remappedInput);
        boolean firstUpper = capitalizationMode == YandexT9ProtoModels.CAP_MODE_FIRST_UPPER
                || (!remappedInput.isEmpty() && Character.isUpperCase(remappedInput.charAt(0)));
        String cased;
        if (allUpper) {
            cased = text.toUpperCase(Locale.ROOT);
        } else if (firstUpper) {
            int cp = text.codePointAt(0);
            if (Character.isUpperCase(cp)) {
                cased = text;
            } else {
                cased = new String(Character.toChars(Character.toTitleCase(cp)))
                        + text.substring(Character.charCount(cp));
            }
        } else {
            cased = text;
        }
        if (cased.equals(text)) {
            return item;
        }
        return new YandexT9ProtoModels.SuggestionItem(
                cased,
                item.typeFlags,
                item.tag,
                item.additionalForms
        );
    }

    private static boolean isAllLettersUpper(String text) {
        if (text == null || text.length() < 2) {
            return false;
        }
        int letters = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isLetter(c)) {
                if (!Character.isUpperCase(c)) {
                    return false;
                }
                letters++;
            }
        }
        return letters >= 2;
    }

    private long getOrCreateCompanionProximityLocked(String fromLang, String toLang) {
        CachedLayoutGeometry geom = layoutGeometries.get(fromLang);
        if (geom == null) {
            CachedProximity fallback = proximityCache.get(toLang);
            return fallback != null ? fallback.handle : 0L;
        }
        String cacheKey = companionProximityCacheKey(fromLang, toLang);
        String compLayoutId = geom.layoutId + "_xlat_" + toLang;
        ProximityKey compKey = new ProximityKey(
                toLang,
                compLayoutId,
                geom.width,
                geom.height,
                geom.mostCommonKeyWidth,
                geom.mostCommonKeyHeight,
                geom.keysHash
        );
        CachedProximity existing = companionProximityCache.get(cacheKey);
        if (existing != null && existing.handle != 0L && compKey.equals(existing.key)) {
            return existing.handle;
        }
        if (existing != null && existing.handle != 0L) {
            releaseProximityHandleQuietly(existing.handle);
            companionProximityCache.remove(cacheKey);
        }
        List<YandexT9ProtoModels.KeyRect> remappedKeys = remapKeyRects(geom.keys, fromLang, toLang);
        if (remappedKeys.isEmpty()) {
            return 0L;
        }
        byte[] descPayload = YandexT9ProtoModels.encodeKeyboardDescription(
                toLang,
                geom.width,
                geom.height,
                geom.mostCommonKeyWidth,
                geom.mostCommonKeyHeight,
                remappedKeys,
                compLayoutId
        );
        byte[] resp = nativeOps.createProximityInfo(descPayload);
        long handle = YandexT9ProtoModels.decodeProximityInfo(resp);
        if (handle != 0L) {
            companionProximityCache.put(cacheKey, new CachedProximity(compKey, handle));
        }
        return handle;
    }

    private static List<YandexT9ProtoModels.KeyRect> remapKeyRects(
            List<YandexT9ProtoModels.KeyRect> sourceKeys,
            String fromLang,
            String toLang
    ) {
        if (sourceKeys == null || sourceKeys.isEmpty()) {
            return Collections.emptyList();
        }
        List<YandexT9ProtoModels.KeyRect> remapped = new ArrayList<>(sourceKeys.size());
        for (int i = 0; i < sourceKeys.size(); i++) {
            YandexT9ProtoModels.KeyRect k = sourceKeys.get(i);
            if (k == null || k.charCode <= 0) {
                continue;
            }
            String mapped = remapCrossLayout(
                    new String(Character.toChars(k.charCode)),
                    fromLang,
                    toLang
            );
            if (mapped != null && !mapped.isEmpty()) {
                int mappedCode = Character.toLowerCase(mapped.codePointAt(0));
                remapped.add(new YandexT9ProtoModels.KeyRect(
                        k.x,
                        k.y,
                        k.width,
                        k.height,
                        mappedCode,
                        null
                ));
            }
        }
        return remapped;
    }

    private static String companionProximityCacheKey(String fromLang, String toLang) {
        return fromLang + "->" + toLang;
    }

    private static String extractBaseLocale(String locale) {
        if (locale == null) {
            return "";
        }
        String normalized = locale.trim().replace('_', '-').toLowerCase(Locale.ROOT);
        int sep = normalized.indexOf('-');
        return sep > 0 ? normalized.substring(0, sep) : normalized;
    }

    /**
     * Runs a synchronous diagnostic self-test of native library loading, dictionary opening,
     * synthetic 1080x720 Russian/English proximity grids, autocorrect, bilingual cross-layout
     * detection, and swipe prediction. Must be called from a background thread.
     */
    public String runSelfTest() {
        StringBuilder report = new StringBuilder(512);
        report.append("=== Yandex T9 Self-Test ===\n");
        try {
            if (assetManager == null) {
                report.append("FAIL: AssetManager unavailable\n");
                return report.toString();
            }
            File nativeDir = assetManager.getNativeLibDir();
            boolean coreReady = assetManager.isCoreEngineReady();
            List<String> downloaded = new ArrayList<>(assetManager.getDownloadedLanguages());
            Collections.sort(downloaded);
            boolean hasRu = assetManager.isLanguageDownloaded("ru");
            boolean hasEn = assetManager.isLanguageDownloaded("en");
            boolean hasMulti = assetManager.isMultiAutoccDownloaded();

            report.append("NativeDir: ").append(nativeDir != null ? nativeDir.getAbsolutePath() : "null").append('\n');
            report.append("CoreReady: ").append(coreReady)
                    .append(" | Downloaded: ").append(downloaded)
                    .append(" | MultiAutoccAsset: ").append(hasMulti).append('\n');

            boolean loaded;
            boolean multiInit;
            String nativeLoadErr = "";
            synchronized (lock) {
                loaded = ensureNativeLoadedLocked();
                if (!loaded) {
                    nativeLoadErr = lastNativeLoadError;
                } else {
                    ensureMultiAutoccInitializedLocked();
                }
                multiInit = multiAutoccInitialized;
            }
            report.append("NativeLoad: ").append(loaded ? "OK" : "FAIL");
            if (!loaded && !nativeLoadErr.isEmpty()) {
                report.append(" (").append(nativeLoadErr).append(')');
            }
            report.append(" | MultiAutoccInit: ").append(multiInit)
                    .append(" (enabled=").append(isMultiAutoccEnabled()).append(")\n");
            if (!loaded) {
                return report.toString();
            }

            List<YandexT9ProtoModels.KeyRect> ruKeys = buildSyntheticRussianKeys();
            List<YandexT9ProtoModels.KeyRect> enKeys = buildSyntheticEnglishKeys();
            long ruProx = 0L;
            long enProx = 0L;
            long ruToEnProx = 0L;
            long enToRuProx = 0L;
            try {
                boolean ruReady = hasRu && ensureLoadedForLocale("ru");
                boolean enReady = hasEn && ensureLoadedForLocale("en");
                report.append("DictOpen: ru=").append(hasRu ? (ruReady ? "OK" : "FAIL") : "SKIP")
                        .append(" en=").append(hasEn ? (enReady ? "OK" : "FAIL") : "SKIP")
                        .append('\n');

                if (ruReady) {
                    ruProx = createTemporaryProximity("ru", "selftest_ru_1080x720", 90, ruKeys);
                    report.append("Proximity(ru): handle=").append(ruProx)
                            .append(" keys=").append(ruKeys.size()).append('\n');
                }
                if (enReady) {
                    enProx = createTemporaryProximity("en", "selftest_en_1080x720", 108, enKeys);
                    report.append("Proximity(en): handle=").append(enProx)
                            .append(" keys=").append(enKeys.size()).append('\n');
                }
                if (ruReady && enReady) {
                    ruToEnProx = createTemporaryProximity(
                            "en", "selftest_ru_to_en_1080x720", 90,
                            remapKeyRects(ruKeys, "ru", "en"));
                    enToRuProx = createTemporaryProximity(
                            "ru", "selftest_en_to_ru_1080x720", 108,
                            remapKeyRects(enKeys, "en", "ru"));
                }

                runSelfTestCase(
                        report,
                        "1. RU typo (привкт)",
                        hasRu && ruReady,
                        hasRu ? "ru dict open failed" : "ru not downloaded",
                        "ru",
                        ruProx,
                        ruToEnProx,
                        "привкт",
                        buildTapPoints(ruKeys, "привкт"),
                        false
                );
                runSelfTestCase(
                        report,
                        "2. RU->EN cross-layout (руддщ)",
                        hasRu && hasEn && ruReady && enReady,
                        (!hasRu || !hasEn) ? "requires ru+en" : "dict open failed",
                        "ru",
                        ruProx,
                        ruToEnProx,
                        "руддщ",
                        buildTapPoints(ruKeys, "руддщ"),
                        false
                );
                runSelfTestCase(
                        report,
                        "3. EN typo (helo)",
                        hasEn && enReady,
                        hasEn ? "en dict open failed" : "en not downloaded",
                        "en",
                        enProx,
                        enToRuProx,
                        "helo",
                        buildTapPoints(enKeys, "helo"),
                        false
                );
                runSelfTestCase(
                        report,
                        "4. EN->RU cross-layout (ghbdtn)",
                        hasRu && hasEn && ruReady && enReady,
                        (!hasRu || !hasEn) ? "requires ru+en" : "dict open failed",
                        "en",
                        enProx,
                        enToRuProx,
                        "ghbdtn",
                        buildTapPoints(enKeys, "ghbdtn"),
                        false
                );
                runSelfTestCase(
                        report,
                        "5. RU swipe (привет)",
                        hasRu && ruReady,
                        hasRu ? "ru dict open failed" : "ru not downloaded",
                        "ru",
                        ruProx,
                        0L,
                        "",
                        buildSwipePoints(ruKeys, "привет"),
                        true
                );
            } finally {
                if (ruProx != 0L || enProx != 0L || ruToEnProx != 0L || enToRuProx != 0L) {
                    synchronized (lock) {
                        if (ruProx != 0L) {
                            releaseProximityHandleQuietly(ruProx);
                        }
                        if (enProx != 0L) {
                            releaseProximityHandleQuietly(enProx);
                        }
                        if (ruToEnProx != 0L) {
                            releaseProximityHandleQuietly(ruToEnProx);
                        }
                        if (enToRuProx != 0L) {
                            releaseProximityHandleQuietly(enToRuProx);
                        }
                    }
                }
            }
        } catch (Throwable t) {
            safeLogWarn("runSelfTest failed: " + t.getMessage());
            YandexT9Diagnostics.recordError("selfTest", t);
            report.append("EXCEPTION: ").append(formatThrowable(t)).append('\n');
        }
        return report.toString();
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
                duplicateCharProbeCache.remove(
                        lang + '\0' + acceptedWord.trim().toLowerCase(Locale.ROOT));
            }
        } catch (Throwable t) {
            safeLogWarn("recordAcceptedWord failed for " + locale + ": " + t.getMessage());
            YandexT9Diagnostics.recordError("recordAcceptedWord:" + locale, t);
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
            YandexT9Diagnostics.recordError("savePersonalDictionariesAsync", t);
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
                for (CachedProximity cached : companionProximityCache.values()) {
                    if (cached != null && cached.handle != 0L) {
                        releaseProximityHandleQuietly(cached.handle);
                    }
                }
                companionProximityCache.clear();
                layoutGeometries.clear();

                for (OpenedDictionary dict : openedDictionaries.values()) {
                    if (dict != null && dict.handle != 0L) {
                        try {
                            nativeOps.closeDictionary(
                                    YandexT9ProtoModels.encodeDictionaryNativeHandle(dict.handle));
                        } catch (Throwable t) {
                            safeLogWarn("closeDictionary during release failed: " + t.getMessage());
                            YandexT9Diagnostics.recordError("closeDictionary", t);
                        }
                    }
                }
                openedDictionaries.clear();
                openedLocalesFast.clear();
                duplicateCharProbeCache.clear();
            }
        } catch (Throwable t) {
            safeLogWarn("release failed: " + t.getMessage());
            YandexT9Diagnostics.recordError("release", t);
        }
    }

    // -------------------------------------------------------------------------
    // Internal helpers
    // -------------------------------------------------------------------------

    private boolean ensureNativeLoadedLocked() {
        if (nativeLoaded) {
            return true;
        }
        File nativeDir = assetManager.getNativeLibDir();
        String dirPath = nativeDir != null ? nativeDir.getAbsolutePath() : "null";
        try {
            nativeOps.loadLibrary(nativeDir);
            nativeLoaded = true;
            nativeLoadedFast = true;
            lastNativeLoadError = "";
            YandexT9Diagnostics.recordNativeLoad(true, dirPath, "");
            return true;
        } catch (Throwable t) {
            String detail = formatNativeLoadError(nativeDir, t);
            lastNativeLoadError = detail;
            safeLogWarn("Failed to load Yandex T9 native library: " + detail);
            YandexT9Diagnostics.recordNativeLoad(false, dirPath, detail);
            YandexT9Diagnostics.recordError("nativeLoad", t);
            return false;
        }
    }

    private static String formatNativeLoadError(File nativeDir, Throwable t) {
        String base = formatThrowable(t);
        if (nativeDir == null) {
            return base;
        }
        File lib = new File(nativeDir, "libjni_ykeyboard3.so");
        return base + " [libjni_ykeyboard3.so exists=" + lib.isFile()
                + " len=" + (lib.isFile() ? lib.length() : 0L)
                + " canWrite=" + lib.canWrite() + "]";
    }

    private void ensureMultiAutoccInitializedLocked() {
        if (multiAutoccInitialized || !assetManager.isMultiAutoccDownloaded()) {
            return;
        }
        File multiAutoccFile = assetManager.getMultiAutoccFile();
        if (multiAutoccFile == null || !multiAutoccFile.isFile()) {
            YandexT9Diagnostics.recordMultiAutocc(false, "missing multi_autocc file");
            return;
        }
        try {
            byte[] payload = YandexT9ProtoModels.encodeMultiAutoccInitRequest(
                    multiAutoccFile.getAbsolutePath());
            nativeOps.multiAutoccInit(payload);
            multiAutoccInitialized = true;
            YandexT9Diagnostics.recordMultiAutocc(true, "");
        } catch (Throwable t) {
            safeLogWarn("MultiAutocc init failed: " + t.getMessage());
            YandexT9Diagnostics.recordMultiAutocc(false, formatThrowable(t));
            YandexT9Diagnostics.recordError("multiAutocc", t);
        }
    }

    private boolean openDictionaryIfNeededLocked(String lang) {
        OpenedDictionary existing = openedDictionaries.get(lang);
        if (existing != null && existing.handle != 0L) {
            return true;
        }
        File mainFile = assetManager.getMainDictFile(lang);
        if (mainFile == null || !mainFile.isFile()) {
            String err = "missing main dict file: "
                    + (mainFile != null ? mainFile.getAbsolutePath() : "null");
            safeLogWarn("openDictionary failed for " + lang + ": " + err);
            YandexT9Diagnostics.recordDictOpen(lang, 0L, 0L, err);
            return false;
        }
        long dictBytes = mainFile.length();
        if (dictBytes <= 0L) {
            String err = "empty main dict file: " + mainFile.getAbsolutePath();
            safeLogWarn("openDictionary failed for " + lang + ": " + err);
            YandexT9Diagnostics.recordDictOpen(lang, 0L, dictBytes, err);
            YandexT9Diagnostics.recordError(
                    "dictOpen:" + lang,
                    new IllegalStateException(err)
            );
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
        openParams.dictOffset = 0L;
        openParams.dictSize = dictBytes;
        openParams.isUpdatable = false;
        if (personalFile != null) {
            openParams.personalDictFilename = personalFile.getAbsolutePath();
        }
        openParams.autocorrectType = DEFAULT_AUTOCORRECT_TYPE;
        openParams.enablePersonalization = true;
        openParams.language = lang;
        openParams.tapModelEffect =
                YandexT9ProtoModels.DictionaryOpenParams.DEFAULT_TAP_MODEL_EFFECT;
        openParams.personalizationEffect =
                YandexT9ProtoModels.DictionaryOpenParams.DEFAULT_PERSONALIZATION_EFFECT;
        openParams.maxRelativeScoreGap =
                YandexT9ProtoModels.DictionaryOpenParams.DEFAULT_MAX_RELATIVE_SCORE_GAP;
        openParams.minPredictionLength =
                YandexT9ProtoModels.DictionaryOpenParams.DEFAULT_MIN_PREDICTION_LENGTH;
        openParams.maxDistance =
                YandexT9ProtoModels.DictionaryOpenParams.DEFAULT_MAX_DISTANCE;
        openParams.enableGeometricFeatures = true;
        openParams.disableMainBlacklist = false;
        if (blacklistFile != null && blacklistFile.isFile()) {
            openParams.additionalBlacklistPath = blacklistFile.getAbsolutePath();
        }
        openParams.enableAdditionalForms = true;
        openParams.maxRelativeSwipeScoreGap =
                YandexT9ProtoModels.DictionaryOpenParams.DEFAULT_MAX_RELATIVE_SWIPE_SCORE_GAP;
        openParams.tapModelPredictFlags = YandexT9ProtoModels.TPF_DISABLE;

        try {
            byte[] req = YandexT9ProtoModels.encodeDictionaryOpenParams(openParams);
            byte[] resp = nativeOps.openDictionary(req);
            long handle = YandexT9ProtoModels.decodeDictionaryNativeHandle(resp);
            if (handle == 0L) {
                String err = "native open returned handle=0 (respBytes="
                        + (resp != null ? resp.length : -1) + ")";
                safeLogWarn("openDictionary failed for " + lang + ": " + err);
                YandexT9Diagnostics.recordDictOpen(lang, 0L, dictBytes, err);
                return false;
            }
            openedDictionaries.put(lang, new OpenedDictionary(lang, handle, personalFile));
            openedLocalesFast.put(lang, Boolean.TRUE);
            YandexT9Diagnostics.recordDictOpen(lang, handle, dictBytes, "");
            return true;
        } catch (Throwable t) {
            safeLogWarn("openDictionary failed for " + lang + ": " + t.getMessage());
            YandexT9Diagnostics.recordDictOpen(lang, 0L, dictBytes, formatThrowable(t));
            YandexT9Diagnostics.recordError("dictOpen:" + lang, t);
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
            YandexT9Diagnostics.recordError("savePersonalDictionary:" + dict.locale, t);
        }
    }

    private void closeDictionaryLocked(String lang) {
        openedLocalesFast.remove(lang);
        clearProbeCacheForLocaleLocked(lang);
        OpenedDictionary removed = openedDictionaries.remove(lang);
        if (removed != null && removed.handle != 0L) {
            try {
                nativeOps.closeDictionary(
                        YandexT9ProtoModels.encodeDictionaryNativeHandle(removed.handle));
            } catch (Throwable t) {
                safeLogWarn("closeDictionary failed for " + lang + ": " + t.getMessage());
                YandexT9Diagnostics.recordError("closeDictionary:" + lang, t);
            }
        }
    }

    private void clearProbeCacheForLocaleLocked(String lang) {
        if (lang == null || lang.isEmpty() || duplicateCharProbeCache.isEmpty()) {
            return;
        }
        String prefix = lang + '\0';
        Iterator<String> it = duplicateCharProbeCache.keySet().iterator();
        while (it.hasNext()) {
            if (it.next().startsWith(prefix)) {
                it.remove();
            }
        }
    }

    private void releaseProximityHandleQuietly(long handle) {
        try {
            nativeOps.releaseProximityInfo(YandexT9ProtoModels.encodeProximityInfo(handle));
        } catch (Throwable t) {
            safeLogWarn("releaseProximityInfo failed: " + t.getMessage());
            YandexT9Diagnostics.recordError("releaseProximityInfo", t);
        }
    }

    private boolean isMultiAutoccEnabled() {
        if (appContext == null) {
            return true;
        }
        return YandexT9Settings.isMultiAutoccEnabled(appContext);
    }

    private boolean isAutocorrectEnabledDefault() {
        if (appContext == null) {
            return true;
        }
        return YandexT9Settings.isAutocorrectEnabled(appContext);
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

    static List<YandexT9ProtoModels.WordInfo> buildPrevWordsInfo(
            List<String> prevWords,
            boolean startOfSentence
    ) {
        List<YandexT9ProtoModels.WordInfo> list = new ArrayList<>();
        if (prevWords != null) {
            for (int i = prevWords.size() - 1; i >= 0; i--) {
                String word = prevWords.get(i);
                if (word != null && !word.isEmpty()) {
                    list.add(new YandexT9ProtoModels.WordInfo(word, false));
                }
            }
        }
        if (startOfSentence) {
            list.add(new YandexT9ProtoModels.WordInfo("", true));
        }
        return list;
    }

    private long createTemporaryProximity(
            String lang,
            String layoutId,
            int keyWidth,
            List<YandexT9ProtoModels.KeyRect> keys
    ) {
        synchronized (lock) {
            byte[] desc = YandexT9ProtoModels.encodeKeyboardDescription(
                    lang,
                    SELFTEST_WIDTH,
                    SELFTEST_HEIGHT,
                    keyWidth,
                    SELFTEST_KEY_HEIGHT,
                    keys,
                    layoutId
            );
            byte[] resp = nativeOps.createProximityInfo(desc);
            long handle = YandexT9ProtoModels.decodeProximityInfo(resp);
            YandexT9Diagnostics.recordProximity(lang, handle, keys.size());
            return handle;
        }
    }

    private void runSelfTestCase(
            StringBuilder report,
            String label,
            boolean ready,
            String skipReason,
            String locale,
            long proximityHandle,
            long companionProximityHandle,
            String typedInput,
            List<YandexT9ProtoModels.TouchPoint> points,
            boolean isSwipe
    ) {
        report.append(label).append(": ");
        if (!ready) {
            report.append("SKIP (").append(skipReason).append(")\n");
            return;
        }
        if (proximityHandle == 0L) {
            report.append("FAIL (proximity handle=0)\n");
            return;
        }
        long startNs = System.nanoTime();
        try {
            YandexT9ProtoModels.SuggestionsResult res;
            synchronized (lock) {
                res = querySuggestionsWithProximityLocked(
                        locale,
                        proximityHandle,
                        companionProximityHandle,
                        typedInput,
                        points,
                        Collections.<String>emptyList(),
                        true,
                        "",
                        "selftest",
                        isSwipe,
                        YandexT9ProtoModels.CAP_MODE_LOWER,
                        true
                );
            }
            long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
            if (res.suggestions.isEmpty()) {
                report.append("EMPTY (").append(elapsedMs).append("ms) ac=")
                        .append(res.willAutocorrect).append('\n');
                return;
            }
            report.append("OK (").append(elapsedMs).append("ms) ac=")
                    .append(res.willAutocorrect).append(" -> [");
            int limit = Math.min(5, res.suggestions.size());
            for (int i = 0; i < limit; i++) {
                if (i > 0) {
                    report.append(", ");
                }
                report.append(res.suggestions.get(i).text);
            }
            report.append("]\n");
        } catch (Throwable t) {
            long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
            YandexT9Diagnostics.recordError("selfTest:" + label, t);
            report.append("FAIL (").append(elapsedMs).append("ms) ")
                    .append(formatThrowable(t)).append('\n');
        }
    }

    static List<YandexT9ProtoModels.KeyRect> buildSyntheticRussianKeys() {
        List<YandexT9ProtoModels.KeyRect> keys = new ArrayList<>(32);
        addSyntheticRow(keys, "йцукенгшщзхъ", 0, 60, 90, SELFTEST_KEY_HEIGHT);
        addSyntheticRow(keys, "фывапролджэ", 45, 220, 90, SELFTEST_KEY_HEIGHT);
        addSyntheticRow(keys, "ячсмитьбю", 135, 380, 90, SELFTEST_KEY_HEIGHT);
        return keys;
    }

    static List<YandexT9ProtoModels.KeyRect> buildSyntheticEnglishKeys() {
        List<YandexT9ProtoModels.KeyRect> keys = new ArrayList<>(26);
        addSyntheticRow(keys, "qwertyuiop", 0, 60, 108, SELFTEST_KEY_HEIGHT);
        addSyntheticRow(keys, "asdfghjkl", 54, 220, 108, SELFTEST_KEY_HEIGHT);
        addSyntheticRow(keys, "zxcvbnm", 162, 380, 108, SELFTEST_KEY_HEIGHT);
        return keys;
    }

    private static void addSyntheticRow(
            List<YandexT9ProtoModels.KeyRect> out,
            String rowChars,
            int startX,
            int y,
            int keyWidth,
            int keyHeight
    ) {
        for (int i = 0; i < rowChars.length(); i++) {
            char ch = rowChars.charAt(i);
            int[] moreKeys = (ch == 'е') ? new int[]{'ё'} : null;
            out.add(new YandexT9ProtoModels.KeyRect(
                    startX + (i * keyWidth),
                    y,
                    keyWidth,
                    keyHeight,
                    ch,
                    moreKeys
            ));
        }
    }

    private static YandexT9ProtoModels.KeyRect findKey(
            List<YandexT9ProtoModels.KeyRect> keys,
            char ch
    ) {
        char lower = Character.toLowerCase(ch);
        for (int i = 0; i < keys.size(); i++) {
            YandexT9ProtoModels.KeyRect key = keys.get(i);
            if (key.charCode == lower) {
                return key;
            }
        }
        return null;
    }

    private static List<YandexT9ProtoModels.TouchPoint> buildTapPoints(
            List<YandexT9ProtoModels.KeyRect> keys,
            String word
    ) {
        List<YandexT9ProtoModels.TouchPoint> points = new ArrayList<>(word.length());
        for (int i = 0; i < word.length(); i++) {
            YandexT9ProtoModels.KeyRect key = findKey(keys, word.charAt(i));
            if (key != null) {
                points.add(new YandexT9ProtoModels.TouchPoint(
                        key.x + (key.width / 2),
                        key.y + (key.height / 2),
                        i * 80,
                        0
                ));
            }
        }
        return points;
    }

    private static List<YandexT9ProtoModels.TouchPoint> buildSwipePoints(
            List<YandexT9ProtoModels.KeyRect> keys,
            String word
    ) {
        List<YandexT9ProtoModels.KeyRect> path = new ArrayList<>(word.length());
        for (int i = 0; i < word.length(); i++) {
            YandexT9ProtoModels.KeyRect key = findKey(keys, word.charAt(i));
            if (key != null) {
                path.add(key);
            }
        }
        List<YandexT9ProtoModels.TouchPoint> points = new ArrayList<>();
        if (path.isEmpty()) {
            return points;
        }
        int timestampMs = 0;
        int stepsPerSegment = 6;
        for (int i = 0; i < path.size(); i++) {
            YandexT9ProtoModels.KeyRect cur = path.get(i);
            int cx = cur.x + (cur.width / 2);
            int cy = cur.y + (cur.height / 2);
            if (i == 0) {
                points.add(new YandexT9ProtoModels.TouchPoint(cx, cy, timestampMs, 0));
                continue;
            }
            YandexT9ProtoModels.KeyRect prev = path.get(i - 1);
            int px = prev.x + (prev.width / 2);
            int py = prev.y + (prev.height / 2);
            for (int step = 1; step <= stepsPerSegment; step++) {
                timestampMs += 15;
                int ix = px + ((cx - px) * step) / stepsPerSegment;
                int iy = py + ((cy - py) * step) / stepsPerSegment;
                points.add(new YandexT9ProtoModels.TouchPoint(ix, iy, timestampMs, 0));
            }
        }
        return points;
    }

    private static String formatThrowable(Throwable t) {
        if (t == null) {
            return "null";
        }
        String msg = t.getMessage();
        return t.getClass().getSimpleName()
                + (msg != null && !msg.isEmpty() ? ": " + msg : "");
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
