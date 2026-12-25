package dev.jason.gboardpatches.extension.yandext9.proto;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Minimal, zero-dependency Protobuf wire-format encoder and decoder supporting standard proto3
 * scalar types, length-delimited strings/bytes/submessages, packed and unpacked repeated scalars,
 * and safe skipping of unknown fields.
 */
public final class YandexProtoWire {
    public static final int WIRETYPE_VARINT = 0;
    public static final int WIRETYPE_FIXED64 = 1;
    public static final int WIRETYPE_LENGTH_DELIMITED = 2;
    public static final int WIRETYPE_START_GROUP = 3;
    public static final int WIRETYPE_END_GROUP = 4;
    public static final int WIRETYPE_FIXED32 = 5;

    private static final int MAX_GROUP_DEPTH = 32;

    private YandexProtoWire() {
    }

    public static int makeTag(int fieldNumber, int wireType) {
        return (fieldNumber << 3) | wireType;
    }

    public static int getFieldNumber(int tag) {
        return tag >>> 3;
    }

    public static int getWireType(int tag) {
        return tag & 0x7;
    }

    public static final class Writer {
        private final ByteArrayOutputStream out;

        public Writer() {
            this(64);
        }

        public Writer(int initialCapacity) {
            this.out = new ByteArrayOutputStream(Math.max(16, initialCapacity));
        }

        public void writeTag(int fieldNumber, int wireType) {
            if (fieldNumber <= 0) {
                throw new IllegalArgumentException("Invalid Protobuf field number: " + fieldNumber);
            }
            writeRawVarint32(makeTag(fieldNumber, wireType));
        }

        public void writeRawVarint32(int value) {
            int v = value;
            while ((v & ~0x7F) != 0) {
                out.write((v & 0x7F) | 0x80);
                v >>>= 7;
            }
            out.write(v);
        }

        public void writeRawVarint64(long value) {
            long v = value;
            while ((v & ~0x7FL) != 0L) {
                out.write((int) ((v & 0x7FL) | 0x80L));
                v >>>= 7;
            }
            out.write((int) v);
        }

        public void writeInt32(int fieldNumber, int value) {
            writeTag(fieldNumber, WIRETYPE_VARINT);
            if (value >= 0) {
                writeRawVarint32(value);
            } else {
                // Protobuf int32 negative values are sign-extended to 64-bit varints (10 bytes).
                writeRawVarint64((long) value);
            }
        }

        public void writeUInt32(int fieldNumber, int value) {
            writeTag(fieldNumber, WIRETYPE_VARINT);
            writeRawVarint64(value & 0xFFFFFFFFL);
        }

        public void writeInt64(int fieldNumber, long value) {
            writeTag(fieldNumber, WIRETYPE_VARINT);
            writeRawVarint64(value);
        }

        public void writeUInt64(int fieldNumber, long value) {
            writeTag(fieldNumber, WIRETYPE_VARINT);
            writeRawVarint64(value);
        }

        public void writeBool(int fieldNumber, boolean value) {
            writeTag(fieldNumber, WIRETYPE_VARINT);
            out.write(value ? 1 : 0);
        }

        public void writeEnum(int fieldNumber, int value) {
            writeInt32(fieldNumber, value);
        }

        public void writeFixed32(int fieldNumber, int value) {
            writeTag(fieldNumber, WIRETYPE_FIXED32);
            writeRawLittleEndian32(value);
        }

        public void writeFloat(int fieldNumber, float value) {
            writeFixed32(fieldNumber, Float.floatToRawIntBits(value));
        }

        public void writeFixed64(int fieldNumber, long value) {
            writeTag(fieldNumber, WIRETYPE_FIXED64);
            writeRawLittleEndian64(value);
        }

        public void writeDouble(int fieldNumber, double value) {
            writeFixed64(fieldNumber, Double.doubleToRawLongBits(value));
        }

        public void writeBytes(int fieldNumber, byte[] value) {
            if (value == null) {
                return;
            }
            writeTag(fieldNumber, WIRETYPE_LENGTH_DELIMITED);
            writeRawVarint32(value.length);
            out.write(value, 0, value.length);
        }

        public void writeString(int fieldNumber, String value) {
            if (value == null) {
                return;
            }
            byte[] utf8 = value.getBytes(StandardCharsets.UTF_8);
            writeBytes(fieldNumber, utf8);
        }

