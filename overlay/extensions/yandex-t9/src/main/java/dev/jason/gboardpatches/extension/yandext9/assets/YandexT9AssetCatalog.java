package dev.jason.gboardpatches.extension.yandext9.assets;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Immutable catalog of downloadable Yandex T9 / neurocorrect native libraries, shared assets,
 * and 85+ language dictionaries parsed from {@code assets/yandex_t9/assets-catalog.json} using
 * Android's built-in {@link org.json.JSONObject}.
 */
public final class YandexT9AssetCatalog {
    public static final String ASSET_PATH = "yandex_t9/assets-catalog.json";

    public static final class ApkSource {
        public final String tag;
        public final String url;
        public final long size;
        public final String sha256;

        public ApkSource(String tag, String url, long size, String sha256) {
            this.tag = nonNull(tag);
            this.url = nonNull(url);
            this.size = size;
            this.sha256 = nonNull(sha256);
        }

        public String getTag() {
            return tag;
        }

        public String getUrl() {
            return url;
        }

        public long getSize() {
            return size;
        }

        public String getSha256() {
            return sha256;
        }
    }

    public static final class NativeLibEntry {
        public final String apkEntry;
        public final String filename;
        public final long size;
        public final String sha256;

        public NativeLibEntry(String apkEntry, String filename, long size, String sha256) {
            this.apkEntry = nonNull(apkEntry);
            this.filename = nonNull(filename);
            this.size = size;
            this.sha256 = nonNull(sha256);
        }

        public String getApkEntry() {
            return apkEntry;
        }

        public String getFilename() {
            return filename;
        }

        public long getSize() {
            return size;
        }

        public String getSha256() {
            return sha256;
        }
    }

    public static final class AssetFileEntry {
        public final String url;
        public final String md5;
        public final long downloadSize;
        public final long unpackedSize;
        public final String executableFile;
        public final boolean isZip;

        public AssetFileEntry(
                String url,
                String md5,
                long downloadSize,
                long unpackedSize,
                String executableFile,
                boolean isZip
        ) {
            this.url = nonNull(url);
            this.md5 = nonNull(md5);
            this.downloadSize = downloadSize;
            this.unpackedSize = unpackedSize;
            this.executableFile = nonNull(executableFile);
            this.isZip = isZip;
        }

        public String getUrl() {
            return url;
        }

        public String getMd5() {
            return md5;
        }

        public long getDownloadSize() {
            return downloadSize;
        }

        public long getUnpackedSize() {
            return unpackedSize;
        }

        public String getExecutableFile() {
            return executableFile;
        }

        public boolean isZip() {
            return isZip;
        }
    }

    public static final class LanguagePack {
        public final String languageCode;
        public final AssetFileEntry main;
        public final AssetFileEntry blacklist;

        public LanguagePack(String languageCode, AssetFileEntry main, AssetFileEntry blacklist) {
            this.languageCode = nonNull(languageCode);
            this.main = main;
            this.blacklist = blacklist;
        }

        public String getLanguageCode() {
            return languageCode;
        }

        public AssetFileEntry getMain() {
            return main;
        }

        public AssetFileEntry getBlacklist() {
            return blacklist;
        }

        public long getTotalDownloadSize() {
            long total = main != null ? main.downloadSize : 0L;
            if (blacklist != null) {
                total += blacklist.downloadSize;
            }
            return total;
        }

        public long getTotalUnpackedSize() {
            long total = main != null ? main.unpackedSize : 0L;
            if (blacklist != null) {
                total += blacklist.unpackedSize;
            }
            return total;
        }
    }

    private final int schemaVersion;
    private final ApkSource apkSource;
    private final List<NativeLibEntry> t9NativeLibs;
    private final List<NativeLibEntry> neurocorrectNativeLibs;
    private final Map<String, AssetFileEntry> sharedEntries;
    private final Map<String, LanguagePack> languagePacks;
    private final Map<String, String> lowercaseToCanonicalLang;
    private final List<String> allLanguageCodes;

