package dev.emortal.tnt.minestom;

import dev.emortal.tnt.core.util.PaletteUtil;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import net.minestom.server.instance.Chunk;
import net.minestom.server.instance.DynamicChunk;
import net.minestom.server.instance.InstanceContainer;
import net.minestom.server.instance.Section;
import net.minestom.server.instance.block.Block;
import net.minestom.server.instance.light.Light;
import net.minestom.server.instance.palette.Palette;
import net.minestom.server.instance.palette.Palettes;
import org.jetbrains.annotations.Nullable;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Fast-path internal operations for Minestom {@link Palette} and {@link DynamicChunk} with safe public API fallbacks.
 * Eliminates redundant array copies and full-section recounts when TNT has already decoded and counted the section.
 */
final class PaletteOps {
    private static final @Nullable Class<?> PALETTE_IMPL_CLASS;
    private static final @Nullable VarHandle PI_BITS;
    private static final @Nullable VarHandle PI_COUNT;
    private static final @Nullable VarHandle PI_VALUES;
    private static final @Nullable VarHandle PI_LIST;
    private static final @Nullable VarHandle PI_MAP;
    private static final @Nullable VarHandle PI_MAX_BITS;
    private static final @Nullable VarHandle PI_DIMENSION;
    private static final boolean FAST_PALETTE;

    private static final @Nullable VarHandle DC_ENTRIES;
    private static final @Nullable VarHandle DC_NEEDS_HM_REFRESH;
    private static final @Nullable MethodHandle IC_CACHE_CHUNK;
    private static final @Nullable MethodHandle CHUNK_ON_LOAD;

    private static final @Nullable Class<?> BLOCK_LIGHT_CLASS;
    private static final @Nullable VarHandle BL_CONTENT;
    private static final @Nullable VarHandle BL_PROP;
    private static final @Nullable VarHandle BL_VALID;
    private static final @Nullable VarHandle BL_SEND;
    private static final @Nullable Class<?> SKY_LIGHT_CLASS;
    private static final @Nullable VarHandle SL_CONTENT;
    private static final @Nullable VarHandle SL_PROP;
    private static final @Nullable VarHandle SL_VALID;
    private static final @Nullable VarHandle SL_SEND;
    private static final boolean FAST_LIGHT;

    static {
        Class<?> implClass = null;
        VarHandle vhBits = null, vhCount = null, vhValues = null, vhList = null, vhMap = null, vhMaxBits = null, vhDim = null;
        try {
            implClass = Class.forName("net.minestom.server.instance.palette.PaletteImpl");
            MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(implClass, MethodHandles.lookup());
            vhBits = lookup.findVarHandle(implClass, "bitsPerEntry", byte.class);
            vhCount = lookup.findVarHandle(implClass, "count", int.class);
            vhValues = lookup.findVarHandle(implClass, "values", long[].class);
            vhList = lookup.findVarHandle(implClass, "paletteToValueList", IntArrayList.class);
            vhMap = lookup.findVarHandle(implClass, "valueToPaletteMap", Int2IntOpenHashMap.class);
            vhMaxBits = lookup.findVarHandle(implClass, "maxBitsPerEntry", byte.class);
            vhDim = lookup.findVarHandle(implClass, "dimension", byte.class);
        } catch (Throwable _) {
            implClass = null;
        }
        PALETTE_IMPL_CLASS = implClass;
        PI_BITS = vhBits;
        PI_COUNT = vhCount;
        PI_VALUES = vhValues;
        PI_LIST = vhList;
        PI_MAP = vhMap;
        PI_MAX_BITS = vhMaxBits;
        PI_DIMENSION = vhDim;
        FAST_PALETTE = implClass != null && vhBits != null && vhCount != null && vhValues != null
                && vhList != null && vhMap != null && vhMaxBits != null && vhDim != null;

        VarHandle dcEntries = null, dcHm = null;
        try {
            MethodHandles.Lookup dcLookup = MethodHandles.privateLookupIn(DynamicChunk.class, MethodHandles.lookup());
            dcEntries = dcLookup.findVarHandle(DynamicChunk.class, "entries", Int2ObjectOpenHashMap.class);
            dcHm = dcLookup.findVarHandle(DynamicChunk.class, "needsCompleteHeightmapRefresh", boolean.class);
        } catch (Throwable _) {
        }
        DC_ENTRIES = dcEntries;
        DC_NEEDS_HM_REFRESH = dcHm;

        MethodHandle cacheChunk = null, onLoad = null;
        try {
            MethodHandles.Lookup icLookup = MethodHandles.privateLookupIn(InstanceContainer.class, MethodHandles.lookup());
            cacheChunk = icLookup.findVirtual(InstanceContainer.class, "cacheChunk", MethodType.methodType(void.class, Chunk.class));
        } catch (Throwable _) {
        }
        try {
            MethodHandles.Lookup chLookup = MethodHandles.privateLookupIn(Chunk.class, MethodHandles.lookup());
            onLoad = chLookup.findVirtual(Chunk.class, "onLoad", MethodType.methodType(void.class));
        } catch (Throwable _) {
        }
        IC_CACHE_CHUNK = cacheChunk;
        CHUNK_ON_LOAD = onLoad;

        Class<?> blCls = null, slCls = null;
        VarHandle blC = null, blP = null, blV = null, blS = null;
        VarHandle slC = null, slP = null, slV = null, slS = null;
        try {
            blCls = Class.forName("net.minestom.server.instance.light.BlockLight");
            MethodHandles.Lookup blL = MethodHandles.privateLookupIn(blCls, MethodHandles.lookup());
            blC = blL.findVarHandle(blCls, "content", byte[].class);
            blP = blL.findVarHandle(blCls, "contentPropagation", byte[].class);
            blV = blL.findVarHandle(blCls, "isValidBorders", boolean.class);
            blS = blL.findVarHandle(blCls, "needsSend", AtomicBoolean.class);

            slCls = Class.forName("net.minestom.server.instance.light.SkyLight");
            MethodHandles.Lookup slL = MethodHandles.privateLookupIn(slCls, MethodHandles.lookup());
            slC = slL.findVarHandle(slCls, "content", byte[].class);
            slP = slL.findVarHandle(slCls, "contentPropagation", byte[].class);
            slV = slL.findVarHandle(slCls, "isValidBorders", boolean.class);
            slS = slL.findVarHandle(slCls, "needsSend", AtomicBoolean.class);
        } catch (Throwable _) {
            blCls = null;
            slCls = null;
        }
        BLOCK_LIGHT_CLASS = blCls;
        BL_CONTENT = blC;
        BL_PROP = blP;
        BL_VALID = blV;
        BL_SEND = blS;
        SKY_LIGHT_CLASS = slCls;
        SL_CONTENT = slC;
        SL_PROP = slP;
        SL_VALID = slV;
        SL_SEND = slS;
        FAST_LIGHT = blCls != null && slCls != null;
    }