        public void writeMessage(int fieldNumber, byte[] encodedMessage) {
            if (encodedMessage == null) {
                return;
            }
            writeBytes(fieldNumber, encodedMessage);
        }

        public void writePackedInt32(int fieldNumber, int[] values) {
            if (values == null || values.length == 0) {
                return;
            }
            Writer packed = new Writer(values.length * 4);
            for (int v : values) {
                if (v >= 0) {
                    packed.writeRawVarint32(v);
                } else {
                    packed.writeRawVarint64((long) v);
                }
            }
            writeBytes(fieldNumber, packed.toByteArray());
        }

        public void writePackedInt32(int fieldNumber, List<Integer> values) {
            if (values == null || values.isEmpty()) {
                return;
            }
            Writer packed = new Writer(values.size() * 4);
            for (int i = 0; i < values.size(); i++) {
                Integer boxed = values.get(i);
                int v = boxed != null ? boxed.intValue() : 0;
                if (v >= 0) {
                    packed.writeRawVarint32(v);
                } else {
                    packed.writeRawVarint64((long) v);
                }
            }
            writeBytes(fieldNumber, packed.toByteArray());
        }

        public void writePackedFloat(int fieldNumber, List<Float> values) {
            if (values == null || values.isEmpty()) {
                return;
            }
            Writer packed = new Writer(values.size() * 4);
            for (int i = 0; i < values.size(); i++) {
                Float boxed = values.get(i);
                float v = boxed != null ? boxed.floatValue() : 0f;
                packed.writeRawLittleEndian32(Float.floatToRawIntBits(v));
            }
            writeBytes(fieldNumber, packed.toByteArray());
        }

        private void writeRawLittleEndian32(int value) {
            out.write(value & 0xFF);
            out.write((value >>> 8) & 0xFF);
            out.write((value >>> 16) & 0xFF);
            out.write((value >>> 24) & 0xFF);
        }

        private void writeRawLittleEndian64(long value) {
            out.write((int) (value & 0xFFL));
            out.write((int) ((value >>> 8) & 0xFFL));
            out.write((int) ((value >>> 16) & 0xFFL));
            out.write((int) ((value >>> 24) & 0xFFL));
            out.write((int) ((value >>> 32) & 0xFFL));
            out.write((int) ((value >>> 40) & 0xFFL));
            out.write((int) ((value >>> 48) & 0xFFL));
            out.write((int) ((value >>> 56) & 0xFFL));
        }

        public byte[] toByteArray() {
            return out.toByteArray();
        }
    }

    public static final class Reader {
        private final byte[] buffer;
        private int pos;
        private final int limit;

        public Reader(byte[] buffer) {
            this(buffer != null ? buffer : new byte[0], 0, buffer != null ? buffer.length : 0);
        }

        public Reader(byte[] buffer, int offset, int length) {
            if (buffer == null) {
                throw new IllegalArgumentException("Buffer must not be null");
            }
            if (offset < 0 || length < 0 || offset > buffer.length || offset + length > buffer.length) {
                throw new IllegalArgumentException("Invalid slice bounds");
            }
            this.buffer = buffer;
            this.pos = offset;
            this.limit = offset + length;
        }

        public boolean hasRemaining() {
            return pos < limit;
        }

        /**
         * Reads the next field tag, or returns {@code 0} when the end of the buffer is reached.
         */
        public int readTag() {
            if (pos >= limit) {
                return 0;
            }
            int tag = readRawVarint32();
            if (getFieldNumber(tag) == 0) {
                throw new IllegalArgumentException("Invalid Protobuf tag with zero field number: " + tag);
            }
            return tag;
        }

        public int readRawVarint32() {
            return (int) readRawVarint64();
        }

        public long readRawVarint64() {
            long result = 0L;
            int shift = 0;
            while (shift < 64) {
                if (pos >= limit) {
                    throw new IllegalArgumentException("Truncated Protobuf varint");
                }
                byte b = buffer[pos++];
                result |= (long) (b & 0x7F) << shift;
                if ((b & 0x80) == 0) {
                    return result;
                }
                shift += 7;
            }
            throw new IllegalArgumentException("Malformed Protobuf varint (> 10 bytes)");
        }

        public int readInt32() {
            return (int) readRawVarint64();
        }

