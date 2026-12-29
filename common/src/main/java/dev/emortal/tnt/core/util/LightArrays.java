package dev.emortal.tnt.core.util;

import org.jetbrains.annotations.Nullable;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/** Pure-Java helpers for 2048-byte nibble light arrays, shared across Paper and Minestom. */
public final class LightArrays {
    public static final int LIGHT_LENGTH = 2048;
    /** Stands for a section without any light. Compared by identity */
    public static final byte[] DARK = new byte[0];
    /** Stands for a section that is completely lit. Compared by identity */
    public static final byte[] FULL = new byte[LIGHT_LENGTH];

    private static final VarHandle LONG_VIEW = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.nativeOrder());
    private static final int MAX_POOLED_LIGHT_ARRAYS = 2048; // up to 4 MiB pooled across concurrent saves
    private static final ConcurrentLinkedQueue<byte[]> LIGHT_BUFFER_POOL = new ConcurrentLinkedQueue<>();
    private static final AtomicInteger LIGHT_POOL_SIZE = new AtomicInteger();

    static {
        Arrays.fill(FULL, (byte) -1);
    }

    private LightArrays() {
    }

    public static byte[] borrowLightBuffer() {
        byte[] buf = LIGHT_BUFFER_POOL.poll();
        if (buf != null) {
            LIGHT_POOL_SIZE.decrementAndGet();
            return buf;
        }
        return new byte[LIGHT_LENGTH];
    }

    public static void releaseLightBuffers(byte @Nullable [][] light) {
        if (light == null) return;
        for (byte[] arr : light) {
            if (arr != null && arr != DARK && arr != FULL && arr.length == LIGHT_LENGTH) {
                if (LIGHT_POOL_SIZE.get() < MAX_POOLED_LIGHT_ARRAYS) {
                    LIGHT_POOL_SIZE.incrementAndGet();
                    LIGHT_BUFFER_POOL.offer(arr);
                }
            }
        }
    }

    /** Classifies a 2048-byte light array into {@link #DARK}, {@link #FULL}, or a pooled copy */
    public static byte[] classifyAndCopy(byte @Nullable [] data) {
        if (data == null || data.length == 0) return DARK;
        if (data == FULL) return FULL;
        long or = 0L;
        long and = -1L;
        for (int off = 0; off < LIGHT_LENGTH; off += 8) {
            long v = (long) LONG_VIEW.get(data, off);
            or |= v;
            and &= v;
        }
        if (or == 0L) return DARK;
        if (and == -1L) return FULL;
        byte[] pooled = borrowLightBuffer();
        System.arraycopy(data, 0, pooled, 0, LIGHT_LENGTH);
        return pooled;
    }

    /** Returns the single constant nibble value 0..15 if every nibble in the 2048-byte array is equal, else -1 */
    public static int constantNibble(byte[] data) {
        byte first = data[0];
        int lo = first & 0xF;
        if (lo != ((first >>> 4) & 0xF)) return -1;
        long expected = (first & 0xFFL) * 0x0101010101010101L;
        for (int off = 0; off < LIGHT_LENGTH; off += 8) {
            if ((long) LONG_VIEW.get(data, off) != expected) return -1;
        }
        return lo;
    }
}
