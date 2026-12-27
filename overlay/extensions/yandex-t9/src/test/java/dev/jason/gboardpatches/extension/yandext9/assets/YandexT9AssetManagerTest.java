package dev.jason.gboardpatches.extension.yandext9.assets;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import dev.jason.gboardpatches.extension.yandext9.diagnostics.YandexT9Diagnostics;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class YandexT9AssetManagerTest {

    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void streamsOnlyRequestedSoEntriesVerifiesSha256AndMarksReadOnly() throws Exception {
        byte[] t9SoBytes = "ELF-FAKE-YKEYBOARD3-BINARY-PAYLOAD".getBytes(StandardCharsets.UTF_8);
        byte[] unusedDexBytes = "DEX-SHOULD-NOT-BE-EXTRACTED".getBytes(StandardCharsets.UTF_8);
        String t9Sha256 = hexDigest(t9SoBytes, "SHA-256");

        byte[] apkBytes = buildZipBytes(new String[][]{
                {"classes.dex", new String(unusedDexBytes, StandardCharsets.UTF_8)},
                {"lib/arm64-v8a/libjni_ykeyboard3.so", new String(t9SoBytes, StandardCharsets.UTF_8)},
                {"lib/armeabi-v7a/libjni_ykeyboard3.so", "WRONG-ABI"}
        });

        YandexT9AssetCatalog.NativeLibEntry t9Spec = new YandexT9AssetCatalog.NativeLibEntry(
                "lib/arm64-v8a/libjni_ykeyboard3.so",
                "libjni_ykeyboard3.so",
                t9SoBytes.length,
                t9Sha256
        );

        File nativeDir = tempFolder.newFolder("native");
        File dataDir = tempFolder.newFolder("data");
        YandexT9AssetCatalog catalog = new YandexT9AssetCatalog(
                1,
                new YandexT9AssetCatalog.ApkSource("v9", "https://example.invalid/v9.apk", apkBytes.length, ""),
                Collections.singletonList(t9Spec),
                Collections.<YandexT9AssetCatalog.NativeLibEntry>emptyList(),
                Collections.<String, YandexT9AssetCatalog.AssetFileEntry>emptyMap(),
                Collections.<String, YandexT9AssetCatalog.LanguagePack>emptyMap()
        );

        YandexT9AssetManager manager = new YandexT9AssetManager(nativeDir, dataDir, catalog);
        assertFalse(manager.isCoreEngineReady());

        final List<String> progressStages = new ArrayList<>();
        manager.extractNativeLibsFromApkStream(
                new ByteArrayInputStream(apkBytes),
                Collections.singletonList(t9Spec),
                "core_engine",
                apkBytes.length,
                new YandexT9AssetManager.ProgressListener() {
                    @Override
                    public void onProgress(String stage, long bytesRead, long totalBytes) {
                        progressStages.add(stage);
                    }
                }
        );

        File extracted = new File(nativeDir, "libjni_ykeyboard3.so");
        assertTrue(extracted.isFile());
        assertEquals(t9SoBytes.length, extracted.length());
        assertFalse("Extracted .so must be read-only for Android 14+ DCL", extracted.canWrite());
        assertFalse(new File(nativeDir, "classes.dex").exists());
        assertFalse(new File(nativeDir, "libjni_ykeyboard3.so.tmp").exists());
        assertTrue(manager.isCoreEngineReady());
        assertFalse(progressStages.isEmpty());
    }

    @Test
    public void rejectsCorruptedSha256AndCleansUpTempFile() throws Exception {
        byte[] badPayload = "CORRUPTED-SO".getBytes(StandardCharsets.UTF_8);
        byte[] apkBytes = buildZipBytes(new String[][]{
                {"lib/arm64-v8a/libjni_ykeyboard3.so", new String(badPayload, StandardCharsets.UTF_8)}
        });

        YandexT9AssetCatalog.NativeLibEntry t9Spec = new YandexT9AssetCatalog.NativeLibEntry(
                "lib/arm64-v8a/libjni_ykeyboard3.so",
                "libjni_ykeyboard3.so",
                badPayload.length,
                "0000000000000000000000000000000000000000000000000000000000000000"
        );

        File nativeDir = tempFolder.newFolder("native_bad");
        File dataDir = tempFolder.newFolder("data_bad");
        YandexT9AssetCatalog catalog = new YandexT9AssetCatalog(
                1,
                new YandexT9AssetCatalog.ApkSource("v9", "", apkBytes.length, ""),
                Collections.singletonList(t9Spec),
                Collections.<YandexT9AssetCatalog.NativeLibEntry>emptyList(),
                Collections.<String, YandexT9AssetCatalog.AssetFileEntry>emptyMap(),
                Collections.<String, YandexT9AssetCatalog.LanguagePack>emptyMap()
        );
        YandexT9AssetManager manager = new YandexT9AssetManager(nativeDir, dataDir, catalog);

        try {
            manager.extractNativeLibsFromApkStream(
                    new ByteArrayInputStream(apkBytes),
                    Collections.singletonList(t9Spec),
                    "core_engine",
                    apkBytes.length,
                    null
            );
            fail("Expected IOException on SHA-256 mismatch");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("SHA-256 mismatch"));
        }

        assertFalse(new File(nativeDir, "libjni_ykeyboard3.so").exists());
        assertFalse(new File(nativeDir, "libjni_ykeyboard3.so.tmp").exists());
        assertFalse(manager.isCoreEngineReady());
    }

    @Test
    public void verifiesMd5UnpacksZipDictionaryAndBlocksZipSlip() throws Exception {
        byte[] dictBytes = "MAIN-RU-DICTIONARY-DATA".getBytes(StandardCharsets.UTF_8);
        byte[] validZipBytes = buildZipBytes(new String[][]{
                {"main_ru", new String(dictBytes, StandardCharsets.UTF_8)}
        });
        String validZipMd5 = hexDigest(validZipBytes, "MD5");

        YandexT9AssetCatalog.AssetFileEntry ruMain = new YandexT9AssetCatalog.AssetFileEntry(
                "https://example.invalid/ru.zip",
                validZipMd5,
                validZipBytes.length,
                dictBytes.length,
                "main_ru",
                true
        );
        Map<String, YandexT9AssetCatalog.LanguagePack> langs = new LinkedHashMap<>();
        langs.put("ru", new YandexT9AssetCatalog.LanguagePack("ru", ruMain, null));

        File nativeDir = tempFolder.newFolder("native_dict");
        File dataDir = tempFolder.newFolder("data_dict");
        YandexT9AssetCatalog catalog = new YandexT9AssetCatalog(
                1,
                new YandexT9AssetCatalog.ApkSource("v9", "", 0L, ""),
                Collections.<YandexT9AssetCatalog.NativeLibEntry>emptyList(),
                Collections.<YandexT9AssetCatalog.NativeLibEntry>emptyList(),
                Collections.<String, YandexT9AssetCatalog.AssetFileEntry>emptyMap(),
                langs
        );
        YandexT9AssetManager manager = new YandexT9AssetManager(nativeDir, dataDir, catalog);

        // 1) Wrong MD5 rejected
        File badTemp = tempFolder.newFile("bad_ru.zip.tmp");
        writeBytes(badTemp, "not-matching-md5".getBytes(StandardCharsets.UTF_8));
        try {
            manager.installVerifiedAssetFile(badTemp, ruMain, manager.getDictDir("ru"), false);
            fail("Expected MD5 mismatch IOException");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("MD5 mismatch"));
        }
        assertFalse(manager.isLanguageDownloaded("ru"));

        // 2) Valid ZIP + MD5 succeeds
        File goodTemp = tempFolder.newFile("good_ru.zip.tmp");
        writeBytes(goodTemp, validZipBytes);
        manager.installVerifiedAssetFile(goodTemp, ruMain, manager.getDictDir("ru"), false);
        assertTrue(manager.isLanguageDownloaded("ru"));
        Set<String> downloaded = manager.getDownloadedLanguages();
        assertEquals(Collections.singleton("ru"), downloaded);

        // 3) Zip Slip traversal strictly rejected
        byte[] maliciousZip = buildZipBytes(new String[][]{
                {"../../escaped.txt", "evil"},
                {"main_ru", "innocent"}
        });
        File maliciousFile = tempFolder.newFile("zipslip.zip");
        writeBytes(maliciousFile, maliciousZip);
        File unpackTarget = tempFolder.newFolder("unpack_safe");
        try {
            YandexT9AssetManager.unpackZipSafely(maliciousFile, unpackTarget, 1024L);
            fail("Expected Zip Slip rejection");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("Zip Slip"));
        }
        assertFalse(new File(tempFolder.getRoot(), "escaped.txt").exists());

        // 4) Language deletion removes downloaded dictionary
        assertTrue(manager.deleteLanguage("ru"));
        assertFalse(manager.isLanguageDownloaded("ru"));
    }

    @Test
    public void loadsNeurocorrectLibrariesInStrictTopologicalOrderAndEnforcesArm64() throws Exception {
        File nativeDir = tempFolder.newFolder("native_llama");
        for (String name : YandexNativeLibraryLoader.NEUROCORRECT_LOAD_ORDER) {
            File lib = new File(nativeDir, name);
            writeBytes(lib, ("ELF-" + name).getBytes(StandardCharsets.UTF_8));
            assertTrue(lib.canWrite());
        }

        final List<String> loadedNames = new ArrayList<>();
        YandexNativeLibraryLoader.LibraryLoadAction recorder =
                new YandexNativeLibraryLoader.LibraryLoadAction() {
                    @Override
                    public void load(String absolutePath) {
                        File f = new File(absolutePath);
                        assertFalse("Library must be read-only before load", f.canWrite());
                        loadedNames.add(f.getName());
                    }
                };

        YandexNativeLibraryLoader.loadLibrariesInOrder(
                nativeDir,
                YandexNativeLibraryLoader.NEUROCORRECT_LOAD_ORDER,
                new String[]{"arm64-v8a", "armeabi-v7a"},
                recorder
        );

        assertEquals(
                Arrays.asList(
                        "libggml-base.so",
                        "libggml-cpu.so",
                        "libggml.so",
                        "libllama.so",
                        "libnative-lib.so"
                ),
                loadedNames
        );

        // Non-arm64 ABI must be rejected
        try {
            YandexNativeLibraryLoader.loadLibrariesInOrder(
                    nativeDir,
                    YandexNativeLibraryLoader.T9_LOAD_ORDER,
                    new String[]{"armeabi-v7a", "x86_64"},
                    recorder
            );
            fail("Expected UnsatisfiedLinkError for non-arm64 ABI");
        } catch (UnsatisfiedLinkError expected) {
            assertTrue(expected.getMessage().contains("arm64-v8a"));
        }
    }

    @Test
    public void rejectsNonHttpsUrlsEmptyDigestsAndOversizedSoEntries() throws Exception {
        // 1) Cleartext HTTP and non-HTTP schemes rejected before opening network connection
        try {
            YandexT9AssetManager.openConnectionFollowingRedirects("http://example.invalid/a.zip");
            fail("Expected IOException for cleartext HTTP URL");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("Non-HTTPS"));
        }
        try {
            YandexT9AssetManager.openConnectionFollowingRedirects("file:///etc/passwd");
            fail("Expected IOException for file:// URL");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("Non-HTTPS"));
        }

        // 2) Empty SHA-256 and oversized .so entry rejected fail-closed
        byte[] payload = "0123456789ABCDEF".getBytes(StandardCharsets.UTF_8);
        byte[] apkBytes = buildZipBytes(new String[][]{
                {"lib/arm64-v8a/libjni_ykeyboard3.so", new String(payload, StandardCharsets.UTF_8)}
        });
        File nativeDir = tempFolder.newFolder("native_sec");
        File dataDir = tempFolder.newFolder("data_sec");
        YandexT9AssetManager manager = new YandexT9AssetManager(
                nativeDir, dataDir, YandexT9AssetCatalog.empty());

        YandexT9AssetCatalog.NativeLibEntry emptyShaSpec = new YandexT9AssetCatalog.NativeLibEntry(
                "lib/arm64-v8a/libjni_ykeyboard3.so",
                "libjni_ykeyboard3.so",
                payload.length,
                ""
        );
        try {
            manager.extractNativeLibsFromApkStream(
                    new ByteArrayInputStream(apkBytes),
                    Collections.singletonList(emptyShaSpec),
                    "core_engine",
                    apkBytes.length,
                    null
            );
            fail("Expected IOException on empty SHA-256");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("Missing expected SHA-256"));
        }
        assertFalse(new File(nativeDir, "libjni_ykeyboard3.so").exists());

        YandexT9AssetCatalog.NativeLibEntry oversizedSpec = new YandexT9AssetCatalog.NativeLibEntry(
                "lib/arm64-v8a/libjni_ykeyboard3.so",
                "libjni_ykeyboard3.so",
                4L,
                hexDigest(payload, "SHA-256")
        );
        try {
            manager.extractNativeLibsFromApkStream(
                    new ByteArrayInputStream(apkBytes),
                    Collections.singletonList(oversizedSpec),
                    "core_engine",
                    apkBytes.length,
                    null
            );
            fail("Expected IOException when entry exceeds expected size");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("exceeds expected size"));
        }
        assertFalse(new File(nativeDir, "libjni_ykeyboard3.so").exists());

        // 3) Empty MD5 rejected fail-closed
        File rawTmp = tempFolder.newFile("nomd5.tmp");
        writeBytes(rawTmp, payload);
        YandexT9AssetCatalog.AssetFileEntry noMd5Entry = new YandexT9AssetCatalog.AssetFileEntry(
                "https://example.invalid/raw", "", payload.length, payload.length, "blacklist_ru", false
        );
        try {
            manager.installVerifiedAssetFile(rawTmp, noMd5Entry, manager.getDictDir("ru"), false);
            fail("Expected IOException on empty MD5");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("Missing expected MD5"));
        }
    }

    @Test
    public void getCatalogDoesNotPermanentlyCacheEmptyAfterTransientLoadFailure() throws Exception {
        YandexT9Diagnostics.resetForTests();
        File nativeDir = tempFolder.newFolder("native_retry");
        File dataDir = tempFolder.newFolder("data_retry");

        Map<String, YandexT9AssetCatalog.LanguagePack> langs = new LinkedHashMap<>();
        langs.put("ru", new YandexT9AssetCatalog.LanguagePack(
                "ru",
                new YandexT9AssetCatalog.AssetFileEntry(
                        "https://example.invalid/ru.zip", "abc", 10L, 20L, "main_ru", true),
                null
        ));
        final YandexT9AssetCatalog populated = new YandexT9AssetCatalog(
                1,
                new YandexT9AssetCatalog.ApkSource("v9", "", 0L, ""),
                Collections.<YandexT9AssetCatalog.NativeLibEntry>emptyList(),
                Collections.<YandexT9AssetCatalog.NativeLibEntry>emptyList(),
                Collections.<String, YandexT9AssetCatalog.AssetFileEntry>emptyMap(),
                langs
        );

        final AtomicInteger attempts = new AtomicInteger();
        YandexT9AssetManager manager = new YandexT9AssetManager(
                nativeDir,
                dataDir,
                new YandexT9AssetManager.CatalogLoader() {
                    @Override
                    public YandexT9AssetCatalog load() throws IOException {
                        int n = attempts.incrementAndGet();
                        if (n == 1) {
                            throw new IOException("transient asset read error");
                        }
                        if (n == 2) {
                            return YandexT9AssetCatalog.empty();
                        }
                        return populated;
                    }
                }
        );

        // 1st attempt fails -> returns empty, records diagnostic error, does NOT cache empty
        assertTrue(manager.getCatalog().getAllLanguageCodes().isEmpty());
        assertEquals(1, attempts.get());
        assertTrue(YandexT9Diagnostics.formatSummary().contains("assetCatalog"));

        // 2nd attempt returns empty -> still does NOT cache empty
        assertTrue(manager.getCatalog().getAllLanguageCodes().isEmpty());
        assertEquals(2, attempts.get());

        // 3rd attempt returns populated catalog -> cached for subsequent calls
        assertEquals(Collections.singletonList("ru"), manager.getCatalog().getAllLanguageCodes());
        assertEquals(3, attempts.get());
        assertEquals(Collections.singletonList("ru"), manager.getCatalog().getAllLanguageCodes());
        assertEquals(3, attempts.get());
    }

    @Test
    public void cachesReadinessChecksAndInvalidatesOnMutationsAndExplicitInvalidate() throws Exception {
        byte[] soBytes = "ELF-CACHE-TEST".getBytes(StandardCharsets.UTF_8);
        byte[] dictBytes = "DICT-CACHE-TEST".getBytes(StandardCharsets.UTF_8);
        byte[] multiBytes = "MULTI-CACHE-TEST".getBytes(StandardCharsets.UTF_8);

        YandexT9AssetCatalog.NativeLibEntry t9Spec = new YandexT9AssetCatalog.NativeLibEntry(
                "lib/arm64-v8a/libjni_ykeyboard3.so",
                "libjni_ykeyboard3.so",
                soBytes.length,
                hexDigest(soBytes, "SHA-256")
        );
        YandexT9AssetCatalog.AssetFileEntry ruMain = new YandexT9AssetCatalog.AssetFileEntry(
                "https://example.invalid/ru.bin",
                hexDigest(dictBytes, "MD5"),
                dictBytes.length,
                dictBytes.length,
                "main_ru",
                false
        );
        YandexT9AssetCatalog.AssetFileEntry multiEntry = new YandexT9AssetCatalog.AssetFileEntry(
                "https://example.invalid/multi.bin",
                hexDigest(multiBytes, "MD5"),
                multiBytes.length,
                multiBytes.length,
                "multi_autocc_shared",
                false
        );
        Map<String, YandexT9AssetCatalog.AssetFileEntry> shared = new LinkedHashMap<>();
        shared.put("multi_autocc", multiEntry);
        Map<String, YandexT9AssetCatalog.LanguagePack> langs = new LinkedHashMap<>();
        langs.put("ru", new YandexT9AssetCatalog.LanguagePack("ru", ruMain, null));

        File nativeDir = tempFolder.newFolder("native_cache");
        File dataDir = tempFolder.newFolder("data_cache");
        YandexT9AssetCatalog catalog = new YandexT9AssetCatalog(
                1,
                new YandexT9AssetCatalog.ApkSource("v9", "", 0L, ""),
                Collections.singletonList(t9Spec),
                Collections.<YandexT9AssetCatalog.NativeLibEntry>emptyList(),
                shared,
                langs
        );
        YandexT9AssetManager manager = new YandexT9AssetManager(nativeDir, dataDir, catalog);

        // Prime negative cache entries
        assertFalse(manager.isCoreEngineReady());
        assertFalse(manager.isLanguageDownloaded("ru"));
        assertFalse(manager.isMultiAutoccDownloaded());

        // External file drop without manager mutation serves cached false (zero disk stat on hot path)
        File externalSo = new File(nativeDir, "libjni_ykeyboard3.so");
        writeBytes(externalSo, soBytes);
        assertFalse("Core readiness must remain cached until invalidated", manager.isCoreEngineReady());

        // Explicit invalidateCache() picks up external disk changes immediately
        manager.invalidateCache();
        assertTrue(manager.isCoreEngineReady());

        // Manager installVerifiedAssetFile automatically invalidates language & shared caches
        File dictTmp = tempFolder.newFile("ru_cache.tmp");
        writeBytes(dictTmp, dictBytes);
        manager.installVerifiedAssetFile(dictTmp, ruMain, manager.getDictDir("ru"), false);
        assertTrue(manager.isLanguageDownloaded("ru"));

        File multiTmp = tempFolder.newFile("multi_cache.tmp");
        writeBytes(multiTmp, multiBytes);
        manager.installVerifiedAssetFile(
                multiTmp, multiEntry, new File(dataDir, "shared"), false);
        assertTrue(manager.isMultiAutoccDownloaded());

        // deleteLanguage automatically invalidates language cache
        assertTrue(manager.deleteLanguage("ru"));
        assertFalse(manager.isLanguageDownloaded("ru"));
    }

    private static byte[] buildZipBytes(String[][] entries) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            for (String[] pair : entries) {
                zos.putNextEntry(new ZipEntry(pair[0]));
                zos.write(pair[1].getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }
        return baos.toByteArray();
    }

    private static void writeBytes(File file, byte[] bytes) throws IOException {
        try (FileOutputStream fos = new FileOutputStream(file, false)) {
            fos.write(bytes);
        }
    }

    private static String hexDigest(byte[] bytes, String algorithm) throws Exception {
        byte[] digest = MessageDigest.getInstance(algorithm).digest(bytes);
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            sb.append(String.format("%02x", b & 0xFF));
        }
        return sb.toString();
    }
}
