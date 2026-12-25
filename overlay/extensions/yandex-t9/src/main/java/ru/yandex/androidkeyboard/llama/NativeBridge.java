package ru.yandex.androidkeyboard.llama;

/**
 * Exact JNI bridge class matching exported symbols in {@code libnative-lib.so}
 * ({@code Java_ru_yandex_androidkeyboard_llama_NativeBridge_*}).
 *
 * <p>All native methods are instance methods matching the original DEX contract in Yuri Keyboard,
 * and {@link Companion.IntVar} matches the exact JNI class/method lookup
 * {@code ru/yandex/androidkeyboard/llama/NativeBridge$Companion$IntVar}.
 */
public final class NativeBridge {
    public NativeBridge() {
    }

    public static final class Companion {
        private Companion() {
        }

        public static final class IntVar {
            private volatile int value;

            public IntVar(int value) {
                this.value = value;
            }

            public int getValue() {
                return value;
            }

            public void inc() {
                value++;
            }
        }
    }

    public final native void backend_init();

    public final native void backend_free();

    public final native void log_to_android();

    public final native String system_info();

    public final native long load_model(String filename);

    public final native void free_model(long model);

    public final native long new_context(
            long model,
            int contextSize,
            boolean disableKvCacheQuantization,
            int threadMode,
            int threadsFixed
    );

    public final native void free_context(long context);

    public final native long new_batch(int nTokens, int embd, int nSeqMax);

    public final native void free_batch(long batch);

    public final native long new_sampler();

    public final native void free_sampler(long sampler);

    public final native long new_vocab(long model);

    public final native void kv_cache_clear(long context);

    public final native int completion_init(
            long context,
            long batch,
            long vocab,
            String text,
            int nLen
    );

    public final native CompletionResult completion_loop(
            long context,
            long batch,
            long vocab,
            long sampler,
            int nLen,
            Companion.IntVar ncur
    );

    public final native boolean is_done();
}
