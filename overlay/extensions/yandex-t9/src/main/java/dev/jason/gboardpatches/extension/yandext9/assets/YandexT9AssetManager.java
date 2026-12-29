package dev.jason.gboardpatches.extension.yandext9.assets;

import android.content.Context;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import dev.jason.gboardpatches.extension.yandext9.diagnostics.YandexT9Diagnostics;

/**
 * Offline-first manager for downloading, verifying (SHA-256 / MD5), unpacking (with Zip Slip
 * protection), and storing Yandex T9 native libraries, dictionaries, shared models, and the
 * optional {@code neurocorrect} GGUF model inside Gboard's private storage.
 */
public final class YandexT9AssetManager {
    private static final String TAG = "YandexT9AssetManager";
    private static final String NATIVE_DIR_NAME = "yandex_t9_native";
    private static final String DATA_DIR_NAME = "yandex_t9";
    private static final String SHARED_SUBDIR = "shared";
    private static final String DICTS_SUBDIR = "dicts";
    private static final String PERSONAL_SUBDIR = "personal";

    private static final String SHARED_MULTI_AUTOCC = "multi_autocc";
    private static final String SHARED_WHITELIST = "whitelist";
    private static final String SHARED_NEUROCORRECT = "neurocorrect";

    private static final int IO_BUFFER_SIZE = 32768;
    private static final int CONNECT_TIMEOUT_MS = 20_000;
    private static final int READ_TIMEOUT_MS = 30_000;
    private static final int MAX_REDIRECTS = 5;
    private static final int MAX_ZIP_ENTRIES = 1024;
    private static final long MIN_ZIP_BOMB_LIMIT_BYTES = 512L * 1024L * 1024L;
    private static final String USER_AGENT = "BetterGBoard-YandexT9/1.0";

    public interface ProgressListener {
        void onProgress(String stage, long bytesRead, long totalBytes);
    }

    interface CatalogLoader {
        YandexT9AssetCatalog load() throws IOException;
    }

    private static volatile YandexT9AssetManager instance;

    private final Context appContext;
    private final File nativeLibDir;
    private final File dataRootDir;
    private final CatalogLoader catalogLoader;
    private final Object catalogLock = new Object();
    private final Object downloadLock = new Object();
    private volatile YandexT9AssetCatalog cachedCatalog;
    private volatile Boolean cachedCoreReady;
    private volatile Boolean cachedMultiAutoccDownloaded;
    private final ConcurrentHashMap<String, Boolean> cachedLangDownloaded = new ConcurrentHashMap<>();

    private YandexT9AssetManager(Context appContext, File nativeLibDir, File dataRootDir,
            YandexT9AssetCatalog preloadedCatalog, CatalogLoader catalogLoader) {
        this.appContext = appContext;
        this.nativeLibDir = nativeLibDir;
        this.dataRootDir = dataRootDir;
        this.cachedCatalog = preloadedCatalog;
        this.catalogLoader = catalogLoader;
    }

    /**
     * Explicit directory-backed constructor for isolated storage layouts and JVM unit tests.
     */
    public YandexT9AssetManager(File nativeLibDir, File dataRootDir, YandexT9AssetCatalog catalog) {
        this(null, nativeLibDir, dataRootDir, catalog, null);
    }

    /** Package-private constructor for JVM tests verifying catalog load retry behavior. */
    YandexT9AssetManager(File nativeLibDir, File dataRootDir, CatalogLoader catalogLoader) {
        this(null, nativeLibDir, dataRootDir, null, catalogLoader);
    }

    public static YandexT9AssetManager getInstance(Context context) {
        YandexT9AssetManager current = instance;
        if (current != null) {
            return current;
        }
        synchronized (YandexT9AssetManager.class) {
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
            Context storageCtx = resolveStorageContext(appCtx);
            File nativeRoot = storageCtx.getDir(NATIVE_DIR_NAME, Context.MODE_PRIVATE);
            File nativeAbiDir = new File(nativeRoot, YandexNativeLibraryLoader.SUPPORTED_ABI);
            File dataRoot = new File(storageCtx.getFilesDir(), DATA_DIR_NAME);
            current = new YandexT9AssetManager(appCtx, nativeAbiDir, dataRoot, null, null);
            instance = current;
            return current;
        }
    }

    private static Context resolveStorageContext(Context appContext) {
        try {
            Context dps = appContext.createDeviceProtectedStorageContext();
            if (dps != null && dps.getFilesDir() != null) {
                return dps;
            }
        } catch (Throwable ignored) {
            // Fallback to credential-encrypted storage context.
        }
        return appContext;
    }