    private PaletteOps() {
    }

    /**
     * Loads a decoded palette and packed long array into a Minestom {@link Palette}.
     * When {@code nonAirCount >= 0} and the palette is indirect, skips Minestom's full-section {@code recount()}.
     */
    static void loadPalette(Palette palette, int[] paletteValues, long[] packed, int bits,
                            int nonAirCount, boolean copyArrays) {
        if (FAST_PALETTE && PALETTE_IMPL_CLASS.isInstance(palette)) {
            int maxBits = (byte) PI_MAX_BITS.get(palette);
            if (bits > 0 && bits <= maxBits && paletteValues.length <= (1 << maxBits)) {
                int dim = (byte) PI_DIMENSION.get(palette);
                int expectedLen = Palettes.arrayLength(dim, bits);
                long[] targetValues;
                if (!copyArrays && packed.length == expectedLen) {
                    targetValues = packed;
                } else {
                    targetValues = Arrays.copyOf(packed, expectedLen);
                }
                int[] palArr = copyArrays ? paletteValues.clone() : paletteValues;
                IntArrayList list = IntArrayList.wrap(palArr);
                Int2IntOpenHashMap map = new Int2IntOpenHashMap(palArr.length);
                map.defaultReturnValue(-1);
                for (int i = 0; i < palArr.length; i++) {
                    map.put(palArr[i], i);
                }
                PI_BITS.set(palette, (byte) bits);
                PI_LIST.set(palette, list);
                PI_MAP.set(palette, map);
                PI_VALUES.set(palette, targetValues);
                if (nonAirCount >= 0) {
                    PI_COUNT.set(palette, nonAirCount);
                } else {
                    // For biomes (or unknown non-air count), compute count quickly if 0 is in palette
                    int zeroIdx = map.get(0);
                    int maxSize = dim * dim * dim;
                    if (zeroIdx < 0) {
                        PI_COUNT.set(palette, maxSize);
                    } else {
                        PI_COUNT.set(palette, maxSize - Palettes.countEquals(bits, targetValues, maxSize, zeroIdx));
                    }
                }
                return;
            }
        }
        palette.load(paletteValues, packed);
    }

    /**
     * Returns the backing palette-to-value array for an indirect {@link Palette}, or {@code null} if single/direct.
     * Note: returned {@link IntArrayList} must only be read, never mutated!
     */
    static @Nullable IntArrayList indirectPaletteList(Palette palette) {
        if (FAST_PALETTE && PALETTE_IMPL_CLASS.isInstance(palette)) {
            return (IntArrayList) PI_LIST.get(palette);
        }
        return null;
    }