    public YandexT9AssetCatalog(
            int schemaVersion,
            ApkSource apkSource,
            List<NativeLibEntry> t9NativeLibs,
            List<NativeLibEntry> neurocorrectNativeLibs,
            Map<String, AssetFileEntry> sharedEntries,
            Map<String, LanguagePack> languagePacks
    ) {
        this.schemaVersion = schemaVersion;
        this.apkSource = apkSource;
        this.t9NativeLibs = t9NativeLibs != null
                ? Collections.unmodifiableList(new ArrayList<>(t9NativeLibs))
                : Collections.<NativeLibEntry>emptyList();
        this.neurocorrectNativeLibs = neurocorrectNativeLibs != null
                ? Collections.unmodifiableList(new ArrayList<>(neurocorrectNativeLibs))
                : Collections.<NativeLibEntry>emptyList();
        this.sharedEntries = sharedEntries != null
                ? Collections.unmodifiableMap(new LinkedHashMap<>(sharedEntries))
                : Collections.<String, AssetFileEntry>emptyMap();

        Map<String, LanguagePack> langCopy = new LinkedHashMap<>();
        Map<String, String> lowerMap = new LinkedHashMap<>();
        List<String> codes = new ArrayList<>();
        if (languagePacks != null) {
            for (Map.Entry<String, LanguagePack> entry : languagePacks.entrySet()) {
                String code = entry.getKey();
                LanguagePack pack = entry.getValue();
                if (code != null && !code.isEmpty() && pack != null) {
                    langCopy.put(code, pack);
                    lowerMap.put(code.toLowerCase(Locale.ROOT), code);
                    codes.add(code);
                }
            }
        }
        Collections.sort(codes);
        this.languagePacks = Collections.unmodifiableMap(langCopy);
        this.lowercaseToCanonicalLang = Collections.unmodifiableMap(lowerMap);
        this.allLanguageCodes = Collections.unmodifiableList(codes);
    }

    public static YandexT9AssetCatalog empty() {
        return new YandexT9AssetCatalog(
                1,
                new ApkSource("", "", 0L, ""),
                Collections.<NativeLibEntry>emptyList(),
                Collections.<NativeLibEntry>emptyList(),
                Collections.<String, AssetFileEntry>emptyMap(),
                Collections.<String, LanguagePack>emptyMap()
        );
    }

    public static YandexT9AssetCatalog loadFromAssets(Context context) throws IOException {
        if (context == null) {
            throw new IOException("Context is null");
        }
        try (InputStream stream = context.getAssets().open(ASSET_PATH)) {
            return parse(stream);
        }
    }