    public YandexT9AssetCatalog getCatalog() {
        YandexT9AssetCatalog catalog = cachedCatalog;
        if (catalog != null) {
            return catalog;
        }
        synchronized (catalogLock) {
            catalog = cachedCatalog;
            if (catalog != null) {
                return catalog;
            }
            try {
                catalog = catalogLoader != null
                        ? catalogLoader.load()
                        : YandexT9AssetCatalog.loadFromAssets(appContext);
            } catch (Throwable t) {
                safeLogWarn("Failed to load Yandex T9 asset catalog: " + t.getMessage());
                YandexT9Diagnostics.recordError("assetCatalog", t);
                return YandexT9AssetCatalog.empty();
            }
            if (catalog != null && !isCatalogEmpty(catalog)) {
                cachedCatalog = catalog;
                invalidateCache();
                return catalog;
            }
            return catalog != null ? catalog : YandexT9AssetCatalog.empty();
        }
    }

    /**
     * Clears in-memory file-presence caches so subsequent queries re-check disk state.
     */
    public void invalidateCache() {
        cachedCoreReady = null;
        cachedMultiAutoccDownloaded = null;
        cachedLangDownloaded.clear();
    }

    private static boolean isCatalogEmpty(YandexT9AssetCatalog catalog) {
        return catalog.getAllLanguageCodes().isEmpty()
                && catalog.getT9NativeLibs().isEmpty()
                && catalog.getNeurocorrectNativeLibs().isEmpty();
    }

    public File getNativeLibDir() {
        return nativeLibDir;
    }

    public File getDictDir(String lang) {
        String key = resolveSafeLangKey(lang);
        if (key == null) {
            return new File(new File(dataRootDir, DICTS_SUBDIR), "invalid");
        }
        return new File(new File(dataRootDir, DICTS_SUBDIR), key);
    }

    public File getMainDictFile(String lang) {
        String key = resolveSafeLangKey(lang);
        if (key == null) {
            return null;
        }
        YandexT9AssetCatalog.LanguagePack pack = getCatalog().getLanguagePack(key);
        String filename = (pack != null && pack.main != null && !pack.main.executableFile.isEmpty())
                ? pack.main.executableFile
                : ("main_" + key);
        return new File(getDictDir(key), filename);
    }

    public File getBlacklistFile(String lang) {
        String key = resolveSafeLangKey(lang);
        if (key == null) {
            return null;
        }
        YandexT9AssetCatalog.LanguagePack pack = getCatalog().getLanguagePack(key);
        String filename = (pack != null && pack.blacklist != null && !pack.blacklist.executableFile.isEmpty())
                ? pack.blacklist.executableFile
                : ("blacklist_" + key);
        return new File(getDictDir(key), filename);
    }

    public File getMultiAutoccFile() {
        YandexT9AssetCatalog.AssetFileEntry entry = getCatalog().getSharedEntry(SHARED_MULTI_AUTOCC);
        String filename = (entry != null && !entry.executableFile.isEmpty())
                ? entry.executableFile
                : "multi_autocc_shared";
        return new File(getSharedDir(), filename);
    }

    public File getWhitelistFile() {
        YandexT9AssetCatalog.AssetFileEntry entry = getCatalog().getSharedEntry(SHARED_WHITELIST);
        String filename = (entry != null && !entry.executableFile.isEmpty())
                ? entry.executableFile
                : "whitelist_shared";
        return new File(getSharedDir(), filename);
    }

    public File getNeurocorrectModelFile() {
        YandexT9AssetCatalog.AssetFileEntry entry = getCatalog().getSharedEntry(SHARED_NEUROCORRECT);
        String filename = (entry != null && !entry.executableFile.isEmpty())
                ? entry.executableFile
                : "90M_rc_v3_punct-Space-92M-90M_rc_v3_punct-space-Q8_0.gguf";
        return new File(getSharedDir(), filename);
    }

    public File getPersonalDictFile(String lang) {
        String key = resolveSafeLangKey(lang);
        if (key == null) {
            return null;
        }
        File personalDir = new File(dataRootDir, PERSONAL_SUBDIR);
        return new File(personalDir, "personal_" + key + ".dict");
    }

    public boolean isCoreEngineReady() {
        Boolean cached = cachedCoreReady;
        if (cached != null) {
            return cached.booleanValue();
        }
        boolean ready;
        List<YandexT9AssetCatalog.NativeLibEntry> t9Libs = getCatalog().getT9NativeLibs();
        if (t9Libs.isEmpty()) {
            File lib = new File(nativeLibDir, "libjni_ykeyboard3.so");
            ready = lib.isFile() && lib.length() > 0L;
        } else {
            ready = areNativeLibsPresent(t9Libs);
        }
        cachedCoreReady = Boolean.valueOf(ready);
        return ready;
    }

