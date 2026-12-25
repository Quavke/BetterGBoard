package dev.jason.gboardpatches.extension.yandext9.engine;

import android.app.ActivityManager;
import android.content.Context;
import android.util.Log;

import java.io.File;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicLong;

import dev.jason.gboardpatches.extension.yandext9.assets.YandexNativeLibraryLoader;
import dev.jason.gboardpatches.extension.yandext9.assets.YandexT9AssetManager;
import dev.jason.gboardpatches.extension.yandext9.diagnostics.YandexT9Diagnostics;
import ru.yandex.androidkeyboard.llama.CompletionResult;
import ru.yandex.androidkeyboard.llama.NativeBridge;

/**
 * Asynchronous, memory-guarded local {@code llama.cpp} punctuation and grammar corrector backed by
 * Yandex's {@code 90M_rc_v3_punct-Space} GGUF model and {@link NativeBridge}.
 *
 * <p>All native calls execute strictly on a dedicated single-threaded {@code Llm-RunLoop} worker,
 * stale requests are cancelled via a monotonic generation counter, and all failures are caught so
 * Gboard's UI thread is never blocked or crashed.
 */
public final class YandexNeurocorrectEngine {
    private static final String TAG = "YandexNeurocorrect";

    public static final float MIN_TOKEN_PROB = 0.387f;
    public static final float FORCE_PROB = 0.929f;

    static final int CONTEXT_SIZE = 256;
    static final boolean ENABLE_KV_CACHE_QUANTIZATION = true;
    static final int THREAD_MODE = 3;
    static final int THREADS_FIXED = 2;
    static final String PROMPT_PREFIX_FIX = " fix [SEP] ";
    static final String PROMPT_PREFIX_LA = " la [SEP] ";
    static final String PROMPT_SUFFIX = " [SEP]";

    private static final long MIN_AVAILABLE_RAM_BYTES = 350L * 1024L * 1024L;
    private static final long MIN_TOTAL_RAM_BYTES = 3L * 1024L * 1024L * 1024L;
    private static final int MAX_GENERATION_TOKENS = 256;
    private static final long MAX_INFERENCE_NANOS = 5_000_000_000L;
    private static final int MAX_INPUT_CHARS = 384;

    public interface Callback {
        void onResult(String originalSentence, String correctedSentence, float confidence);
    }

    interface DecoderOps {
        int completionInit(String prompt, int maxLen);

        CompletionResult completionLoop(int maxLen, NativeBridge.Companion.IntVar ncur);

        boolean isDone();
    }

    interface CancelCheck {
        boolean isCancelled();
    }

    static final class DecodeOutcome {
        final String corrected;
        final float minProb;

        DecodeOutcome(String corrected, float minProb) {
            this.corrected = corrected;
            this.minProb = minProb;
        }
    }

    private static volatile YandexNeurocorrectEngine instance;

    private final Context appContext;
    private final YandexT9AssetManager assetManager;
    private final ExecutorService executor;
    private final AtomicLong requestGeneration = new AtomicLong(0L);

    // Strictly owned and mutated by the single Llm-RunLoop thread.
    private NativeBridge bridge;
    private boolean backendInitialized;
    private long modelPtr;
    private long contextPtr;
    private long batchPtr;
    private long samplerPtr;
    private long vocabPtr;

