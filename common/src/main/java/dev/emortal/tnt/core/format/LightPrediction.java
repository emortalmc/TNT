package dev.emortal.tnt.core.format;

import org.jetbrains.annotations.Nullable;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;

/**
 * Spatial prediction for block light. Predicts each block from {@code max(y-1, z-1) - 1} in the same section,
 * processing 16 nibbles (one X-row) per 64-bit SWAR operation.
 */
public final class LightPrediction {
    public static final int ROWS = 16 * 16;
    private static final long TOP_BITS = 0x8888888888888888L;
    private static final long OTHER_BITS = ~TOP_BITS;
    private static final ValueLayout.OfLong ROW = ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle LONG_VIEW = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

    private LightPrediction() {
    }

    public static void encode(byte[] light, long[] rows, ByteWriter out) {
        MemorySegment.copy(MemorySegment.ofArray(light), ROW, 0, rows, 0, ROWS);
        out.ensure(ROWS * 8);
        long behind = 0;
        for (int row = 0; row < ROWS; row++) {
            if ((row & 15) == 0) behind = 0;
            long below = row >= 16 ? rows[row - 16] : 0L;
            long value = rows[row];
            out.writeLongUnchecked(subtract(value, predict(below, behind)));
            behind = value;
        }
    }

    public static void decode(MemorySegment source, long offset, long[] rows, byte[] light) {
        MemorySegment.copy(source, ROW, offset, rows, 0, ROWS);
        long behind = 0;
        for (int row = 0; row < 16; row++) {
            behind = add(rows[row], predict(0, behind));
            rows[row] = behind;
            LONG_VIEW.set(light, row << 3, behind);
        }
        for (int layer = 16; layer < ROWS; layer += 16) {
            behind = 0;
            for (int row = layer; row < layer + 16; row++) {
                behind = add(rows[row], predict(rows[row - 16], behind));
                rows[row] = behind;
                LONG_VIEW.set(light, row << 3, behind);
            }
        }
    }

    // Per-Y-layer skip codes (2 bits per layer, 16 layers = 32-bit int header)
    public static final int LAYER_ALL_0 = 0;
    public static final int LAYER_ALL_15 = 1;
    public static final int LAYER_SAME_ADJ = 2;
    public static final int LAYER_PRESENT = 3;

    /**
     * Encodes sky light top-down (y = 15..0) with per-Y-layer skip and vertical y+1 SWAR subtraction.
     * {@code aboveBottomLayer} is the 16-long y=0 layer from the section directly above (or null if none).
     */
    public static void encodeSkyLayered(byte[] light, long[] rows, long @Nullable [] aboveBottomLayer, ByteWriter meta, ByteWriter out) {
        MemorySegment.copy(MemorySegment.ofArray(light), ROW, 0, rows, 0, ROWS);
        int header = 0;
        long[] prev = aboveBottomLayer; // 16-long slice of y+1 layer
        int prevOff = 0;
        for (int y = 15; y >= 0; y--) {
            int base = y << 4;
            long or = 0L, and = -1L;
            boolean sameAsPrev = prev != null;
            for (int r = 0; r < 16; r++) {
                long v = rows[base + r];
                or |= v;
                and &= v;
                if (sameAsPrev && v != prev[prevOff + r]) sameAsPrev = false;
            }
            int code;
            if (or == 0L) {
                code = LAYER_ALL_0;
            } else if (and == -1L) {
                code = LAYER_ALL_15;
            } else if (sameAsPrev) {
                code = LAYER_SAME_ADJ;
            } else {
                code = LAYER_PRESENT;
                out.ensure(128);
                if (prev != null) {
                    for (int r = 0; r < 16; r++) out.writeLongUnchecked(subtract(rows[base + r], prev[prevOff + r]));
                } else {
                    for (int r = 0; r < 16; r++) out.writeLongUnchecked(rows[base + r]);
                }
            }
            header |= code << (y * 2);
            prev = rows;
            prevOff = base;
        }
        meta.writeInt(header);
    }

    /** Decodes sky light encoded by {@link #encodeSkyLayered} */
    public static long decodeSkyLayered(MemorySegment source, long offset, long limit, ByteReader meta,
                                 long[] rows, long @Nullable [] aboveBottomLayer, byte[] light) {
        int header = meta.readInt();
        long[] prev = aboveBottomLayer;
        int prevOff = 0;
        long pos = offset;
        for (int y = 15; y >= 0; y--) {
            int base = y << 4;
            int code = (header >>> (y * 2)) & 3;
            switch (code) {
                case LAYER_ALL_0 -> {
                    for (int r = 0; r < 16; r++) {
                        rows[base + r] = 0L;
                        LONG_VIEW.set(light, (base + r) << 3, 0L);
                    }
                }
                case LAYER_ALL_15 -> {
                    for (int r = 0; r < 16; r++) {
                        rows[base + r] = -1L;
                        LONG_VIEW.set(light, (base + r) << 3, -1L);
                    }
                }
                case LAYER_SAME_ADJ -> {
                    if (prev == null) throw new CorruptWorldException("Invalid sky light layer reference");
                    for (int r = 0; r < 16; r++) {
                        long v = prev[prevOff + r];
                        rows[base + r] = v;
                        LONG_VIEW.set(light, (base + r) << 3, v);
                    }
                }
                case LAYER_PRESENT -> {
                    if (pos + 128 > limit) throw new CorruptWorldException("Unexpected end of sky light");
                    MemorySegment.copy(source, ROW, pos, rows, base, 16);
                    pos += 128;
                    if (prev != null) {
                        for (int r = 0; r < 16; r++) {
                            long v = add(rows[base + r], prev[prevOff + r]);
                            rows[base + r] = v;
                            LONG_VIEW.set(light, (base + r) << 3, v);
                        }
                    } else {
                        for (int r = 0; r < 16; r++) {
                            LONG_VIEW.set(light, (base + r) << 3, rows[base + r]);
                        }
                    }
                }
            }
            prev = rows;
            prevOff = base;
        }
        return pos;
    }

