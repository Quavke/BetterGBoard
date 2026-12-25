package ru.yandex.androidkeyboard.llama;

import java.util.Objects;

/**
 * Exact JNI return value class constructed by {@code libnative-lib.so} via
 * {@code FindClass("ru/yandex/androidkeyboard/llama/CompletionResult")} and
 * {@code <init>(Ljava/lang/String;F)V}.
 */
public final class CompletionResult {
    private final String text;
    private final float prob;

    public CompletionResult(String text, float prob) {
        this.text = text;
        this.prob = prob;
    }

    public String getText() {
        return text;
    }

    public float getProb() {
        return prob;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof CompletionResult)) {
            return false;
        }
        CompletionResult that = (CompletionResult) other;
        return Float.compare(that.prob, prob) == 0 && Objects.equals(text, that.text);
    }

    @Override
    public int hashCode() {
        int result = text != null ? text.hashCode() : 0;
        result = 31 * result + Float.hashCode(prob);
        return result;
    }

    @Override
    public String toString() {
        return "CompletionResult{text='" + text + "', prob=" + prob + '}';
    }
}
