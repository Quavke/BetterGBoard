package ru.yandex.androidkeyboard.nativecode;

/**
 * Exact JNI native method declarations matching exported symbols in {@code libjni_ykeyboard3.so}
 * ({@code Java_ru_yandex_androidkeyboard_nativecode_Native_00024*}).
 *
 * <p>All requests and responses use serialized Protobuf wire payloads matching
 * {@code NKeyboard.NProto} ({@code keyboard/proto/all.proto}).
 */
public final class Native {
    private Native() {
    }

    public static final class BinaryDictionary {
        private BinaryDictionary() {
        }

        public static native byte[] open(byte[] openParams);

        public static native void close(byte[] handle);

        public static native byte[] checkWord(byte[] params);

        public static native byte[] checkAbbreviation(byte[] request);

        public static native byte[] getDictionaryHeader(byte[] handle);

        public static native void addPersonalNGramCount(byte[] patch);

        public static native void addPersonalShortcut(byte[] request);

        public static native void updatePersonalDictionary(byte[] data);

        public static native byte[] savePersonalDictionary(byte[] params);

        public static native byte[] prunePersonalDictionary(byte[] params);

        public static native void cleanPersonalDictionary(byte[] handle);

        public static native byte[] updatePersonalBlacklist(byte[] request);

        public static native byte[] savePersonalBlacklist(byte[] params);

        public static native byte[] updatePersonalAutocorrectBlocker(byte[] request);

        public static native byte[] savePersonalAutocorrectBlocker(byte[] params);
    }

    public static final class DictionaryFacilitator {
        private DictionaryFacilitator() {
        }

        public static native byte[] getSuggestions(byte[] request);

        public static native byte[] getEmojis(byte[] request);
    }

    public static final class ProximityInfo {
        private ProximityInfo() {
        }

        public static native byte[] create(byte[] keyboardDescription);

        public static native byte[] describeDynamicLayout(byte[] request);

        public static native byte[] detectHitKey(byte[] request);

        public static native byte[] detectHitKeyWithDictionary(byte[] request);

        public static native void release(byte[] proximityInfo);
    }

    public static final class MultiAutocc {
        private MultiAutocc() {
        }

        public static native void init(byte[] request);
    }

    public static final class InputModel {
        private InputModel() {
        }

        public static native byte[] update(byte[] request);
    }

    public static final class NgramDistributionTracker {
        private NgramDistributionTracker() {
        }

        public static native byte[] open(byte[] params);

        public static native void close(byte[] handle);

        public static native void saveState(byte[] handle);

        public static native byte[] tryTakeState(byte[] handle);
    }

    public static final class SuggestEvent {
        private SuggestEvent() {
        }

        public static native void notify(byte[] event);
    }

    public static final class UnicodeUtils {
        private UnicodeUtils() {
        }

        public static native byte[] normalize(byte[] request);
    }
}