    public boolean isNeurocorrectReady() {
        List<YandexT9AssetCatalog.NativeLibEntry> neuroLibs = getCatalog().getNeurocorrectNativeLibs();
        if (neuroLibs.isEmpty() || !areNativeLibsPresent(neuroLibs)) {
            return false;
        }
        YandexT9AssetCatalog.AssetFileEntry modelEntry = getCatalog().getSharedEntry(SHARED_NEUROCORRECT);
        File modelFile = getNeurocorrectModelFile();
        if (modelFile == null || !modelFile.isFile()) {
            return false;
        }
        if (modelEntry != null && modelEntry.unpackedSize > 0L) {
            return modelFile.length() == modelEntry.unpackedSize;
        }
        return modelFile.length() > 0L;
    }

    public boolean isLanguageDownloaded(String lang) {
        String key = resolveSafeLangKey(lang);
        if (key == null) {
            return false;
        }
        Boolean cached = cachedLangDownloaded.get(key);
        if (cached != null) {
            return cached.booleanValue();
        }
        boolean ready = isLanguageDownloadedUncached(key);
        cachedLangDownloaded.put(key, Boolean.valueOf(ready));
        return ready;
    }

    private boolean isLanguageDownloadedUncached(String key) {
        File mainFile = getMainDictFile(key);
        if (mainFile == null || !mainFile.isFile()) {
            return false;
        }
        YandexT9AssetCatalog.LanguagePack pack = getCatalog().getLanguagePack(key);
        if (pack != null && pack.main != null && pack.main.unpackedSize > 0L) {
            return mainFile.length() == pack.main.unpackedSize;
        }
        return mainFile.length() > 0L;
    }

    public boolean isMultiAutoccDownloaded() {
        Boolean cached = cachedMultiAutoccDownloaded;
        if (cached != null) {
            return cached.booleanValue();
        }
        File file = getMultiAutoccFile();
        boolean ready;
        if (file == null || !file.isFile()) {
            ready = false;
        } else {
            YandexT9AssetCatalog.AssetFileEntry entry = getCatalog().getSharedEntry(SHARED_MULTI_AUTOCC);
            if (entry != null && entry.unpackedSize > 0L) {
                ready = file.length() == entry.unpackedSize;
            } else {
                ready = file.length() > 0L;
            }
        }
        cachedMultiAutoccDownloaded = Boolean.valueOf(ready);
        return ready;
    }

    public Set<String> getDownloadedLanguages() {
        Set<String> result = new LinkedHashSet<>();
        List<String> allCodes = getCatalog().getAllLanguageCodes();
        for (int i = 0; i < allCodes.size(); i++) {
            String code = allCodes.get(i);
            if (isLanguageDownloaded(code)) {
                result.add(code);
            }
        }
        return Collections.unmodifiableSet(result);
    }

    public void downloadPresetRuEn(ProgressListener listener) throws IOException {
        synchronized (downloadLock) {
            invalidateCache();
            try {
                YandexT9AssetCatalog catalog = getCatalog();
                ensureNativeLibsLocked(catalog.getApkSource(), catalog.getT9NativeLibs(), "core_engine", listener);
                downloadSharedIfPresentLocked(catalog, SHARED_MULTI_AUTOCC, listener);
                downloadSharedIfPresentLocked(catalog, SHARED_WHITELIST, listener);
                downloadLanguageLocked(catalog, "ru", listener);
                downloadLanguageLocked(catalog, "en", listener);
            } finally {
                invalidateCache();
            }
        }
    }

    public void downloadLanguage(String lang, ProgressListener listener) throws IOException {
        synchronized (downloadLock) {
            invalidateCache();
            try {
                YandexT9AssetCatalog catalog = getCatalog();
                ensureNativeLibsLocked(catalog.getApkSource(), catalog.getT9NativeLibs(), "core_engine", listener);
                downloadLanguageLocked(catalog, lang, listener);
            } finally {
                invalidateCache();
            }
        }
    }

    public boolean deleteLanguage(String lang) {
        synchronized (downloadLock) {
            String key = resolveSafeLangKey(lang);
            if (key == null) {
                return false;
            }
            try {
                File dictDir = getDictDir(key);
                if (!dictDir.exists()) {
                    return false;
                }
                return deleteRecursively(dictDir);
            } finally {
                cachedLangDownloaded.remove(key);
            }
        }
    }