    /**
     * Extracts raw palette state IDs and unpacked indices from a Minestom {@link Palette} into caller scratch arrays
     * without allocating or invoking per-block lambdas.
     *
     * @return number of palette entries if indirect (palette IDs written to {@code outPalette[0..n-1]} and palette
     * indices written to {@code outIndices[0..entryCount-1]}), {@code 0} if single-value (value stored in
     * {@code outPalette[0]}), or {@code -1} if direct (raw state IDs written directly into {@code outIndices[0..entryCount-1]}).
     */
    static int extractForSave(Palette palette, int[] outPalette, int[] outIndices) {
        int bpe = palette.bitsPerEntry();
        if (bpe == 0) {
            outPalette[0] = palette.singleValue();
            return 0;
        }
        int dim = palette.dimension();
        int entryCount = dim * dim * dim;
        long[] values = palette.indexedValues();
        PaletteUtil.unpack(outIndices, values, bpe);
        IntArrayList list = indirectPaletteList(palette);
        if (list != null) {
            int size = list.size();
            list.getElements(0, outPalette, 0, size);
            return size;
        }
        // Direct palette (bpe > maxBits, e.g., 16) or unknown Palette implementation: values in outIndices are direct IDs
        if (bpe > Palette.BLOCK_PALETTE_MAX_BITS) {
            return -1;
        }
        // Fallback for custom Palette implementations: resolve via paletteIndexToValue
        int maxIdx = 0;
        for (int i = 0; i < entryCount; i++) {
            if (outIndices[i] > maxIdx) maxIdx = outIndices[i];
        }
        int size = maxIdx + 1;
        for (int i = 0; i < size; i++) {
            outPalette[i] = palette.paletteIndexToValue(i);
        }
        return size;
    }

    /**
     * Collects distinct values in a {@link Palette} into {@code collector} without scanning all 4096 blocks when
     * the palette is single or indirect.
     */
    static void collectPaletteValues(Palette palette, MinestomPaletteTable table, int[] scratchIndices) {
        int bpe = palette.bitsPerEntry();
        if (bpe == 0) {
            table.observe(palette.singleValue());
            return;
        }
        IntArrayList list = indirectPaletteList(palette);
        if (list != null) {
            int size = list.size();
            for (int i = 0; i < size; i++) {
                table.observe(list.getInt(i));
            }
            return;
        }
        int dim = palette.dimension();
        int entryCount = dim * dim * dim;
        long[] values = palette.indexedValues();
        PaletteUtil.unpack(scratchIndices, values, bpe);
        if (bpe > Palette.BLOCK_PALETTE_MAX_BITS) {
            for (int i = 0; i < entryCount; i++) {
                table.observe(scratchIndices[i]);
            }
        } else {
            int maxIdx = 0;
            for (int i = 0; i < entryCount; i++) {
                if (scratchIndices[i] > maxIdx) maxIdx = scratchIndices[i];
            }
            for (int i = 0; i <= maxIdx; i++) {
                table.observe(palette.paletteIndexToValue(i));
            }
        }
    }

    /** Returns {@link DynamicChunk#entries} map directly for O(blockEntities) extraction on save, or null if unavailable */
    @SuppressWarnings("unchecked")
    static @Nullable Int2ObjectOpenHashMap<Block> getBlockEntitiesMap(Chunk chunk) {
        if (DC_ENTRIES != null && chunk instanceof DynamicChunk) {
            return (Int2ObjectOpenHashMap<Block>) DC_ENTRIES.get(chunk);
        }
        return null;
    }

    static void setNeedsCompleteHeightmapRefresh(Chunk chunk, boolean needs) {
        if (DC_NEEDS_HM_REFRESH != null && chunk instanceof DynamicChunk) {
            DC_NEEDS_HM_REFRESH.set(chunk, needs);
        }
    }

    static boolean canDirectCacheChunk() {
        return IC_CACHE_CHUNK != null && CHUNK_ON_LOAD != null;
    }

    static void cacheChunk(InstanceContainer instance, Chunk chunk) {
        try {
            IC_CACHE_CHUNK.invokeExact(instance, chunk);
            CHUNK_ON_LOAD.invokeExact(chunk);
        } catch (Throwable e) {
            throw new RuntimeException("Failed to cache chunk into InstanceContainer", e);
        }
    }

    /** Sets block light array directly without LightCompute.lazyArray's redundant Arrays.equals + clone when owned */
    static void setBlockLight(Section section, byte[] light, boolean copy) {
        if (FAST_LIGHT) {
            Light bl = section.blockLight();
            if (BLOCK_LIGHT_CLASS.isInstance(bl)) {
                byte[] arr = (copy && light.length > 0) ? light.clone() : light;
                BL_CONTENT.set(bl, arr);
                BL_PROP.set(bl, arr);
                BL_VALID.set(bl, true);
                ((AtomicBoolean) BL_SEND.get(bl)).set(true);
                return;
            }
        }
        section.setBlockLight(light);
    }

    /** Sets sky light array directly without LightCompute.lazyArray's redundant Arrays.equals + clone when owned */
    static void setSkyLight(Section section, byte[] light, boolean copy) {
        if (FAST_LIGHT) {
            Light sl = section.skyLight();
            if (SKY_LIGHT_CLASS.isInstance(sl)) {
                byte[] arr = (copy && light.length > 0) ? light.clone() : light;
                SL_CONTENT.set(sl, arr);
                SL_PROP.set(sl, arr);
                SL_VALID.set(sl, true);
                ((AtomicBoolean) SL_SEND.get(sl)).set(true);
                return;
            }
        }
        section.setSkyLight(light);
    }
}
