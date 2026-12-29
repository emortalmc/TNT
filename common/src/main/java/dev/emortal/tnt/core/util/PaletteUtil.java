package dev.emortal.tnt.core.util;

/** Packs values into longs like the server does, without any value spanning two longs */
public final class PaletteUtil {
    private static final ThreadLocal<int[]> SECTION_SCRATCH = ThreadLocal.withInitial(() -> new int[16 * 16 * 16]);

    private PaletteUtil() {
    }

    /** One value per block of a section, only valid until the thread asks for it again. Filled with whatever was left */
    public static int[] sectionScratch() {
        return SECTION_SCRATCH.get();
    }

    public static long[] pack(int[] values, int bits) {
        int perLong = 64 / bits;
        long[] packed = new long[packedLength(values.length, bits)];
        int index = 0;
        for (int i = 0; i < packed.length; i++) {
            long value = 0;
            for (int slot = 0; slot < perLong && index < values.length; slot++) value |= (long) values[index++] << slot * bits;
            packed[i] = value;
        }
        return packed;
    }

    public static void unpack(int[] values, long[] packed, int bits) {
        int perLong = 64 / bits;
        long mask = (1L << bits) - 1;
        int index = 0;
        for (long value : packed) {
            for (int slot = 0; slot < perLong && index < values.length; slot++) {
                values[index++] = (int) (value & mask);
                value >>>= bits;
            }
        }
    }

    public static int packedLength(int entries, int bits) {
        int perLong = 64 / bits;
        return (entries + perLong - 1) / perLong;
    }
}