    public void downloadNeurocorrect(ProgressListener listener) throws IOException {
        synchronized (downloadLock) {
            try {
                YandexT9AssetCatalog catalog = getCatalog();
                ensureNativeLibsLocked(
                        catalog.getApkSource(),
                        catalog.getNeurocorrectNativeLibs(),
                        "neurocorrect_libs",
                        listener
                );
                YandexT9AssetCatalog.AssetFileEntry modelEntry = catalog.getSharedEntry(SHARED_NEUROCORRECT);
                if (modelEntry == null) {
                    throw new IOException("Neurocorrect model entry missing from catalog");
                }
                if (!isFileMatchingSize(getNeurocorrectModelFile(), modelEntry.unpackedSize)) {
                    downloadAndInstallAssetLocked(modelEntry, getSharedDir(), "neurocorrect_model", listener);
                }
            } finally {
                cachedCoreReady = null;
            }
        }
    }

    public boolean deleteNeurocorrect() {
        synchronized (downloadLock) {
            try {
                boolean deletedAny = false;
                File modelFile = getNeurocorrectModelFile();
                if (modelFile != null && modelFile.exists()) {
                    deletedAny |= deleteWritableOrReadOnly(modelFile);
                }
                List<YandexT9AssetCatalog.NativeLibEntry> neuroLibs = getCatalog().getNeurocorrectNativeLibs();
                for (int i = 0; i < neuroLibs.size(); i++) {
                    File libFile = new File(nativeLibDir, neuroLibs.get(i).filename);
                    if (libFile.exists()) {
                        deletedAny |= deleteWritableOrReadOnly(libFile);
                    }
                }
                return deletedAny;
            } finally {
                cachedCoreReady = null;
            }
        }
    }

    public boolean deleteAllPersonalDictionaries() {
        synchronized (downloadLock) {
            File personalDir = new File(dataRootDir, PERSONAL_SUBDIR);
            if (!personalDir.exists()) {
                return true;
            }
            File[] children = personalDir.listFiles();
            if (children == null) {
                return false;
            }
            if (children.length == 0) {
                return true;
            }
            boolean allDeleted = true;
            for (int i = 0; i < children.length; i++) {
                allDeleted &= deleteRecursively(children[i]);
            }
            return allDeleted;
        }
    }

    // -------------------------------------------------------------------------
    // Internal download, verification, and atomic commit helpers
    // -------------------------------------------------------------------------

    private void downloadSharedIfPresentLocked(
            YandexT9AssetCatalog catalog,
            String sharedKey,
            ProgressListener listener
    ) throws IOException {
        YandexT9AssetCatalog.AssetFileEntry entry = catalog.getSharedEntry(sharedKey);
        if (entry == null) {
            return;
        }
        File target = new File(getSharedDir(), entry.executableFile);
        if (isFileMatchingSize(target, entry.unpackedSize)) {
            return;
        }
        downloadAndInstallAssetLocked(entry, getSharedDir(), sharedKey, listener);
    }

    private void downloadLanguageLocked(
            YandexT9AssetCatalog catalog,
            String lang,
            ProgressListener listener
    ) throws IOException {
        String key = catalog.resolveLanguageCode(lang);
        if (key == null || !isSafePathSegment(key)) {
            throw new IOException("Unknown or unsupported language code: " + lang);
        }
        YandexT9AssetCatalog.LanguagePack pack = catalog.getLanguagePack(key);
        if (pack == null || pack.main == null) {
            throw new IOException("Language pack missing main dictionary: " + key);
        }
        File dictDir = getDictDir(key);
        ensureDirectory(dictDir);
        if (!isLanguageDownloadedUncached(key)) {
            downloadAndInstallAssetLocked(pack.main, dictDir, "dict_" + key, listener);
        }
        if (pack.blacklist != null) {
            File blFile = new File(dictDir, pack.blacklist.executableFile);
            if (!isFileMatchingSize(blFile, pack.blacklist.unpackedSize)) {
                downloadAndInstallAssetLocked(pack.blacklist, dictDir, "blacklist_" + key, listener);
            }
        }
    }

