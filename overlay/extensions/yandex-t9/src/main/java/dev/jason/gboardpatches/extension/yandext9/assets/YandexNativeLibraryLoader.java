package dev.jason.gboardpatches.extension.yandext9.assets;

import android.os.Build;

import java.io.File;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import dev.jason.gboardpatches.extension.yandext9.diagnostics.YandexT9Diagnostics;

/**
 * Thread-safe, Android 14+ Dynamic Code Loading compliant loader for downloaded {@code arm64-v8a}
 * native libraries ({@code libjni_ykeyboard3.so} for T9 and the 5-library {@code llama.cpp} chain
 * in strict topological order for {@code neurocorrect}).
 */
public final class YandexNativeLibraryLoader {
    public static final String SUPPORTED_ABI = "arm64-v8a";

    public static final List<String> T9_LOAD_ORDER = Collections.unmodifiableList(
            Arrays.asList("libjni_ykeyboard3.so")
    );

    public static final List<String> NEUROCORRECT_LOAD_ORDER = Collections.unmodifiableList(
            Arrays.asList(
                    "libggml-base.so",
                    "libggml-cpu.so",
                    "libggml.so",
                    "libllama.so",
                    "libnative-lib.so"
            )
    );

    interface LibraryLoadAction {
        void load(String absolutePath);
    }

    private static final LibraryLoadAction SYSTEM_LOADER = new LibraryLoadAction() {
        @Override
        public void load(String absolutePath) {
            System.load(absolutePath);
        }
    };

    private static boolean t9Loaded;
    private static boolean neurocorrectLoaded;

    private YandexNativeLibraryLoader() {
    }

    public static boolean isArm64Supported() {
        return isArm64Supported(Build.SUPPORTED_ABIS);
    }

    static boolean isArm64Supported(String[] supportedAbis) {
        if (supportedAbis == null) {
            return false;
        }
        for (String abi : supportedAbis) {
            if (SUPPORTED_ABI.equals(abi)) {
                return true;
            }
        }
        return false;
    }

    public static synchronized boolean isT9Loaded() {
        return t9Loaded;
    }

    public static synchronized boolean isNeurocorrectLoaded() {
        return neurocorrectLoaded;
    }

    public static synchronized void loadT9(File nativeDir) {
        String dirPath = nativeDir != null ? nativeDir.getAbsolutePath() : "null";
        if (t9Loaded) {
            YandexT9Diagnostics.recordNativeLoad(true, dirPath, "");
            return;
        }
        try {
            loadLibrariesInOrder(nativeDir, T9_LOAD_ORDER, Build.SUPPORTED_ABIS, SYSTEM_LOADER);
            t9Loaded = true;
            YandexT9Diagnostics.recordNativeLoad(true, dirPath, "");
        } catch (Throwable t) {
            String detail = formatLoadError(nativeDir, T9_LOAD_ORDER, t);
            YandexT9Diagnostics.recordNativeLoad(false, dirPath, detail);
            YandexT9Diagnostics.recordError("loadT9", t);
            throw t;
        }
    }

    public static synchronized void loadNeurocorrect(File nativeDir) {
        if (neurocorrectLoaded) {
            return;
        }
        try {
            loadLibrariesInOrder(nativeDir, NEUROCORRECT_LOAD_ORDER, Build.SUPPORTED_ABIS, SYSTEM_LOADER);
            neurocorrectLoaded = true;
        } catch (Throwable t) {
            YandexT9Diagnostics.recordError("loadNeurocorrect", t);
            throw t;
        }
    }

    private static String formatLoadError(File nativeDir, List<String> filenames, Throwable t) {
        StringBuilder sb = new StringBuilder(128);
        sb.append(t.getClass().getSimpleName());
        String msg = t.getMessage();
        if (msg != null && !msg.isEmpty()) {
            sb.append(": ").append(msg);
        }
        if (nativeDir != null && filenames != null && !filenames.isEmpty()) {
            File first = new File(nativeDir, filenames.get(0));
            sb.append(" [").append(filenames.get(0))
                    .append(" exists=").append(first.isFile())
                    .append(" len=").append(first.isFile() ? first.length() : 0L)
                    .append(" canWrite=").append(first.canWrite())
                    .append(']');
        }
        return sb.toString();
    }

    static void loadLibrariesInOrder(
            File nativeDir,
            List<String> filenames,
            String[] supportedAbis,
            LibraryLoadAction loader
    ) {
        if (!isArm64Supported(supportedAbis)) {
            throw new UnsatisfiedLinkError("Yandex T9 native libraries require " + SUPPORTED_ABI);
        }
        if (nativeDir == null || !nativeDir.isDirectory()) {
            throw new UnsatisfiedLinkError("Native library directory unavailable");
        }
        for (int i = 0; i < filenames.size(); i++) {
            String filename = filenames.get(i);
            File libFile = new File(nativeDir, filename);
            File verified = requireReadOnly(libFile);
            loader.load(verified.getAbsolutePath());
        }
    }

    static File requireReadOnly(File file) {
        if (file == null || !file.isFile()) {
            throw new UnsatisfiedLinkError(
                    "Missing native library: " + (file != null ? file.getName() : "null"));
        }
        if (file.canWrite() && !file.setReadOnly()) {
            throw new UnsatisfiedLinkError("Failed to mark native library read-only: " + file.getName());
        }
        if (file.canWrite()) {
            throw new UnsatisfiedLinkError("Native library remains writable: " + file.getName());
        }
        return file;
    }
}
