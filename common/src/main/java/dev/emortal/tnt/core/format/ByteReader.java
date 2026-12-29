package dev.emortal.tnt.core.format;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Bounds checked little endian reader over a part of an array */
public final class ByteReader {
    private static final VarHandle SHORT = MethodHandles.byteArrayViewVarHandle(short[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle INT = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle LONG = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

    private final byte[] bytes;
    private int position;
    private final int end;

    public ByteReader(byte[] bytes, int position, int length) {
        this.bytes = bytes;
        this.position = position;
        this.end = position + length;
    }

    public ByteReader(byte[] bytes) {
        this(bytes, 0, bytes.length);
    }

    public int remaining() {
        return end - position;
    }

    public int position() {
        return position;
    }

    public void skip(int length) {
        advance(length);
    }

    public byte[] rawArray() {
        return bytes;
    }

    public int end() {
        return end;
    }

    private int advance(int length) {
        int start = position;
        if (length < 0 || length > end - start) throw new CorruptWorldException("Unexpected end of data");
        position = start + length;
        return start;
    }

    public byte readByte() {
        return bytes[advance(1)];
    }

    public short readShort() {
        return (short) SHORT.get(bytes, advance(2));
    }

    public int readInt() {
        return (int) INT.get(bytes, advance(4));
    }

    public long readLong() {
        return (long) LONG.get(bytes, advance(8));
    }

    public int readVarInt() {
        int at = position;
        if (at < end) {
            byte first = bytes[at];
            if (first >= 0) {
                position = at + 1;
                return first;
            }
        }
        return readLongVarInt();
    }

    private int readLongVarInt() {
        int result = 0;
        for (int shift = 0; shift < 35; shift += 7) {
            byte next = readByte();
            result |= (next & 0x7F) << shift;
            if (next >= 0) return result;
        }
        throw new CorruptWorldException("Variable length integer is too long");
    }

    public int readSignedVarInt() {
        int value = readVarInt();
        return value >>> 1 ^ -(value & 1);
    }

    /** Reads an amount of things that take up at least minBytes each, so a corrupt amount can't allocate a huge array */
    public int readCount(int minBytes) {
        int count = readVarInt();
        if (count < 0 || (long) count * minBytes > remaining()) throw new CorruptWorldException("Invalid count " + count);
        return count;
    }

    public byte[] readBytes(int length) {
        int start = advance(length);
        return Arrays.copyOfRange(bytes, start, start + length);
    }

    public String readString() {
        int length = readCount(1);
        int start = advance(length);
        return new String(bytes, start, length, StandardCharsets.UTF_8);
    }
}