    private YandexNeurocorrectEngine(Context appContext, YandexT9AssetManager assetManager) {
        this.appContext = appContext;
        this.assetManager = assetManager;
        this.executor = Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable runnable) {
                Thread thread = new Thread(runnable, "Llm-RunLoop");
                thread.setDaemon(true);
                thread.setUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
                    @Override
                    public void uncaughtException(Thread t, Throwable e) {
                        safeLogWarn("Uncaught exception in Llm-RunLoop: " + e.getMessage());
                        YandexT9Diagnostics.recordError("neurocorrect", e);
                    }
                });
                return thread;
            }
        });
    }

    public static YandexNeurocorrectEngine getInstance(Context context) {
        YandexNeurocorrectEngine current = instance;
        if (current != null) {
            return current;
        }
        synchronized (YandexNeurocorrectEngine.class) {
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
            current = new YandexNeurocorrectEngine(appCtx, YandexT9AssetManager.getInstance(appCtx));
            instance = current;
            return current;
        }
    }

    public boolean isAvailable() {
        try {
            return assetManager != null
                    && assetManager.isNeurocorrectReady()
                    && hasSufficientRam();
        } catch (Throwable t) {
            safeLogWarn("isAvailable failed: " + t.getMessage());
            YandexT9Diagnostics.recordError("neurocorrect", t);
            return false;
        }
    }

    public void requestCorrectionAsync(String sentence, final Callback callback) {
        requestCorrectionAsync(sentence, true, callback);
    }

    public void requestCorrectionAsync(
            String sentence,
            final boolean fixPunctuation,
            final Callback callback
    ) {
        try {
            if (sentence == null || callback == null) {
                return;
            }
            final String trimmed = sentence.trim();
            if (trimmed.isEmpty() || trimmed.length() > MAX_INPUT_CHARS) {
                return;
            }
            if (!isAvailable()) {
                return;
            }
            final long generation = requestGeneration.incrementAndGet();
            executor.execute(new Runnable() {
                @Override
                public void run() {
                    runCorrectionOnWorker(trimmed, fixPunctuation, generation, callback);
                }
            });
        } catch (Throwable t) {
            safeLogWarn("requestCorrectionAsync failed: " + t.getMessage());
            YandexT9Diagnostics.recordError("neurocorrect", t);
        }
    }

    public void unloadAsync() {
        try {
            requestGeneration.incrementAndGet();
            executor.execute(new Runnable() {
                @Override
                public void run() {
                    freeNativeHandlesOnWorker();
                }
            });
        } catch (Throwable t) {
            safeLogWarn("unloadAsync failed: " + t.getMessage());
            YandexT9Diagnostics.recordError("neurocorrect", t);
        }
    }

    static String buildPrompt(String sentence, boolean fixPunctuation) {
        if (sentence == null) {
            return "";
        }
        String trimmed = sentence.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        return (fixPunctuation ? PROMPT_PREFIX_FIX : PROMPT_PREFIX_LA) + trimmed + PROMPT_SUFFIX;
    }

    static DecodeOutcome decodeWithOps(
            String sentence,
            boolean fixPunctuation,
            DecoderOps ops,
            CancelCheck cancelCheck
    ) {
        if (sentence == null || ops == null) {
            return null;
        }
        String trimmed = sentence.trim();
        if (trimmed.isEmpty() || trimmed.length() > MAX_INPUT_CHARS) {
            return null;
        }
        String prompt = buildPrompt(trimmed, fixPunctuation);
        int maxLen = CONTEXT_SIZE - 1;
        int maxOutputChars = trimmed.length() * 2 + 64;
        int minOutputChars = Math.max(1, trimmed.length() / 2);

        int initCur = ops.completionInit(prompt, maxLen);
        if (initCur <= 0 || initCur >= maxLen) {
            return null;
        }
        NativeBridge.Companion.IntVar ncur = new NativeBridge.Companion.IntVar(initCur);
        StringBuilder output = new StringBuilder(trimmed.length() + 16);
        float minProb = Float.MAX_VALUE;
        boolean aborted = false;
        long startNanos = System.nanoTime();

        while (!ops.isDone()) {
            if (cancelCheck != null && cancelCheck.isCancelled()) {
                aborted = true;
                break;
            }
            if (ncur.getValue() >= maxLen || (ncur.getValue() - initCur) >= MAX_GENERATION_TOKENS) {
                aborted = true;
                break;
            }
            if ((System.nanoTime() - startNanos) > MAX_INFERENCE_NANOS) {
                aborted = true;
                break;
            }
            CompletionResult step = ops.completionLoop(maxLen, ncur);
            if (step == null) {
                aborted = true;
                break;
            }
            // Include every step's probability — including EOG — before exiting on done.
            float tokenProb = step.getProb();
            minProb = Math.min(minProb, tokenProb);
            if (minProb < MIN_TOKEN_PROB) {
                aborted = true;
                break;
            }
            String piece = step.getText();
            if (ops.isDone() && (piece == null || piece.isEmpty())) {
                break;
            }
            if (piece != null && !piece.isEmpty()) {
                output.append(piece);
                if (output.length() > maxOutputChars) {
                    aborted = true;
                    break;
                }
            }
        }

        if (aborted || !ops.isDone()) {
            return null;
        }
        if (cancelCheck != null && cancelCheck.isCancelled()) {
            return null;
        }
        String corrected = output.toString().trim();
        if (corrected.isEmpty() || corrected.equals(trimmed)) {
            return null;
        }
        if (corrected.length() < minOutputChars || corrected.length() > maxOutputChars) {
            return null;
        }
        if (minProb == Float.MAX_VALUE || minProb < MIN_TOKEN_PROB) {
            return null;
        }
        return new DecodeOutcome(corrected, minProb);
    }

    private void runCorrectionOnWorker(
            String sentence,
            boolean fixPunctuation,
            final long generation,
            Callback callback
    ) {
        if (requestGeneration.get() != generation) {
            return;
        }
        try {
            if (!ensureModelLoadedOnWorker()) {
                return;
            }
            if (requestGeneration.get() != generation) {
                return;
            }

            if (sentence.length() > MAX_INPUT_CHARS) {
                return;
            }

            bridge.kv_cache_clear(contextPtr);
            try {
                DecoderOps ops = new DecoderOps() {
                    @Override
                    public int completionInit(String prompt, int maxLen) {
                        return bridge.completion_init(contextPtr, batchPtr, vocabPtr, prompt, maxLen);
                    }

                    @Override
                    public CompletionResult completionLoop(int maxLen, NativeBridge.Companion.IntVar ncur) {
                        return bridge.completion_loop(
                                contextPtr,
                                batchPtr,
                                vocabPtr,
                                samplerPtr,
                                maxLen,
                                ncur
                        );
                    }

                    @Override
                    public boolean isDone() {
                        return bridge.is_done();
                    }
                };
                CancelCheck cancelCheck = new CancelCheck() {
                    @Override
                    public boolean isCancelled() {
                        return requestGeneration.get() != generation;
                    }
                };
                DecodeOutcome outcome = decodeWithOps(sentence, fixPunctuation, ops, cancelCheck);
                if (outcome == null || requestGeneration.get() != generation) {
                    return;
                }
                try {
                    callback.onResult(sentence, outcome.corrected, outcome.minProb);
                } catch (Throwable callbackError) {
                    safeLogWarn("Neurocorrect callback threw: " + callbackError.getMessage());
                    YandexT9Diagnostics.recordError("neurocorrect", callbackError);
                }
            } finally {
                if (bridge != null && contextPtr != 0L) {
                    try {
                        bridge.kv_cache_clear(contextPtr);
                    } catch (Throwable t) {
                        safeLogWarn("Neurocorrect kv_cache_clear failed: " + t.getMessage());
                        YandexT9Diagnostics.recordError("neurocorrect", t);
                    }
                }
            }
        } catch (Throwable t) {
            safeLogWarn("Neurocorrect inference failed: " + t.getMessage());
            YandexT9Diagnostics.recordError("neurocorrect", t);
        }
    }

    private boolean ensureModelLoadedOnWorker() {
        if (modelPtr != 0L && contextPtr != 0L && batchPtr != 0L
                && samplerPtr != 0L && vocabPtr != 0L) {
            return true;
        }
        if (assetManager == null || !assetManager.isNeurocorrectReady() || !hasSufficientRam()) {
            return false;
        }
        File modelFile = assetManager.getNeurocorrectModelFile();
        if (modelFile == null || !modelFile.isFile()) {
            return false;
        }
        try {
            YandexNativeLibraryLoader.loadNeurocorrect(assetManager.getNativeLibDir());
            if (bridge == null) {
                bridge = new NativeBridge();
            }
            if (!backendInitialized) {
                bridge.log_to_android();
                bridge.backend_init();
                backendInitialized = true;
            }

            modelPtr = bridge.load_model(modelFile.getAbsolutePath());
            if (modelPtr == 0L) {
                freeNativeHandlesOnWorker();
                return false;
            }
            contextPtr = bridge.new_context(
                    modelPtr,
                    CONTEXT_SIZE,
                    ENABLE_KV_CACHE_QUANTIZATION,
                    THREAD_MODE,
                    THREADS_FIXED
            );
            if (contextPtr == 0L) {
                freeNativeHandlesOnWorker();
                return false;
            }
            batchPtr = bridge.new_batch(CONTEXT_SIZE, 0, 1);
            if (batchPtr == 0L) {
                freeNativeHandlesOnWorker();
                return false;
            }
            samplerPtr = bridge.new_sampler();
            if (samplerPtr == 0L) {
                freeNativeHandlesOnWorker();
                return false;
            }
            vocabPtr = bridge.new_vocab(modelPtr);
            if (vocabPtr == 0L) {
                freeNativeHandlesOnWorker();
                return false;
            }
            return true;
        } catch (Throwable t) {
            safeLogWarn("Failed to load neurocorrect model: " + t.getMessage());
            YandexT9Diagnostics.recordError("neurocorrect", t);
            freeNativeHandlesOnWorker();
            return false;
        }
    }

    private void freeNativeHandlesOnWorker() {
        if (bridge == null) {
            samplerPtr = 0L;
            batchPtr = 0L;
            contextPtr = 0L;
            modelPtr = 0L;
            vocabPtr = 0L;
            return;
        }
        if (samplerPtr != 0L) {
            try {
                bridge.free_sampler(samplerPtr);
            } catch (Throwable t) {
                safeLogWarn("free_sampler failed: " + t.getMessage());
                YandexT9Diagnostics.recordError("neurocorrect", t);
            }
            samplerPtr = 0L;
        }
        if (batchPtr != 0L) {
            try {
                bridge.free_batch(batchPtr);
            } catch (Throwable t) {
                safeLogWarn("free_batch failed: " + t.getMessage());
                YandexT9Diagnostics.recordError("neurocorrect", t);
            }
            batchPtr = 0L;
        }
        if (contextPtr != 0L) {
            try {
                bridge.free_context(contextPtr);
            } catch (Throwable t) {
                safeLogWarn("free_context failed: " + t.getMessage());
                YandexT9Diagnostics.recordError("neurocorrect", t);
            }
            contextPtr = 0L;
        }
        vocabPtr = 0L;
        if (modelPtr != 0L) {
            try {
                bridge.free_model(modelPtr);
            } catch (Throwable t) {
                safeLogWarn("free_model failed: " + t.getMessage());
                YandexT9Diagnostics.recordError("neurocorrect", t);
            }
            modelPtr = 0L;
        }
    }

    private boolean hasSufficientRam() {
        if (appContext == null) {
            return false;
        }
        try {
            ActivityManager am = (ActivityManager) appContext.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) {
                return false;
            }
            ActivityManager.MemoryInfo memInfo = new ActivityManager.MemoryInfo();
            am.getMemoryInfo(memInfo);
            return memInfo.availMem >= MIN_AVAILABLE_RAM_BYTES
                    && memInfo.totalMem >= MIN_TOTAL_RAM_BYTES;
        } catch (Throwable t) {
            safeLogWarn("hasSufficientRam failed: " + t.getMessage());
            YandexT9Diagnostics.recordError("neurocorrect", t);
            return false;
        }
    }

    private static void safeLogWarn(String message) {
        try {
            Log.w(TAG, message);
        } catch (Throwable ignored) {
            // Ignore stubbed android.util.Log during pure-JVM unit tests.
        }
    }
}