    public static YandexT9AssetCatalog parse(InputStream stream) throws IOException {
        if (stream == null) {
            throw new IOException("Catalog input stream is null");
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream(16384);
        byte[] buf = new byte[8192];
        int read;
        while ((read = stream.read(buf)) != -1) {
            baos.write(buf, 0, read);
        }
        return parse(new String(baos.toByteArray(), StandardCharsets.UTF_8));
    }

    public static YandexT9AssetCatalog parse(String json) throws IOException {
        if (json == null || json.trim().isEmpty()) {
            throw new IOException("Empty assets catalog JSON");
        }
        try {
            JSONObject root = new JSONObject(json);
            int schemaVersion = root.optInt("schema_version", 1);

            JSONObject apkObj = root.optJSONObject("apk_source");
            ApkSource apkSource = apkObj != null
                    ? new ApkSource(
                            apkObj.optString("tag", ""),
                            apkObj.optString("url", ""),
                            apkObj.optLong("size", 0L),
                            apkObj.optString("sha256", "")
                    )
                    : new ApkSource("", "", 0L, "");

            JSONObject nativeLibsObj = root.optJSONObject("native_libs");
            List<NativeLibEntry> t9Libs = parseNativeLibList(
                    nativeLibsObj != null ? nativeLibsObj.optJSONArray("t9") : null);
            List<NativeLibEntry> neuroLibs = parseNativeLibList(
                    nativeLibsObj != null ? nativeLibsObj.optJSONArray("neurocorrect") : null);

            Map<String, AssetFileEntry> sharedMap = new LinkedHashMap<>();
            JSONObject sharedObj = root.optJSONObject("shared");
            if (sharedObj != null) {
                Iterator<String> keys = sharedObj.keys();
                while (keys.hasNext()) {
                    String key = keys.next();
                    JSONObject entryObj = sharedObj.optJSONObject(key);
                    if (entryObj != null) {
                        sharedMap.put(key, parseAssetFileEntry(entryObj));
                    }
                }
            }

            Map<String, LanguagePack> langMap = new LinkedHashMap<>();
            JSONObject langsObj = root.optJSONObject("languages");
            if (langsObj != null) {
                Iterator<String> keys = langsObj.keys();
                while (keys.hasNext()) {
                    String langCode = keys.next();
                    JSONObject langObj = langsObj.optJSONObject(langCode);
                    if (langObj == null || langObj.isNull("main")) {
                        continue;
                    }
                    JSONObject mainObj = langObj.optJSONObject("main");
                    if (mainObj == null) {
                        continue;
                    }
                    AssetFileEntry mainEntry = parseAssetFileEntry(mainObj);
                    AssetFileEntry blacklistEntry = null;
                    if (!langObj.isNull("blacklist")) {
                        JSONObject blObj = langObj.optJSONObject("blacklist");
                        if (blObj != null) {
                            blacklistEntry = parseAssetFileEntry(blObj);
                        }
                    }
                    langMap.put(langCode, new LanguagePack(langCode, mainEntry, blacklistEntry));
                }
            }

            return new YandexT9AssetCatalog(
                    schemaVersion,
                    apkSource,
                    t9Libs,
                    neuroLibs,
                    sharedMap,
                    langMap
            );
        } catch (JSONException e) {
            throw new IOException("Failed to parse assets catalog JSON: " + e.getMessage(), e);
        }
    }

    private static List<NativeLibEntry> parseNativeLibList(JSONArray array) {
        if (array == null || array.length() == 0) {
            return Collections.emptyList();
        }
        List<NativeLibEntry> list = new ArrayList<>(array.length());
        for (int i = 0; i < array.length(); i++) {
            JSONObject item = array.optJSONObject(i);
            if (item != null) {
                list.add(new NativeLibEntry(
                        item.optString("apk_entry", ""),
                        item.optString("filename", ""),
                        item.optLong("size", 0L),
                        item.optString("sha256", "")
                ));
            }
        }
        return list;
    }

    private static AssetFileEntry parseAssetFileEntry(JSONObject obj) {
        String url = obj.optString("url", "");
        boolean defaultZip = url.endsWith(".zip");
        return new AssetFileEntry(
                url,
                obj.optString("md5", ""),
                obj.optLong("download_size", 0L),
                obj.optLong("unpacked_size", 0L),
                obj.optString("executable_file", ""),
                obj.optBoolean("is_zip", defaultZip)
        );
    }

    public int getSchemaVersion() {
        return schemaVersion;
    }

    public ApkSource getApkSource() {
        return apkSource;
    }

    public List<NativeLibEntry> getT9NativeLibs() {
        return t9NativeLibs;
    }

    public List<NativeLibEntry> getNeurocorrectNativeLibs() {
        return neurocorrectNativeLibs;
    }

    public AssetFileEntry getSharedEntry(String name) {
        if (name == null) {
            return null;
        }
        return sharedEntries.get(name);
    }

    public List<String> getAllLanguageCodes() {
        return allLanguageCodes;
    }

    public String resolveLanguageCode(String locale) {
        if (locale == null) {
            return null;
        }
        String trimmed = locale.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (languagePacks.containsKey(trimmed)) {
            return trimmed;
        }
        String normalizedTag = trimmed.replace('_', '-');
        if (languagePacks.containsKey(normalizedTag)) {
            return normalizedTag;
        }
        String canonical = lowercaseToCanonicalLang.get(normalizedTag.toLowerCase(Locale.ROOT));
        if (canonical != null) {
            return canonical;
        }
        int sep = normalizedTag.indexOf('-');
        if (sep > 0) {
            String primary = normalizedTag.substring(0, sep).toLowerCase(Locale.ROOT);
            return lowercaseToCanonicalLang.get(primary);
        }
        return null;
    }

    public LanguagePack getLanguagePack(String lang) {
        String resolved = resolveLanguageCode(lang);
        if (resolved == null) {
            return null;
        }
        return languagePacks.get(resolved);
    }

    private static String nonNull(String value) {
        return value != null ? value : "";
    }
}
