package dev.jason.gboardpatches.extension.yandext9.engine;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import dev.jason.gboardpatches.extension.yandext9.proto.YandexProtoWire;

/**
 * Protobuf encoders, decoders, and immutable value models strictly matching
 * {@code NKeyboard.NProto} ({@code keyboard/proto/all.proto}) inside {@code libjni_ykeyboard3.so}.
 */
public final class YandexT9ProtoModels {
    // EDictionaryType
    public static final int DT_UNUSED = 0;
    public static final int DT_MAIN = 1;
    public static final int DT_USER = 2;
    public static final int DT_CONTACTS = 3;
    public static final int DT_USER_HISTORY = 4;

    // ETapModelPredictFlags
    public static final int TPF_DISABLE = 0;
    public static final int TPF_PREDICT_SPACE = 1;
    public static final int TPF_PREDICT_KEYS = 2;
    public static final int TPF_PREDICT_BOTH = 3;

    // TGetSuggestionsRequest.OptionsArray (EOption::MAX_SIZE = 20)
    public static final int OPTIONS_ARRAY_SIZE = 20;
    public static final int CAP_MODE_LOWER = 0;
    public static final int CAP_MODE_FIRST_UPPER = 1;
    public static final int CAP_MODE_ALL_CAPS = 2;

    // TSuggestEvent.EType
    public static final int SUGGEST_EVENT_AUTOCORRECTED = 0;
    public static final int SUGGEST_EVENT_AUTOCORRECT_CANCELLED = 1;
    public static final int SUGGEST_EVENT_SUGGESTION_ACCEPTED = 2;
    public static final int SUGGEST_EVENT_SWIPE = 3;
    public static final int SUGGEST_EVENT_SWIPE_ACCEPTED = 4;
    public static final int SUGGEST_EVENT_SWIPE_CANCELLED = 5;
    public static final int SUGGEST_EVENT_SWIPE_SUGGESTION_ACCEPTED = 6;
    public static final int SUGGEST_EVENT_EMOJI_SEARCH_ACCEPTED = 7;
    public static final int SUGGEST_EVENT_EMOJI_SEARCH_REJECTED = 8;
    public static final int SUGGEST_EVENT_SWIPE_CORRECTION_ACCEPTED = 9;
    public static final int SUGGEST_EVENT_SWIPE_BLOCKED = 10;

    private static final int[] EMPTY_INT_ARRAY = new int[0];

    private YandexT9ProtoModels() {
    }

    // -------------------------------------------------------------------------
    // Public API models shared with gboard-ui
    // -------------------------------------------------------------------------

    public static final class KeyRect {
        public final int x;
        public final int y;
        public final int width;
        public final int height;
        public final int charCode;
        public final int[] moreKeys;

        public KeyRect(int x, int y, int width, int height, int charCode, int[] moreKeys) {
            this.x = x;
            this.y = y;
            this.width = width;
            this.height = height;
            this.charCode = charCode;
            this.moreKeys = (moreKeys != null && moreKeys.length > 0)
                    ? moreKeys.clone()
                    : EMPTY_INT_ARRAY;
        }
    }

    public static final class TouchPoint {
        public final int x;
        public final int y;
        public final int timestampMs;
        public final int pointerId;

        public TouchPoint(int x, int y, int timestampMs, int pointerId) {
            this.x = x;
            this.y = y;
            this.timestampMs = timestampMs;
            this.pointerId = pointerId;
        }
    }

    public static final class SuggestionItem {
        public final String text;
        public final int typeFlags;
        public final String tag;
        public final List<String> additionalForms;

        public SuggestionItem(
                String text,
                int typeFlags,
                String tag,
                List<String> additionalForms
        ) {
            this.text = text != null ? text : "";
            this.typeFlags = typeFlags;
            this.tag = tag != null ? tag : "";
            if (additionalForms == null || additionalForms.isEmpty()) {
                this.additionalForms = Collections.emptyList();
            } else {
                this.additionalForms = Collections.unmodifiableList(new ArrayList<>(additionalForms));
            }
        }
    }