    private void ensureNativeLibsLocked(
            YandexT9AssetCatalog.ApkSource apkSource,
            List<YandexT9AssetCatalog.NativeLibEntry> requiredLibs,
            String stage,
            ProgressListener listener
    ) throws IOException {
        if (requiredLibs == null || requiredLibs.isEmpty()) {
            throw new IOException("No native libraries configured for stage: " + stage);
        }
        List<YandexT9AssetCatalog.NativeLibEntry> missingOrInvalid = new ArrayList<>();
        for (int i = 0; i < requiredLibs.size(); i++) {
            YandexT9AssetCatalog.NativeLibEntry entry = requiredLibs.get(i);
            File libFile = new File(nativeLibDir, entry.filename);
            if (!isNativeLibVerified(libFile, entry)) {
                missingOrInvalid.add(entry);
            } else if (libFile.canWrite()) {
                libFile.setReadOnly();
            }
        }
        if (missingOrInvalid.isEmpty()) {
            return;
        }
        if (apkSource == null || apkSource.url.isEmpty()) {
            throw new IOException("APK source URL missing from catalog");
        }
        HttpURLConnection conn = openConnectionFollowingRedirects(apkSource.url);
        try (InputStream raw = new BufferedInputStream(conn.getInputStream(), IO_BUFFER_SIZE)) {
            long totalBytes = apkSource.size > 0L ? apkSource.size : conn.getContentLengthLong();
            extractNativeLibsFromApkStream(raw, missingOrInvalid, stage, totalBytes, listener);
        } finally {
            conn.disconnect();
        }
    }

    /**
     * Streams a ZIP/APK input stream and extracts ONLY the requested {@code .so} entries without
     * persisting the APK to disk, verifying exact byte count and SHA-256 before atomic rename and
     * {@link File#setReadOnly()}.
     */
    void extractNativeLibsFromApkStream(
            InputStream apkStream,
            List<YandexT9AssetCatalog.NativeLibEntry> requestedLibs,
            String stage,
            long totalApkBytes,
            ProgressListener listener
    ) throws IOException {
        ensureDirectory(nativeLibDir);
        Map<String, YandexT9AssetCatalog.NativeLibEntry> remaining = new LinkedHashMap<>();
        for (int i = 0; i < requestedLibs.size(); i++) {
            YandexT9AssetCatalog.NativeLibEntry entry = requestedLibs.get(i);
            if (!isSafePathSegment(entry.filename)) {
                throw new IOException("Unsafe native library filename: " + entry.filename);
            }
            remaining.put(entry.apkEntry, entry);
        }

        CountingInputStream countingStream = new CountingInputStream(apkStream);
        byte[] buffer = new byte[IO_BUFFER_SIZE];
        try (ZipInputStream zis = new ZipInputStream(countingStream)) {
            ZipEntry zipEntry;
            while (!remaining.isEmpty() && (zipEntry = zis.getNextEntry()) != null) {
                String entryName = zipEntry.getName();
                YandexT9AssetCatalog.NativeLibEntry targetSpec = remaining.get(entryName);
                if (targetSpec == null) {
                    zis.closeEntry();
                    notifyProgress(listener, stage, countingStream.getBytesRead(), totalApkBytes);
                    continue;
                }

                File tempFile = new File(nativeLibDir, targetSpec.filename + ".tmp");
                deleteWritableOrReadOnly(tempFile);
                MessageDigest sha256 = newDigest("SHA-256");
                long written = 0L;
                boolean succeeded = false;
                try {
                    try (FileOutputStream fos = new FileOutputStream(tempFile, false)) {
                        int read;
                        while ((read = zis.read(buffer)) != -1) {
                            written += read;
                            if (targetSpec.size > 0L && written > targetSpec.size) {
                                throw new IOException("Native library exceeds expected size for "
                                        + targetSpec.filename
                                        + ": expected=" + targetSpec.size
                                        + " actual>=" + written);
                            }
                            fos.write(buffer, 0, read);
                            sha256.update(buffer, 0, read);
                            notifyProgress(listener, stage, countingStream.getBytesRead(), totalApkBytes);
                        }
                        fos.flush();
                    }

                    if (targetSpec.size > 0L && written != targetSpec.size) {
                        throw new IOException("Size mismatch for " + targetSpec.filename
                                + ": expected=" + targetSpec.size + " actual=" + written);
                    }
                    if (targetSpec.sha256.isEmpty()) {
                        throw new IOException("Missing expected SHA-256 for " + targetSpec.filename);
                    }
                    String actualHash = toLowerHex(sha256.digest());
                    if (!targetSpec.sha256.equalsIgnoreCase(actualHash)) {
                        throw new IOException("SHA-256 mismatch for " + targetSpec.filename
                                + ": expected=" + targetSpec.sha256 + " actual=" + actualHash);
                    }

                    if (!tempFile.setReadOnly() || tempFile.canWrite()) {
                        throw new IOException("Failed to mark native library read-only: "
                                + targetSpec.filename);
                    }
                    File finalFile = new File(nativeLibDir, targetSpec.filename);
                    deleteWritableOrReadOnly(finalFile);
                    if (!tempFile.renameTo(finalFile)) {
                        throw new IOException("Failed to finalize native library: " + targetSpec.filename);
                    }
                    if (finalFile.canWrite()) {
                        deleteWritableOrReadOnly(finalFile);
                        throw new IOException("Finalized native library remains writable: "
                                + targetSpec.filename);
                    }
                    remaining.remove(entryName);
                    succeeded = true;
                } finally {
                    if (!succeeded) {
                        deleteWritableOrReadOnly(tempFile);
                    }
                    zis.closeEntry();
                }
            }
        } finally {
            cachedCoreReady = null;
        }

        if (!remaining.isEmpty()) {
            throw new IOException("Missing native libraries in APK stream: " + remaining.keySet());
        }
        notifyProgress(listener, stage, totalApkBytes > 0L ? totalApkBytes : countingStream.getBytesRead(), totalApkBytes);
    }

