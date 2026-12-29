package dev.emortal.tnt.core.util;

import ca.spottedleaf.moonrise.patches.starlight.light.SWMRNibbleArray;
import org.jetbrains.annotations.Nullable;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

public final class LightUtil {
    public static final int LIGHT_LENGTH = LightArrays.LIGHT_LENGTH;
    /** Stands for a section without any light. Compared by identity */
    public static final byte[] DARK = LightArrays.DARK;
    /** Stands for a section that is completely lit. Compared by identity */
    public static final byte[] FULL = LightArrays.FULL;

    private static final VarHandle LONG_VIEW = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.nativeOrder());
    private static final @Nullable VarHandle STATE_UPDATING = findNibbleField("stateUpdating", int.class);
    private static final @Nullable VarHandle STATE_VISIBLE = findNibbleField("stateVisible", int.class);
    private static final @Nullable VarHandle STORAGE_UPDATING = findNibbleField("storageUpdating", byte[].class);
    private static final @Nullable VarHandle STORAGE_VISIBLE = findNibbleField("storageVisible", byte[].class);
    private static final boolean CAN_REUSE_NIBBLES = STATE_UPDATING != null && STATE_VISIBLE != null && STORAGE_UPDATING != null && STORAGE_VISIBLE != null;
    private static final MethodHandle GET_SAVE_STATE = findGetSaveState();

    public static byte[] borrowLightBuffer() {
        return LightArrays.borrowLightBuffer();
    }

    public static void releaseLightBuffers(byte @Nullable [][] light) {
        LightArrays.releaseLightBuffers(light);
    }

    private LightUtil() {
    }

    private static MethodHandle findGetSaveState() {
        MethodHandles.Lookup lookup = MethodHandles.publicLookup();
        try {
            // Paper 26.3+ added getSaveState(boolean copy)
            MethodHandle mh = lookup.findVirtual(SWMRNibbleArray.class, "getSaveState",
                    MethodType.methodType(SWMRNibbleArray.SaveState.class, boolean.class));
            return MethodHandles.insertArguments(mh, 1, false);
        } catch (NoSuchMethodException _) {
            try {
                // Paper 1.21.11 .. 26.2 has no-arg getSaveState()
                return lookup.findVirtual(SWMRNibbleArray.class, "getSaveState",
                        MethodType.methodType(SWMRNibbleArray.SaveState.class));
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
        } catch (IllegalAccessException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static @Nullable VarHandle findNibbleField(String name, Class<?> type) {
        try {
            return MethodHandles.privateLookupIn(SWMRNibbleArray.class, MethodHandles.lookup()).findVarHandle(SWMRNibbleArray.class, name, type);
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    /** @param light null if there is no light for the section, which is not the same as it being dark */
    public static SWMRNibbleArray createNibble(byte @Nullable [] light, boolean copy) {
        return createNibble(light, copy, false);
    }

    public static SWMRNibbleArray createNibble(byte @Nullable [] light, boolean copy, boolean readOnlySharedLight) {
        if (light == null) return new SWMRNibbleArray(null, true);
        if (light == DARK) return new SWMRNibbleArray();
        // The light engine writes into the array it is given unless explicitly marked read-only
        boolean mustClone = !readOnlySharedLight && (copy || light == FULL);
        return new SWMRNibbleArray(mustClone ? light.clone() : light);
    }

    /**
     * Reuses the pre-allocated {@link SWMRNibbleArray} instances created by {@code ChunkAccess.<init>}
     * (which start in {@code INIT_STATE_UNINIT} = {@link #DARK}) instead of allocating 52 new objects per chunk.
     */
    public static void applyToNibbles(SWMRNibbleArray[] nibbles, byte @Nullable [][] light, boolean copy) {
        applyToNibbles(nibbles, light, copy, false);
    }

    public static void applyToNibbles(SWMRNibbleArray[] nibbles, byte @Nullable [][] light, boolean copy, boolean readOnlySharedLight) {
        if (!CAN_REUSE_NIBBLES) {
            for (int i = 0; i < nibbles.length; i++) {
                if (light[i] != null) nibbles[i] = createNibble(light[i], copy, readOnlySharedLight);
            }
            return;
        }
        for (int i = 0; i < nibbles.length; i++) {
            byte[] data = light[i];
            if (data == null) continue; // ChunkAccess.<init> initializes every nibble to INIT_STATE_NULL (missing)
            SWMRNibbleArray nibble = nibbles[i];
            if (data == DARK) {
                STATE_UPDATING.set(nibble, 1); // INIT_STATE_UNINIT (all zero / dark)
                STATE_VISIBLE.set(nibble, 1);
                continue;
            }
            byte[] owned = (!readOnlySharedLight && (copy || data == FULL)) ? data.clone() : data;
            STORAGE_UPDATING.set(nibble, owned);
            STORAGE_VISIBLE.set(nibble, owned);
            STATE_UPDATING.set(nibble, 2); // INIT_STATE_INIT
            STATE_VISIBLE.set(nibble, 2);
        }
    }

    /** Sets a pre-allocated nibble slot to INIT_STATE_NULL (missing light) without allocating */
    public static void setNull(SWMRNibbleArray nibble) {
        if (CAN_REUSE_NIBBLES) {
            STORAGE_UPDATING.set(nibble, null);
            STORAGE_VISIBLE.set(nibble, null);
            STATE_UPDATING.set(nibble, 0); // INIT_STATE_NULL
            STATE_VISIBLE.set(nibble, 0);
        } else {
            nibble.setNull();
            nibble.updateVisible();
        }
    }

    public static byte @Nullable [][] snapshot(SWMRNibbleArray[] nibbles) {
        byte[][] light = new byte[nibbles.length][];
        for (int i = 0; i < nibbles.length; i++) {
            SWMRNibbleArray nibble = nibbles[i];
            if (nibble == null) continue;
            SWMRNibbleArray.SaveState state;
            try {
                state = (SWMRNibbleArray.SaveState) GET_SAVE_STATE.invokeExact(nibble);
            } catch (Throwable e) {
                throw new RuntimeException(e);
            }
            if (state == null) continue;
            byte[] data = state.data;
            if (data == null) {
                light[i] = DARK;
                continue;
            }
            // Single-pass long-stride check: detect all-0 (DARK) and all-0xFF (FULL) without cloning 2048 bytes!
            long or = 0L;
            long and = -1L;
            for (int off = 0; off < LIGHT_LENGTH; off += 8) {
                long v = (long) LONG_VIEW.get(data, off);
                or |= v;
                and &= v;
            }
            if (or == 0L) light[i] = DARK;
            else if (and == -1L) light[i] = FULL;
            else {
                byte[] pooled = borrowLightBuffer();
                System.arraycopy(data, 0, pooled, 0, LIGHT_LENGTH);
                light[i] = pooled;
            }
        }
        return light;
    }

    /** Returns the single constant nibble value 0..15 if every nibble in the 2048-byte array is equal, else -1 */
    public static int constantNibble(byte[] data) {
        return LightArrays.constantNibble(data);
    }
}
