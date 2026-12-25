package dev.jason.gboardpatches.extension.yandext9.proto;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import dev.jason.gboardpatches.extension.yandext9.engine.YandexT9ProtoModels;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class YandexProtoWireTest {

    @Test
    public void roundTripsAllWirePrimitivesAndUnknownFieldSkipping() {
        YandexProtoWire.Writer w = new YandexProtoWire.Writer();
        w.writeInt32(1, 42);
        w.writeInt32(2, -123456);
        w.writeUInt32(3, 0x80000001);
        w.writeInt64(4, Long.MIN_VALUE);
        w.writeInt64(5, Long.MAX_VALUE);
        w.writeBool(6, true);
        w.writeFloat(7, 0.387f);
        w.writeDouble(8, 3.141592653589793d);
        w.writeString(9, "привет мир 🌍");
        w.writeBytes(10, new byte[]{1, 2, -1, 127});
        w.writePackedInt32(11, new int[]{0, 1, -5, 1024});
        // Unknown fields to verify skipField on varint, fixed32, fixed64, length-delimited, and group
        w.writeInt64(50, 999999L);
        w.writeFixed32(51, 0x12345678);
        w.writeFixed64(52, 0x0102030405060708L);
        w.writeString(53, "skip-me");
        w.writeTag(54, YandexProtoWire.WIRETYPE_START_GROUP);
        w.writeInt32(1, 77);
        w.writeString(2, "inside-group");
        w.writeTag(54, YandexProtoWire.WIRETYPE_END_GROUP);
        w.writeString(12, "after-unknowns");

        YandexProtoWire.Reader r = new YandexProtoWire.Reader(w.toByteArray());
        int f1 = 0;
        int f2 = 0;
        int f3 = 0;
        long f4 = 0L;
        long f5 = 0L;
        boolean f6 = false;
        float f7 = 0f;
        double f8 = 0d;
        String f9 = null;
        byte[] f10 = null;
        List<Integer> f11 = new ArrayList<>();
        String f12 = null;

        while (r.hasRemaining()) {
            int tag = r.readTag();
            int field = YandexProtoWire.getFieldNumber(tag);
            switch (field) {
                case 1:
                    f1 = r.readInt32();
                    break;
                case 2:
                    f2 = r.readInt32();
                    break;
                case 3:
                    f3 = r.readUInt32();
                    break;
                case 4:
                    f4 = r.readInt64();
                    break;
                case 5:
                    f5 = r.readInt64();
                    break;
                case 6:
                    f6 = r.readBool();
                    break;
                case 7:
                    f7 = r.readFloat();
                    break;
                case 8:
                    f8 = r.readDouble();
                    break;
                case 9:
                    f9 = r.readString();
                    break;
                case 10:
                    f10 = r.readBytes();
                    break;
                case 11:
                    r.readPackedInt32(f11);
                    break;
                case 12:
                    f12 = r.readString();
                    break;
                default:
                    r.skipField(tag);
                    break;
            }
        }

        assertEquals(42, f1);
        assertEquals(-123456, f2);
        assertEquals(0x80000001, f3);
        assertEquals(Long.MIN_VALUE, f4);
        assertEquals(Long.MAX_VALUE, f5);
        assertTrue(f6);
        assertEquals(0.387f, f7, 1e-6f);
        assertEquals(3.141592653589793d, f8, 1e-12d);
        assertEquals("привет мир 🌍", f9);
        assertArrayEquals(new byte[]{1, 2, -1, 127}, f10);
        assertEquals(Arrays.asList(0, 1, -5, 1024), f11);
        assertEquals("after-unknowns", f12);
    }

    @Test
    public void rejectsTruncatedAndCorruptedVarintPayloads() {
        try {
            YandexProtoWire.Reader r = new YandexProtoWire.Reader(new byte[]{(byte) 0x80});
            r.readTag();
            fail("Expected truncated varint to fail");
        } catch (IllegalArgumentException expected) {
            // expected
        }

        try {
            byte[] overlong = new byte[12];
            Arrays.fill(overlong, (byte) 0x81);
            YandexProtoWire.Reader r = new YandexProtoWire.Reader(overlong);
            r.readRawVarint64();
            fail("Expected >10-byte varint to fail");
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }

    @Test
    public void encodesDictionaryOpenParamsWithExactAllProtoFieldNumbers() {
        YandexT9ProtoModels.DictionaryOpenParams params =
                new YandexT9ProtoModels.DictionaryOpenParams();
        params.sourceDir = "/data/dicts/ru/main_ru";
        params.isUpdatable = true;
        params.personalDictFilename = "/data/personal/personal_ru.dict";
        params.autocorrectType = 1;
        params.enablePersonalization = true;
        params.language = "ru";
        params.enableGeometricFeatures = true;
        params.additionalBlacklistPath = "/data/dicts/ru/blacklist_ru";
        params.enableAdditionalForms = true;
        params.tapModelPredictFlags = YandexT9ProtoModels.TPF_PREDICT_BOTH;

        byte[] encoded = YandexT9ProtoModels.encodeDictionaryOpenParams(params);
        YandexProtoWire.Reader r = new YandexProtoWire.Reader(encoded);

        String sourceDir = null;
        boolean isUpdatable = false;
        String personal = null;
        int acType = 0;
        boolean enablePers = false;
        String lang = null;
        boolean geom = false;
        String blacklist = null;
        boolean addForms = false;
        int tapFlags = 0;

        while (r.hasRemaining()) {
            int tag = r.readTag();
            switch (YandexProtoWire.getFieldNumber(tag)) {
                case 1:
                    sourceDir = r.readString();
                    break;
                case 4:
                    isUpdatable = r.readBool();
                    break;
                case 5:
                    personal = r.readString();
                    break;
                case 6:
                    acType = r.readInt32();
                    break;
                case 7:
                    enablePers = r.readBool();
                    break;
                case 9:
                    lang = r.readString();
                    break;
                case 17:
                    geom = r.readBool();
                    break;
                case 21:
                    blacklist = r.readString();
                    break;
                case 29:
                    addForms = r.readBool();
                    break;
                case 34:
                    tapFlags = r.readUInt32();
                    break;
                default:
                    fail("Unexpected field number: " + YandexProtoWire.getFieldNumber(tag));
            }
        }

        assertEquals("/data/dicts/ru/main_ru", sourceDir);
        assertTrue(isUpdatable);
        assertEquals("/data/personal/personal_ru.dict", personal);
        assertEquals(1, acType);
        assertTrue(enablePers);
        assertEquals("ru", lang);
        assertTrue(geom);
        assertEquals("/data/dicts/ru/blacklist_ru", blacklist);
        assertTrue(addForms);
        assertEquals(3, tapFlags);
    }

    @Test
    public void encodesKeyboardDescriptionAndKeyWithMoreKeysOnField7() {
        YandexT9ProtoModels.KeyRect key = new YandexT9ProtoModels.KeyRect(
                10, 20, 96, 120, 'е', new int[]{'ё'}
        );
        byte[] encoded = YandexT9ProtoModels.encodeKeyboardDescription(
                "ru", 1080, 720, 96, 120, Collections.singletonList(key), "ru_qwerty"
        );

        YandexProtoWire.Reader r = new YandexProtoWire.Reader(encoded);
        String locale = null;
        int width = 0;
        int height = 0;
        String layoutId = null;
        int keyChar = 0;
        List<Integer> moreKeys = new ArrayList<>();

        while (r.hasRemaining()) {
            int tag = r.readTag();
            switch (YandexProtoWire.getFieldNumber(tag)) {
                case 1:
                    locale = r.readString();
                    break;
                case 2:
                    width = r.readInt32();
                    break;
                case 3:
                    height = r.readInt32();
                    break;
                case 6:
                    YandexProtoWire.Reader keyReader = r.readSubmessage();
                    while (keyReader.hasRemaining()) {
                        int kTag = keyReader.readTag();
                        int kField = YandexProtoWire.getFieldNumber(kTag);
                        if (kField == 5) {
                            keyChar = keyReader.readInt32();
                        } else if (kField == 7) {
                            keyReader.readPackedInt32(moreKeys);
                        } else {
                            keyReader.skipField(kTag);
                        }
                    }
                    break;
                case 7:
                    layoutId = r.readString();
                    break;
                default:
                    r.skipField(tag);
                    break;
            }
        }

        assertEquals("ru", locale);
        assertEquals(1080, width);
        assertEquals(720, height);
        assertEquals("ru_qwerty", layoutId);
        assertEquals((int) 'е', keyChar);
        assertEquals(Collections.singletonList((int) 'ё'), moreKeys);
    }

    @Test
    public void roundTripsGetSuggestionsResultWithCyrillicFormsEmojisAndResultStatus() {
        List<YandexT9ProtoModels.SuggestionItem> items = Arrays.asList(
                new YandexT9ProtoModels.SuggestionItem(
                        "привет", 0x05, "main", Arrays.asList("привета", "привету")),
                new YandexT9ProtoModels.SuggestionItem(
                        "пример", 0x01, "", Collections.<String>emptyList())
        );
        YandexT9ProtoModels.SuggestionsResult original = new YandexT9ProtoModels.SuggestionsResult(
                items,
                true,
                Arrays.asList("👋", "😊"),
                false
        );

        byte[] wire = YandexT9ProtoModels.encodeGetSuggestionsResult(original);
        YandexT9ProtoModels.SuggestionsResult decoded =
                YandexT9ProtoModels.decodeGetSuggestionsResult(wire);

        assertTrue(decoded.willAutocorrect);
        assertFalse(decoded.isBlocked);
        assertEquals(2, decoded.suggestions.size());
        assertEquals("привет", decoded.suggestions.get(0).text);
        assertEquals(0x05, decoded.suggestions.get(0).typeFlags);
        assertEquals("main", decoded.suggestions.get(0).tag);
        assertEquals(Arrays.asList("привета", "привету"), decoded.suggestions.get(0).additionalForms);
        assertEquals("пример", decoded.suggestions.get(1).text);
        assertEquals(Arrays.asList("👋", "😊"), decoded.emojis);

        // Native handle & TResult decoding
        long dictHandle = 0x7A11223344556677L;
        assertEquals(
                dictHandle,
                YandexT9ProtoModels.decodeDictionaryNativeHandle(
                        YandexT9ProtoModels.encodeDictionaryNativeHandle(dictHandle))
        );
        assertEquals(
                0x1122334455L,
                YandexT9ProtoModels.decodeProximityInfo(
                        YandexT9ProtoModels.encodeProximityInfo(0x1122334455L))
        );

        YandexProtoWire.Writer exWriter = new YandexProtoWire.Writer();
        exWriter.writeString(1, "disk full");
        YandexProtoWire.Writer resWriter = new YandexProtoWire.Writer();
        resWriter.writeBool(1, false);
        resWriter.writeMessage(2, exWriter.toByteArray());
        YandexT9ProtoModels.NativeResult status =
                YandexT9ProtoModels.decodeResult(resWriter.toByteArray());
        assertFalse(status.success);
        assertEquals("disk full", status.exceptionMessage);
    }
}