    private void downloadAndInstallAssetLocked(
            YandexT9AssetCatalog.AssetFileEntry entry,
            File targetDir,
            String stage,
            ProgressListener listener
    ) throws IOException {
        ensureDirectory(targetDir);
        if (!isSafePathSegment(entry.executableFile)) {
            throw new IOException("Unsafe target executable filename: " + entry.executableFile);
        }
        if (entry.md5.isEmpty()) {
            throw new IOException("Missing expected MD5 for " + stage);
        }
        File tempFile = new File(targetDir, entry.executableFile + ".download.tmp");
        deleteWritableOrReadOnly(tempFile);
        try {
            HttpURLConnection conn = openConnectionFollowingRedirects(entry.url);
            try (InputStream raw = new BufferedInputStream(conn.getInputStream(), IO_BUFFER_SIZE);
                 FileOutputStream fos = new FileOutputStream(tempFile, false)) {
                long totalBytes = entry.downloadSize > 0L ? entry.downloadSize : conn.getContentLengthLong();
                MessageDigest md5 = newDigest("MD5");
                byte[] buffer = new byte[IO_BUFFER_SIZE];
                long bytesRead = 0L;
                int read;
                while ((read = raw.read(buffer)) != -1) {
                    fos.write(buffer, 0, read);
                    md5.update(buffer, 0, read);
                    bytesRead += read;
                    notifyProgress(listener, stage, bytesRead, totalBytes);
                }
                fos.flush();

                String actualMd5 = toLowerHex(md5.digest());
                if (!entry.md5.equalsIgnoreCase(actualMd5)) {
                    throw new IOException("MD5 mismatch for " + stage
                            + ": expected=" + entry.md5 + " actual=" + actualMd5);
                }
            } finally {
                conn.disconnect();
            }

            installVerifiedAssetFile(tempFile, entry, targetDir, true);
        } finally {
            deleteWritableOrReadOnly(tempFile);
        }
    }

    /**
     * Verifies MD5 (when {@code alreadyVerifiedMd5 == false}) and atomically installs a downloaded
     * raw or ZIP asset into {@code targetDir} with strict Zip Slip and zip-bomb checks.
     */
    void installVerifiedAssetFile(
            File tempFile,
            YandexT9AssetCatalog.AssetFileEntry entry,
            File targetDir,
            boolean alreadyVerifiedMd5
    ) throws IOException {
        if (tempFile == null || !tempFile.isFile()) {
            throw new IOException("Temporary downloaded file missing");
        }
        if (!isSafePathSegment(entry.executableFile)) {
            throw new IOException("Unsafe executable file name: " + entry.executableFile);
        }
        ensureDirectory(targetDir);
        if (!alreadyVerifiedMd5) {
            if (entry.md5.isEmpty()) {
                deleteWritableOrReadOnly(tempFile);
                throw new IOException("Missing expected MD5 for " + entry.executableFile);
            }
            String actualMd5 = computeFileDigest(tempFile, "MD5");
            if (!entry.md5.equalsIgnoreCase(actualMd5)) {
                deleteWritableOrReadOnly(tempFile);
                throw new IOException("MD5 mismatch for " + entry.executableFile
                        + ": expected=" + entry.md5 + " actual=" + actualMd5);
            }
        }

        if (!entry.isZip) {
            File targetFile = new File(targetDir, entry.executableFile);
            deleteWritableOrReadOnly(targetFile);
            if (!tempFile.renameTo(targetFile)) {
                throw new IOException("Failed to commit asset file: " + targetFile.getName());
            }
            cachedMultiAutoccDownloaded = null;
            cachedLangDownloaded.clear();
            return;
        }

        File stagingDir = new File(targetDir, ".staging_" + entry.executableFile);
        deleteRecursively(stagingDir);
        ensureDirectory(stagingDir);
        try {
            unpackZipSafely(tempFile, stagingDir, entry.unpackedSize);
            File stagedExecutable = new File(stagingDir, entry.executableFile);
            if (!stagedExecutable.isFile()) {
                throw new IOException("Expected unpacked file missing in archive: " + entry.executableFile);
            }
            moveDirectoryContents(stagingDir, targetDir);
        } finally {
            deleteRecursively(stagingDir);
            cachedMultiAutoccDownloaded = null;
            cachedLangDownloaded.clear();
        }
    }