        public int readUInt32() {
            return (int) readRawVarint64();
        }

        public long readInt64() {
            return readRawVarint64();
        }

        public long readUInt64() {
            return readRawVarint64();
        }

        public boolean readBool() {
            return readRawVarint64() != 0L;
        }

        public int readEnum() {
            return (int) readRawVarint64();
        }

        public int readFixed32() {
            ensureRemaining(4);
            int b0 = buffer[pos++] & 0xFF;
            int b1 = buffer[pos++] & 0xFF;
            int b2 = buffer[pos++] & 0xFF;
            int b3 = buffer[pos++] & 0xFF;
            return b0 | (b1 << 8) | (b2 << 16) | (b3 << 24);
        }

        public float readFloat() {
            return Float.intBitsToFloat(readFixed32());
        }

        public long readFixed64() {
            ensureRemaining(8);
            long b0 = buffer[pos++] & 0xFFL;
            long b1 = buffer[pos++] & 0xFFL;
            long b2 = buffer[pos++] & 0xFFL;
            long b3 = buffer[pos++] & 0xFFL;
            long b4 = buffer[pos++] & 0xFFL;
            long b5 = buffer[pos++] & 0xFFL;
            long b6 = buffer[pos++] & 0xFFL;
            long b7 = buffer[pos++] & 0xFFL;
            return b0
                    | (b1 << 8)
                    | (b2 << 16)
                    | (b3 << 24)
                    | (b4 << 32)
                    | (b5 << 40)
                    | (b6 << 48)
                    | (b7 << 56);
        }

        public double readDouble() {
            return Double.longBitsToDouble(readFixed64());
        }

        public byte[] readBytes() {
            int length = readLength();
            byte[] out = new byte[length];
            System.arraycopy(buffer, pos, out, 0, length);
            pos += length;
            return out;
        }

        public String readString() {
            int length = readLength();
            String value = new String(buffer, pos, length, StandardCharsets.UTF_8);
            pos += length;
            return value;
        }

        public Reader readSubmessage() {
            int length = readLength();
            int start = pos;
            pos += length;
            return new Reader(buffer, start, length);
        }

        public void readPackedInt32(List<Integer> out) {
            Reader sub = readSubmessage();
            while (sub.hasRemaining()) {
                out.add(sub.readInt32());
            }
        }

        public void readPackedFloat(List<Float> out) {
            Reader sub = readSubmessage();
            while (sub.hasRemaining()) {
                out.add(sub.readFloat());
            }
        }

        public void skipField(int tag) {
            skipFieldInternal(tag, 0);
        }

        private void skipFieldInternal(int tag, int depth) {
            int wireType = getWireType(tag);
            switch (wireType) {
                case WIRETYPE_VARINT:
                    readRawVarint64();
                    break;
                case WIRETYPE_FIXED64:
                    ensureRemaining(8);
                    pos += 8;
                    break;
                case WIRETYPE_LENGTH_DELIMITED:
                    int length = readLength();
                    pos += length;
                    break;
                case WIRETYPE_START_GROUP:
                    if (depth >= MAX_GROUP_DEPTH) {
                        throw new IllegalArgumentException("Protobuf group nesting depth exceeded");
                    }
                    int expectedEndTag = makeTag(getFieldNumber(tag), WIRETYPE_END_GROUP);
                    while (true) {
                        int nextTag = readTag();
                        if (nextTag == 0) {
                            throw new IllegalArgumentException("Unterminated Protobuf group");
                        }
                        if (nextTag == expectedEndTag) {
                            break;
                        }
                        skipFieldInternal(nextTag, depth + 1);
                    }
                    break;
                case WIRETYPE_FIXED32:
                    ensureRemaining(4);
                    pos += 4;
                    break;
                default:
                    throw new IllegalArgumentException("Invalid Protobuf wire type: " + wireType);
            }
        }

        private int readLength() {
            long raw = readRawVarint64();
            if (raw < 0 || raw > (limit - pos)) {
                throw new IllegalArgumentException("Invalid Protobuf length-delimited size: " + raw);
            }
            return (int) raw;
        }

        private void ensureRemaining(int needed) {
            if (needed < 0 || (limit - pos) < needed) {
                throw new IllegalArgumentException("Truncated Protobuf payload");
            }
        }
    }
}