    public static final class SuggestionsResult {
        private static final SuggestionsResult EMPTY = new SuggestionsResult(
                Collections.<SuggestionItem>emptyList(),
                false,
                Collections.<String>emptyList(),
                false
        );

        public final List<SuggestionItem> suggestions;
        public final boolean willAutocorrect;
        public final List<String> emojis;
        public final boolean isBlocked;

        public SuggestionsResult(
                List<SuggestionItem> suggestions,
                boolean willAutocorrect,
                List<String> emojis,
                boolean isBlocked
        ) {
            this.suggestions = (suggestions == null || suggestions.isEmpty())
                    ? Collections.<SuggestionItem>emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(suggestions));
            this.willAutocorrect = willAutocorrect;
            this.emojis = (emojis == null || emojis.isEmpty())
                    ? Collections.<String>emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(emojis));
            this.isBlocked = isBlocked;
        }

        public static SuggestionsResult empty() {
            return EMPTY;
        }
    }

    // -------------------------------------------------------------------------
    // Engine-internal Protobuf carrier objects
    // -------------------------------------------------------------------------

    public static final class DictionaryOpenParams {
        public static final float DEFAULT_TAP_MODEL_EFFECT = -1.0f;
        public static final float DEFAULT_PERSONALIZATION_EFFECT = 0.05f;
        public static final float DEFAULT_MAX_RELATIVE_SCORE_GAP = 0.5f;
        public static final int DEFAULT_MIN_PREDICTION_LENGTH = 2;
        public static final float DEFAULT_MAX_DISTANCE = 30.0f;
        public static final float DEFAULT_MAX_RELATIVE_SWIPE_SCORE_GAP = 1000.0f;

        public String sourceDir;
        public long dictOffset;
        public long dictSize;
        public boolean isUpdatable;
        public String personalDictFilename;
        public int autocorrectType;
        public boolean enablePersonalization;
        public String language;
        public float tapModelEffect = DEFAULT_TAP_MODEL_EFFECT;
        public float personalizationEffect;
        public float maxRelativeScoreGap;
        public int minPredictionLength;
        public float maxDistance;
        public boolean enableGeometricFeatures;
        public boolean disableMainBlacklist;
        public String additionalBlacklistPath;
        public boolean enableAdditionalForms;
        public float maxRelativeSwipeScoreGap;
        public int tapModelPredictFlags;
    }

    public static final class NativeResult {
        public final boolean success;
        public final String exceptionMessage;

        public NativeResult(boolean success, String exceptionMessage) {
            this.success = success;
            this.exceptionMessage = exceptionMessage != null ? exceptionMessage : "";
        }
    }

    public static final class DictionarySession {
        public final long dictionaryHandle;
        public final int dictionaryType;

        public DictionarySession(long dictionaryHandle, int dictionaryType) {
            this.dictionaryHandle = dictionaryHandle;
            this.dictionaryType = dictionaryType;
        }
    }

    public static final class WordInfo {
        public final String word;
        public final boolean isBeginningOfSentence;

        public WordInfo(String word, boolean isBeginningOfSentence) {
            this.word = word != null ? word : "";
            this.isBeginningOfSentence = isBeginningOfSentence;
        }
    }

    public static final class GetSuggestionsRequest {
        public List<DictionarySession> dictionarySessions;
        public String locale;
        public long proximityInfoHandle;
        public List<TouchPoint> points;
        public String input;
        public List<WordInfo> prevWordsInfo;
        public List<Integer> optionsArray;
        public float emojiFactor;
        public String packageName;
        public boolean isUrgent;
        public String fullContext;
        public int fieldActionId;
    }

    public static final class SuggestEventData {
        public long ngramTrackerHandle;
        public String appName;
        public int appFieldId;
        public String language;
        public String typedWord;
        public String suggestedWord;
        public int type;
        public String context;
        public boolean startOfSentence;
        public String source;
        public String swipeCurve;
    }

    // -------------------------------------------------------------------------
    // Encoders matching NKeyboard.NProto field numbers & types
    // -------------------------------------------------------------------------

    public static byte[] encodeDictionaryOpenParams(DictionaryOpenParams params) {
        YandexProtoWire.Writer w = new YandexProtoWire.Writer(128);
        if (params == null) {
            return w.toByteArray();
        }
        if (params.sourceDir != null && !params.sourceDir.isEmpty()) {
            w.writeString(1, params.sourceDir);
        }
        if (params.dictOffset != 0L) {
            w.writeInt64(2, params.dictOffset);
        }
        if (params.dictSize != 0L) {
            w.writeInt64(3, params.dictSize);
        }
        if (params.isUpdatable) {
            w.writeBool(4, true);
        }
        if (params.personalDictFilename != null && !params.personalDictFilename.isEmpty()) {
            w.writeString(5, params.personalDictFilename);
        }
        if (params.autocorrectType != 0) {
            w.writeInt32(6, params.autocorrectType);
        }
        if (params.enablePersonalization) {
            w.writeBool(7, true);
        }
        if (params.language != null && !params.language.isEmpty()) {
            w.writeString(9, params.language);
        }
        if (params.tapModelEffect != 0f) {
            w.writeFloat(10, params.tapModelEffect);
        }
        if (params.personalizationEffect != 0f) {
            w.writeFloat(11, params.personalizationEffect);
        }
        if (params.maxRelativeScoreGap != 0f) {
            w.writeFloat(14, params.maxRelativeScoreGap);
        }
        if (params.minPredictionLength != 0) {
            w.writeUInt32(15, params.minPredictionLength);
        }
        if (params.maxDistance != 0f) {
            w.writeFloat(16, params.maxDistance);
        }
        if (params.enableGeometricFeatures) {
            w.writeBool(17, true);
        }
        if (params.disableMainBlacklist) {
            w.writeBool(18, true);
        }
        if (params.additionalBlacklistPath != null && !params.additionalBlacklistPath.isEmpty()) {
            w.writeString(21, params.additionalBlacklistPath);
        }
        if (params.enableAdditionalForms) {
            w.writeBool(29, true);
        }
        if (params.maxRelativeSwipeScoreGap != 0f) {
            w.writeFloat(31, params.maxRelativeSwipeScoreGap);
        }
        if (params.tapModelPredictFlags != 0) {
            w.writeUInt32(34, params.tapModelPredictFlags);
        }
        return w.toByteArray();
    }

    public static int clampCapitalizationMode(int capitalizationMode) {
        if (capitalizationMode <= CAP_MODE_LOWER) {
            return CAP_MODE_LOWER;
        }
        if (capitalizationMode >= CAP_MODE_ALL_CAPS) {
            return CAP_MODE_ALL_CAPS;
        }
        return CAP_MODE_FIRST_UPPER;
    }

    public static List<Integer> buildOptionsArray(
            boolean isSwipe,
            int capitalizationMode,
            boolean autocorrectEnabled
    ) {
        return buildOptionsArray(isSwipe, isSwipe, capitalizationMode, autocorrectEnabled);
    }

    public static List<Integer> buildOptionsArray(
            boolean isSwipe,
            boolean isFinalSwipe,
            int capitalizationMode,
            boolean autocorrectEnabled
    ) {
        int[] opts = new int[OPTIONS_ARRAY_SIZE];
        opts[0] = isSwipe ? 1 : 0;
        opts[1] = 1;
        opts[2] = 0;
        opts[4] = clampCapitalizationMode(capitalizationMode);
        opts[5] = autocorrectEnabled ? 0 : 1;
        opts[8] = 1;
        opts[9] = 1;
        opts[10] = 0;
        // Native libjni_ykeyboard3.so checks OptionsArray[11] as TRnntDecoder batch.isFinal.
        // Setting it to 1 during live swipe previews permanently finalizes the prefix-cached
        // decoder session on the partial curve; only final ACTION_UP swipe queries may set 1.
        opts[11] = (isSwipe && isFinalSwipe) ? 1 : 0;
        opts[13] = 0;
        opts[14] = 0;
        opts[15] = 0;
        List<Integer> list = new ArrayList<>(OPTIONS_ARRAY_SIZE);
        for (int i = 0; i < OPTIONS_ARRAY_SIZE; i++) {
            list.add(opts[i]);
        }
        return list;
    }

    public static byte[] encodeDictionaryNativeHandle(long handle) {
        YandexProtoWire.Writer w = new YandexProtoWire.Writer(16);
        if (handle != 0L) {
            w.writeInt64(1, handle);
        }
        return w.toByteArray();
    }

    public static long decodeDictionaryNativeHandle(byte[] payload) {
        if (payload == null || payload.length == 0) {
            return 0L;
        }
        YandexProtoWire.Reader r = new YandexProtoWire.Reader(payload);
        long handle = 0L;
        while (r.hasRemaining()) {
            int tag = r.readTag();
            if (tag == 0) {
                break;
            }
            int field = YandexProtoWire.getFieldNumber(tag);
            int wireType = YandexProtoWire.getWireType(tag);
            if (field == 1 && wireType == YandexProtoWire.WIRETYPE_VARINT) {
                handle = r.readInt64();
            } else {
                r.skipField(tag);
            }
        }
        return handle;
    }

    public static NativeResult decodeResult(byte[] payload) {
        if (payload == null || payload.length == 0) {
            return new NativeResult(false, "");
        }
        YandexProtoWire.Reader r = new YandexProtoWire.Reader(payload);
        boolean success = false;
        String message = "";
        while (r.hasRemaining()) {
            int tag = r.readTag();
            if (tag == 0) {
                break;
            }
            int field = YandexProtoWire.getFieldNumber(tag);
            int wireType = YandexProtoWire.getWireType(tag);
            if (field == 1 && wireType == YandexProtoWire.WIRETYPE_VARINT) {
                success = r.readBool();
            } else if (field == 2 && wireType == YandexProtoWire.WIRETYPE_LENGTH_DELIMITED) {
                message = decodeNativeExceptionMessage(r.readSubmessage());
            } else {
                r.skipField(tag);
            }
        }
        return new NativeResult(success, message);
    }

    private static String decodeNativeExceptionMessage(YandexProtoWire.Reader sub) {
        String message = "";
        while (sub.hasRemaining()) {
            int tag = sub.readTag();
            if (tag == 0) {
                break;
            }
            if (YandexProtoWire.getFieldNumber(tag) == 1
                    && YandexProtoWire.getWireType(tag) == YandexProtoWire.WIRETYPE_LENGTH_DELIMITED) {
                message = sub.readString();
            } else {
                sub.skipField(tag);
            }
        }
        return message;
    }

    public static byte[] encodeMultiAutoccInitRequest(String modelPath) {
        YandexProtoWire.Writer w = new YandexProtoWire.Writer(64);
        if (modelPath != null && !modelPath.isEmpty()) {
            w.writeString(1, modelPath);
        }
        return w.toByteArray();
    }

    public static byte[] encodeKey(KeyRect key) {
        YandexProtoWire.Writer w = new YandexProtoWire.Writer(32);
        if (key == null) {
            return w.toByteArray();
        }
        if (key.x != 0) {
            w.writeInt32(1, key.x);
        }
        if (key.y != 0) {
            w.writeInt32(2, key.y);
        }
        if (key.width != 0) {
            w.writeInt32(3, key.width);
        }
        if (key.height != 0) {
            w.writeInt32(4, key.height);
        }
        if (key.charCode != 0) {
            w.writeInt32(5, key.charCode);
        }
        if (key.moreKeys != null && key.moreKeys.length > 0) {
            w.writePackedInt32(7, key.moreKeys);
        }
        return w.toByteArray();
    }

    public static byte[] encodeKeyboardDescription(
            String locale,
            int keyboardWidth,
            int keyboardHeight,
            int mostCommonKeyWidth,
            int mostCommonKeyHeight,
            List<KeyRect> keys,
            String layoutId
    ) {
        YandexProtoWire.Writer w = new YandexProtoWire.Writer(256);
        if (locale != null && !locale.isEmpty()) {
            w.writeString(1, locale);
        }
        if (keyboardWidth != 0) {
            w.writeInt32(2, keyboardWidth);
        }
        if (keyboardHeight != 0) {
            w.writeInt32(3, keyboardHeight);
        }
        if (mostCommonKeyWidth != 0) {
            w.writeInt32(4, mostCommonKeyWidth);
        }
        if (mostCommonKeyHeight != 0) {
            w.writeInt32(5, mostCommonKeyHeight);
        }
        if (keys != null) {
            for (int i = 0; i < keys.size(); i++) {
                KeyRect key = keys.get(i);
                if (key != null) {
                    w.writeMessage(6, encodeKey(key));
                }
            }
        }
        if (layoutId != null && !layoutId.isEmpty()) {
            w.writeString(7, layoutId);
        }
        return w.toByteArray();
    }

    public static byte[] encodeProximityInfo(long handle) {
        YandexProtoWire.Writer w = new YandexProtoWire.Writer(16);
        if (handle != 0L) {
            w.writeInt64(1, handle);
        }
        return w.toByteArray();
    }

    public static long decodeProximityInfo(byte[] payload) {
        if (payload == null || payload.length == 0) {
            return 0L;
        }
        YandexProtoWire.Reader r = new YandexProtoWire.Reader(payload);
        long handle = 0L;
        while (r.hasRemaining()) {
            int tag = r.readTag();
            if (tag == 0) {
                break;
            }
            if (YandexProtoWire.getFieldNumber(tag) == 1
                    && YandexProtoWire.getWireType(tag) == YandexProtoWire.WIRETYPE_VARINT) {
                handle = r.readInt64();
            } else {
                r.skipField(tag);
            }
        }
        return handle;
    }

    public static byte[] encodePointerPoint(TouchPoint point) {
        YandexProtoWire.Writer w = new YandexProtoWire.Writer(24);
        if (point == null) {
            return w.toByteArray();
        }
        if (point.x != 0) {
            w.writeInt32(1, point.x);
        }
        if (point.y != 0) {
            w.writeInt32(2, point.y);
        }
        if (point.timestampMs != 0) {
            w.writeInt32(3, point.timestampMs);
        }
        if (point.pointerId != 0) {
            w.writeInt32(4, point.pointerId);
        }
        return w.toByteArray();
    }

    public static byte[] encodeWordInfo(WordInfo wordInfo) {
        YandexProtoWire.Writer w = new YandexProtoWire.Writer(32);
        if (wordInfo == null) {
            return w.toByteArray();
        }
        if (wordInfo.word != null && !wordInfo.word.isEmpty()) {
            w.writeString(1, wordInfo.word);
        }
        if (wordInfo.isBeginningOfSentence) {
            w.writeBool(2, true);
        }
        return w.toByteArray();
    }

    public static byte[] encodeDictionarySession(DictionarySession session) {
        YandexProtoWire.Writer w = new YandexProtoWire.Writer(24);
        if (session == null) {
            return w.toByteArray();
        }
        if (session.dictionaryHandle != 0L) {
            w.writeMessage(1, encodeDictionaryNativeHandle(session.dictionaryHandle));
        }
        if (session.dictionaryType != 0) {
            w.writeEnum(2, session.dictionaryType);
        }
        return w.toByteArray();
    }

    public static byte[] encodeGetSuggestionsRequest(GetSuggestionsRequest request) {
        YandexProtoWire.Writer w = new YandexProtoWire.Writer(256);
        if (request == null) {
            return w.toByteArray();
        }
        if (request.dictionarySessions != null) {
            for (int i = 0; i < request.dictionarySessions.size(); i++) {
                DictionarySession session = request.dictionarySessions.get(i);
                if (session != null && session.dictionaryHandle != 0L) {
                    w.writeMessage(1, encodeDictionarySession(session));
                }
            }
        }
        if (request.locale != null && !request.locale.isEmpty()) {
            w.writeString(2, request.locale);
        }
        if (request.proximityInfoHandle != 0L) {
            w.writeMessage(3, encodeProximityInfo(request.proximityInfoHandle));
        }
        if (request.points != null) {
            for (int i = 0; i < request.points.size(); i++) {
                TouchPoint point = request.points.get(i);
                if (point != null) {
                    w.writeMessage(4, encodePointerPoint(point));
                }
            }
        }
        if (request.input != null && !request.input.isEmpty()) {
            w.writeString(5, request.input);
        }
        if (request.prevWordsInfo != null) {
            for (int i = 0; i < request.prevWordsInfo.size(); i++) {
                WordInfo wordInfo = request.prevWordsInfo.get(i);
                if (wordInfo != null) {
                    w.writeMessage(6, encodeWordInfo(wordInfo));
                }
            }
        }
        if (request.optionsArray != null && !request.optionsArray.isEmpty()) {
            w.writePackedInt32(7, request.optionsArray);
        }
        if (request.emojiFactor != 0f) {
            w.writeFloat(8, request.emojiFactor);
        }
        if (request.packageName != null && !request.packageName.isEmpty()) {
            w.writeString(9, request.packageName);
        }
        if (request.isUrgent) {
            w.writeBool(10, true);
        }
        if (request.fullContext != null && !request.fullContext.isEmpty()) {
            w.writeString(11, request.fullContext);
        }
        if (request.fieldActionId != 0) {
            w.writeInt32(12, request.fieldActionId);
        }
        return w.toByteArray();
    }

    public static byte[] encodeDictionaryPatch(
            long dictionaryHandle,
            List<WordInfo> prevWordsInfo,
            String word,
            int countDelta
    ) {
        YandexProtoWire.Writer w = new YandexProtoWire.Writer(64);
        if (dictionaryHandle != 0L) {
            w.writeMessage(1, encodeDictionaryNativeHandle(dictionaryHandle));
        }
        if (prevWordsInfo != null) {
            for (int i = 0; i < prevWordsInfo.size(); i++) {
                WordInfo info = prevWordsInfo.get(i);
                if (info != null) {
                    w.writeMessage(2, encodeWordInfo(info));
                }
            }
        }
        if (word != null && !word.isEmpty()) {
            w.writeString(3, word);
        }
        if (countDelta != 0) {
            w.writeInt32(4, countDelta);
        }
        return w.toByteArray();
    }

    public static byte[] encodePersonalDictionarySaveParams(long dictionaryHandle, String filename) {
        YandexProtoWire.Writer w = new YandexProtoWire.Writer(64);
        if (dictionaryHandle != 0L) {
            w.writeMessage(1, encodeDictionaryNativeHandle(dictionaryHandle));
        }
        if (filename != null && !filename.isEmpty()) {
            w.writeString(2, filename);
        }
        return w.toByteArray();
    }

    public static byte[] encodeSuggestEvent(SuggestEventData event) {
        YandexProtoWire.Writer w = new YandexProtoWire.Writer(128);
        if (event == null) {
            return w.toByteArray();
        }
        if (event.ngramTrackerHandle != 0L) {
            YandexProtoWire.Writer tracker = new YandexProtoWire.Writer(16);
            tracker.writeInt64(1, event.ngramTrackerHandle);
            w.writeMessage(1, tracker.toByteArray());
        }
        if (event.appName != null && !event.appName.isEmpty()) {
            w.writeString(2, event.appName);
        }
        if (event.appFieldId != 0) {
            w.writeInt32(3, event.appFieldId);
        }
        if (event.language != null && !event.language.isEmpty()) {
            w.writeString(4, event.language);
        }
        if (event.typedWord != null && !event.typedWord.isEmpty()) {
            w.writeString(5, event.typedWord);
        }
        if (event.suggestedWord != null && !event.suggestedWord.isEmpty()) {
            w.writeString(6, event.suggestedWord);
        }
        if (event.type != 0) {
            w.writeEnum(7, event.type);
        }
        if (event.context != null && !event.context.isEmpty()) {
            w.writeString(8, event.context);
        }
        if (event.startOfSentence) {
            w.writeBool(9, true);
        }
        if (event.source != null && !event.source.isEmpty()) {
            w.writeString(10, event.source);
        }
        if (event.swipeCurve != null && !event.swipeCurve.isEmpty()) {
            w.writeString(11, event.swipeCurve);
        }
        return w.toByteArray();
    }

    // -------------------------------------------------------------------------
    // Decoders & test helpers for TGetSuggestionsResult / TSuggestedNGram
    // -------------------------------------------------------------------------

    public static byte[] encodeSuggestedNGram(SuggestionItem item) {
        YandexProtoWire.Writer w = new YandexProtoWire.Writer(64);
        if (item == null) {
            return w.toByteArray();
        }
        if (!item.text.isEmpty()) {
            w.writeString(1, item.text);
        }
        if (item.typeFlags != 0) {
            w.writeInt32(3, item.typeFlags);
        }
        if (!item.tag.isEmpty()) {
            w.writeString(5, item.tag);
        }
        for (int i = 0; i < item.additionalForms.size(); i++) {
            String form = item.additionalForms.get(i);
            if (form != null) {
                w.writeString(6, form);
            }
        }
        return w.toByteArray();
    }

    public static byte[] encodeGetSuggestionsResult(SuggestionsResult result) {
        YandexProtoWire.Writer w = new YandexProtoWire.Writer(128);
        if (result == null) {
            return w.toByteArray();
        }
        for (int i = 0; i < result.suggestions.size(); i++) {
            w.writeMessage(1, encodeSuggestedNGram(result.suggestions.get(i)));
        }
        if (result.willAutocorrect) {
            w.writeBool(2, true);
        }
        for (int i = 0; i < result.emojis.size(); i++) {
            String emoji = result.emojis.get(i);
            if (emoji != null) {
                w.writeString(4, emoji);
            }
        }
        if (result.isBlocked) {
            w.writeBool(5, true);
        }
        return w.toByteArray();
    }

    public static SuggestionsResult decodeGetSuggestionsResult(byte[] payload) {
        if (payload == null || payload.length == 0) {
            return SuggestionsResult.empty();
        }
        YandexProtoWire.Reader r = new YandexProtoWire.Reader(payload);
        List<SuggestionItem> suggestions = new ArrayList<>();
        boolean willAutocorrect = false;
        List<String> emojis = new ArrayList<>();
        boolean isBlocked = false;

        while (r.hasRemaining()) {
            int tag = r.readTag();
            if (tag == 0) {
                break;
            }
            int field = YandexProtoWire.getFieldNumber(tag);
            int wireType = YandexProtoWire.getWireType(tag);
            if (field == 1 && wireType == YandexProtoWire.WIRETYPE_LENGTH_DELIMITED) {
                SuggestionItem item = decodeSuggestedNGram(r.readSubmessage());
                if (!item.text.isEmpty()) {
                    suggestions.add(item);
                }
            } else if (field == 2 && wireType == YandexProtoWire.WIRETYPE_VARINT) {
                willAutocorrect = r.readBool();
            } else if (field == 4 && wireType == YandexProtoWire.WIRETYPE_LENGTH_DELIMITED) {
                emojis.add(r.readString());
            } else if (field == 5 && wireType == YandexProtoWire.WIRETYPE_VARINT) {
                isBlocked = r.readBool();
            } else {
                r.skipField(tag);
            }
        }
        return new SuggestionsResult(suggestions, willAutocorrect, emojis, isBlocked);
    }

    private static SuggestionItem decodeSuggestedNGram(YandexProtoWire.Reader sub) {
        String text = "";
        int typeFlags = 0;
        String tagValue = "";
        List<String> additionalForms = null;

        while (sub.hasRemaining()) {
            int tag = sub.readTag();
            if (tag == 0) {
                break;
            }
            int field = YandexProtoWire.getFieldNumber(tag);
            int wireType = YandexProtoWire.getWireType(tag);
            if (field == 1 && wireType == YandexProtoWire.WIRETYPE_LENGTH_DELIMITED) {
                text = sub.readString();
            } else if (field == 3 && wireType == YandexProtoWire.WIRETYPE_VARINT) {
                typeFlags = sub.readInt32();
            } else if (field == 5 && wireType == YandexProtoWire.WIRETYPE_LENGTH_DELIMITED) {
                tagValue = sub.readString();
            } else if (field == 6 && wireType == YandexProtoWire.WIRETYPE_LENGTH_DELIMITED) {
                if (additionalForms == null) {
                    additionalForms = new ArrayList<>();
                }
                additionalForms.add(sub.readString());
            } else {
                sub.skipField(tag);
            }
        }
        return new SuggestionItem(text, typeFlags, tagValue, additionalForms);
    }
}
