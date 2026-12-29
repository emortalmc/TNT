package dev.emortal.tnt.core.format;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Growing little endian byte buffer */
public final class ByteWriter {
    private static final VarHandle SHORT = MethodHandles.byteArrayViewVarHandle(short[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle INT = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle LONG = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

    private byte[] bytes;
    private int size;

    public ByteWriter(int capacity) {
        this.bytes = new byte[capacity];
    }

    public void reset() {
        this.size = 0;
    }

    public void truncate(int newSize) {
        this.size = newSize;
    }

    /** Shrinks backing array if it grew excessively large on a previous huge world */
    public void resetAndCap(int maxRetained) {
        this.size = 0;
        if (bytes.length > maxRetained) bytes = new byte[maxRetained];
    }

    public void ensure(int extra) {
        int needed = Math.addExact(size, extra);
        if (needed > bytes.length) bytes = Arrays.copyOf(bytes, Math.max(needed, (int) Math.min(Integer.MAX_VALUE - 8L, bytes.length * 2L)));
    }

    public int size() {
        return size;
    }

    public byte[] rawArray() {
        return bytes;
    }

    public void writeByte(int value) {
        ensure(1);
        bytes[size++] = (byte) value;
    }

    public void writeShort(int value) {
        ensure(2);
        SHORT.set(bytes, size, (short) value);
        size += 2;
    }

    public void writeInt(int value) {
        ensure(4);
        INT.set(bytes, size, value);
        size += 4;
    }

    public void writeLong(long value) {
        ensure(8);
        LONG.set(bytes, size, value);
        size += 8;
    }

    /** Writes a long without bounds check; caller must have called {@link #ensure} */
    public void writeLongUnchecked(long value) {
        LONG.set(bytes, size, value);
        size += 8;
    }

    public void writeLongs(long[] values, int offset, int count) {
        ensure(count * 8);
        byte[] buf = this.bytes;
        int pos = this.size;
        for (int i = 0; i < count; i++) {
            LONG.set(buf, pos, values[offset + i]);
            pos += 8;
        }
        this.size = pos;
    }

    public void writeVarInt(int value) {
        ensure(5);
        while ((value & ~0x7F) != 0) {
            bytes[size++] = (byte) (value | 0x80);
            value >>>= 7;
        }
        bytes[size++] = (byte) value;
    }

    /** Variable length with the sign in the lowest bit, so small negative values stay short */
    public void writeSignedVarInt(int value) {
        writeVarInt(value << 1 ^ value >> 31);
    }

    public void writeBytes(byte[] value) {
        writeBytes(value, 0, value.length);
    }

    public void writeBytes(byte[] value, int offset, int length) {
        ensure(length);
        System.arraycopy(value, offset, bytes, size, length);
        size += length;
    }

    public void writeString(String value) {
        byte[] utf8 = value.getBytes(StandardCharsets.UTF_8);
        writeVarInt(utf8.length);
        writeBytes(utf8);
    }

    public void copyTo(MemorySegment target, long offset) {
        if (size > 0) MemorySegment.copy(bytes, 0, target, ValueLayout.JAVA_BYTE, offset, size);
    }

    public byte[] toByteArray() {
        return Arrays.copyOf(bytes, size);
    }

    public static int varIntSize(int value) {
        return value == 0 ? 1 : (38 - Integer.numberOfLeadingZeros(value)) / 7;
    }
}