    static void unpackZipSafely(File zipFile, File destDir, long expectedUnpackedSize) throws IOException {
        String destCanonical = destDir.getCanonicalPath();
        String destCanonicalPrefix = destCanonical.endsWith(File.separator)
                ? destCanonical
                : destCanonical + File.separator;
        long maxTotalBytes = Math.max(
                expectedUnpackedSize > 0L ? expectedUnpackedSize * 2L : 0L,
                MIN_ZIP_BOMB_LIMIT_BYTES
        );
        long totalWritten = 0L;
        int entryCount = 0;
        byte[] buffer = new byte[IO_BUFFER_SIZE];

        try (ZipInputStream zis = new ZipInputStream(
                new BufferedInputStream(new FileInputStream(zipFile), IO_BUFFER_SIZE))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                entryCount++;
                if (entryCount > MAX_ZIP_ENTRIES) {
                    throw new IOException("ZIP archive exceeds maximum allowed entry count");
                }
                String name = entry.getName();
                if (name == null || name.isEmpty()) {
                    zis.closeEntry();
                    continue;
                }
                File outFile = new File(destDir, name).getCanonicalFile();
                String outPath = outFile.getPath();
                if (!outPath.equals(destCanonical) && !outPath.startsWith(destCanonicalPrefix)) {
                    throw new IOException("Blocked Zip Slip path traversal entry: " + name);
                }
                if (entry.isDirectory()) {
                    ensureDirectory(outFile);
                } else {
                    File parent = outFile.getParentFile();
                    if (parent != null) {
                        ensureDirectory(parent);
                    }
                    try (FileOutputStream fos = new FileOutputStream(outFile, false)) {
                        int read;
                        while ((read = zis.read(buffer)) != -1) {
                            totalWritten += read;
                            if (totalWritten > maxTotalBytes) {
                                throw new IOException("ZIP archive exceeds maximum unpacked size limit");
                            }
                            fos.write(buffer, 0, read);
                        }
                        fos.flush();
                    }
                }
                zis.closeEntry();
            }
        }
    }

    private static void moveDirectoryContents(File srcDir, File dstDir) throws IOException {
        File[] children = srcDir.listFiles();
        if (children == null) {
            return;
        }
        for (File child : children) {
            File target = new File(dstDir, child.getName());
            if (child.isDirectory()) {
                ensureDirectory(target);
                moveDirectoryContents(child, target);
            } else {
                deleteWritableOrReadOnly(target);
                if (!child.renameTo(target)) {
                    throw new IOException("Failed to move unpacked file: " + child.getName());
                }
            }
        }
    }

    static HttpURLConnection openConnectionFollowingRedirects(String urlString) throws IOException {
        String current = urlString;
        for (int redirect = 0; redirect <= MAX_REDIRECTS; redirect++) {
            URL url = new URL(current);
            if (!"https".equalsIgnoreCase(url.getProtocol())) {
                throw new IOException("Non-HTTPS URL rejected: " + current);
            }
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestProperty("User-Agent", USER_AGENT);
            conn.setRequestMethod("GET");

            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_MOVED_PERM
                    || code == HttpURLConnection.HTTP_MOVED_TEMP
                    || code == HttpURLConnection.HTTP_SEE_OTHER
                    || code == 307
                    || code == 308) {
                String location = conn.getHeaderField("Location");
                conn.disconnect();
                if (location == null || location.trim().isEmpty()) {
                    throw new IOException("HTTP redirect " + code + " missing Location header");
                }
                current = new URL(url, location).toExternalForm();
                continue;
            }
            if (code != HttpURLConnection.HTTP_OK) {
                conn.disconnect();
                throw new IOException("HTTP request failed (" + code + ") for " + current);
            }
            return conn;
        }
        throw new IOException("Too many HTTP redirects for " + urlString);
    }

    private File getSharedDir() {
        return new File(dataRootDir, SHARED_SUBDIR);
    }

    private boolean areNativeLibsPresent(List<YandexT9AssetCatalog.NativeLibEntry> entries) {
        for (int i = 0; i < entries.size(); i++) {
            YandexT9AssetCatalog.NativeLibEntry entry = entries.get(i);
            File lib = new File(nativeLibDir, entry.filename);
            if (!isFileMatchingSize(lib, entry.size)) {
                return false;
            }
        }
        return true;
    }

    private boolean isNativeLibVerified(File file, YandexT9AssetCatalog.NativeLibEntry entry) {
        if (!isFileMatchingSize(file, entry.size)) {
            return false;
        }
        if (entry.sha256.isEmpty()) {
            return false;
        }
        try {
            return entry.sha256.equalsIgnoreCase(computeFileDigest(file, "SHA-256"));
        } catch (IOException ignored) {
            return false;
        }
    }

    private static boolean isFileMatchingSize(File file, long expectedSize) {
        if (file == null || !file.isFile()) {
            return false;
        }
        if (expectedSize > 0L) {
            return file.length() == expectedSize;
        }
        return file.length() > 0L;
    }

    private String resolveSafeLangKey(String lang) {
        if (lang == null) {
            return null;
        }
        String resolved = getCatalog().resolveLanguageCode(lang);
        if (resolved != null && isSafePathSegment(resolved)) {
            return resolved;
        }
        String fallback = lang.trim().replace('_', '-');
        if (isSafePathSegment(fallback)) {
            return fallback;
        }
        return null;
    }

    private static boolean isSafePathSegment(String segment) {
        if (segment == null || segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
            return false;
        }
        return segment.indexOf('/') < 0 && segment.indexOf('\\') < 0 && segment.indexOf('\0') < 0;
    }

    static String computeFileDigest(File file, String algorithm) throws IOException {
        MessageDigest digest = newDigest(algorithm);
        byte[] buffer = new byte[IO_BUFFER_SIZE];
        try (InputStream in = new FileInputStream(file)) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
        }
        return toLowerHex(digest.digest());
    }

    private static MessageDigest newDigest(String algorithm) throws IOException {
        try {
            return MessageDigest.getInstance(algorithm);
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("Digest algorithm unavailable: " + algorithm, e);
        }
    }

    private static String toLowerHex(byte[] bytes) {
        char[] hexChars = "0123456789abcdef".toCharArray();
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = hexChars[v >>> 4];
            out[i * 2 + 1] = hexChars[v & 0x0F];
        }
        return new String(out);
    }

    private static void ensureDirectory(File dir) throws IOException {
        if (dir.isDirectory()) {
            return;
        }
        if (!dir.mkdirs() && !dir.isDirectory()) {
            throw new IOException("Failed to create directory: " + dir.getAbsolutePath());
        }
    }

    private static boolean deleteWritableOrReadOnly(File file) {
        if (file == null || !file.exists()) {
            return false;
        }
        if (!file.canWrite()) {
            file.setWritable(true);
        }
        return file.delete();
    }

    private static boolean deleteRecursively(File target) {
        if (target == null || !target.exists()) {
            return false;
        }
        if (target.isDirectory()) {
            File[] children = target.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursively(child);
                }
            }
        }
        return deleteWritableOrReadOnly(target);
    }

    private static void notifyProgress(
            ProgressListener listener,
            String stage,
            long bytesRead,
            long totalBytes
    ) {
        if (listener == null) {
            return;
        }
        try {
            listener.onProgress(stage, bytesRead, totalBytes);
        } catch (Throwable ignored) {
            // Never let UI listener errors abort an in-progress download.
        }
    }

    private static void safeLogWarn(String message) {
        try {
            Log.w(TAG, message);
        } catch (Throwable ignored) {
            // Ignore stubbed android.util.Log during pure-JVM unit tests.
        }
    }

    private static final class CountingInputStream extends InputStream {
        private final InputStream delegate;
        private long bytesRead;

        CountingInputStream(InputStream delegate) {
            this.delegate = delegate;
        }

        long getBytesRead() {
            return bytesRead;
        }

        @Override
        public int read() throws IOException {
            int b = delegate.read();
            if (b != -1) {
                bytesRead++;
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = delegate.read(b, off, len);
            if (n > 0) {
                bytesRead += n;
            }
            return n;
        }

        @Override
        public void close() throws IOException {
            delegate.close();
        }
    }
}