    /**
     * Encodes block light bottom-up (y = 0..15) with per-Y-layer skip and cross-section carry from y=15 below.
     */
    public static void encodeBlockLayered(byte[] light, long[] rows, long @Nullable [] belowTopLayer, ByteWriter meta, ByteWriter out) {
        MemorySegment.copy(MemorySegment.ofArray(light), ROW, 0, rows, 0, ROWS);
        int header = 0;
        long[] prev = belowTopLayer;
        int prevOff = 0;
        for (int y = 0; y < 16; y++) {
            int base = y << 4;
            long or = 0L, and = -1L;
            boolean sameAsPrev = prev != null;
            for (int r = 0; r < 16; r++) {
                long v = rows[base + r];
                or |= v;
                and &= v;
                if (sameAsPrev && v != prev[prevOff + r]) sameAsPrev = false;
            }
            int code;
            if (or == 0L) {
                code = LAYER_ALL_0;
            } else if (and == -1L) {
                code = LAYER_ALL_15;
            } else if (sameAsPrev) {
                code = LAYER_SAME_ADJ;
            } else {
                code = LAYER_PRESENT;
                out.ensure(128);
                long behind = 0L;
                for (int r = 0; r < 16; r++) {
                    long below = prev != null ? prev[prevOff + r] : 0L;
                    long val = rows[base + r];
                    out.writeLongUnchecked(subtract(val, predict(below, behind)));
                    behind = val;
                }
            }
            header |= code << (y * 2);
            prev = rows;
            prevOff = base;
        }
        meta.writeInt(header);
    }

    /** Decodes block light encoded by {@link #encodeBlockLayered} */
    public static long decodeBlockLayered(MemorySegment source, long offset, long limit, ByteReader meta,
                                   long[] rows, long @Nullable [] belowTopLayer, byte[] light) {
        int header = meta.readInt();
        long[] prev = belowTopLayer;
        int prevOff = 0;
        long pos = offset;
        for (int y = 0; y < 16; y++) {
            int base = y << 4;
            int code = (header >>> (y * 2)) & 3;
            switch (code) {
                case LAYER_ALL_0 -> {
                    for (int r = 0; r < 16; r++) {
                        rows[base + r] = 0L;
                        LONG_VIEW.set(light, (base + r) << 3, 0L);
                    }
                }
                case LAYER_ALL_15 -> {
                    for (int r = 0; r < 16; r++) {
                        rows[base + r] = -1L;
                        LONG_VIEW.set(light, (base + r) << 3, -1L);
                    }
                }
                case LAYER_SAME_ADJ -> {
                    if (prev == null) throw new CorruptWorldException("Invalid block light layer reference");
                    for (int r = 0; r < 16; r++) {
                        long v = prev[prevOff + r];
                        rows[base + r] = v;
                        LONG_VIEW.set(light, (base + r) << 3, v);
                    }
                }
                case LAYER_PRESENT -> {
                    if (pos + 128 > limit) throw new CorruptWorldException("Unexpected end of block light");
                    MemorySegment.copy(source, ROW, pos, rows, base, 16);
                    pos += 128;
                    long behind = 0L;
                    for (int r = 0; r < 16; r++) {
                        long below = prev != null ? prev[prevOff + r] : 0L;
                        behind = add(rows[base + r], predict(below, behind));
                        rows[base + r] = behind;
                        LONG_VIEW.set(light, (base + r) << 3, behind);
                    }
                }
            }
            prev = rows;
            prevOff = base;
        }
        return pos;
    }

    /** Extracts a 16-long Y-layer (y=0 or y=15) from a 2048-byte light array into {@code dst} */
    public static void extractLayer(byte[] light, int y, long[] dst) {
        int base = y << 4;
        for (int r = 0; r < 16; r++) dst[r] = (long) LONG_VIEW.get(light, (base + r) << 3);
    }

    private static long predict(long below, long behind) {
        long brightest = max(below, behind);
        // Minus one where it isn't 0 already
        return brightest - ((((brightest & OTHER_BITS) + OTHER_BITS | brightest) & TOP_BITS) >>> 3);
    }

    private static long max(long a, long b) {
        long difference = (a | TOP_BITS) - (b & OTHER_BITS);
        long notLess = (a & ~b | ~(a ^ b) & difference) & TOP_BITS;
        return b ^ (a ^ b) & (notLess >>> 3) * 15;
    }

    private static long add(long a, long b) {
        return (a & OTHER_BITS) + (b & OTHER_BITS) ^ (a ^ b) & TOP_BITS;
    }

    private static long subtract(long a, long b) {
        return (a | TOP_BITS) - (b & OTHER_BITS) ^ (a ^ ~b) & TOP_BITS;
    }
}
