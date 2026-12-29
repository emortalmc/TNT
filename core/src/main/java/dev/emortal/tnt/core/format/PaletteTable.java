package dev.emortal.tnt.core.format;

import net.minecraft.util.BitStorage;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.GlobalPalette;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.jetbrains.annotations.Nullable;

import java.util.*;
import java.util.function.Function;
import java.util.function.ToIntFunction;

/**
 * Every block state or biome of a world, the ones used by the most sections first. Sections refer to them by their
 * position, so common ones take up a single byte.
 * <p>
 * Values are only added while no group is being encoded that could use them, so reading needs no synchronization.
 */
final class PaletteTable<T> {
    private final Function<T, String> toString;
    private final @Nullable ToIntFunction<T> registryIdFn;
    private volatile Map<T, Integer> ids = new HashMap<>();
    /** Fast O(1) lookup by Minecraft registry ID (e.g. Block.getId) for blocks; values stored as id + 1 (0 = missing) */
    private volatile int @Nullable [] fastIds;
    private final List<T> values = new ArrayList<>();
    /** A value may only be left over in the palette of a section, without any block using it */
    private final BitSet used = new BitSet();

    PaletteTable(Function<T, String> toString, List<T> first) {
        this(toString, first, null, 0);
    }

    PaletteTable(Function<T, String> toString, List<T> first, @Nullable ToIntFunction<T> registryIdFn, int registrySize) {
        this.toString = toString;
        this.registryIdFn = registryIdFn;
        if (registryIdFn != null && registrySize > 0) {
            this.fastIds = new int[registrySize];
        }
        for (T value : first) {
            int tableId = values.size();
            ids.put(value, tableId);
            if (fastIds != null && registryIdFn != null) {
                int rid = registryIdFn.applyAsInt(value);
                if (rid >= 0 && rid < fastIds.length) fastIds[rid] = tableId + 1;
            }
            values.add(value);
        }
    }

    /** Seeds existing entries from a loaded world so incremental saves preserve global table IDs */
    void seedExisting(T[] existingValues) {
        if (existingValues.length <= values.size()) return;
        Map<T, Integer> extended = new HashMap<>(Math.max(ids.size(), existingValues.length) * 2);
        int[] fast = fastIds != null ? fastIds.clone() : null;
        values.clear();
        for (int i = 0; i < existingValues.length; i++) {
            T v = existingValues[i];
            values.add(v);
            extended.put(v, i);
            if (fast != null && registryIdFn != null) {
                int rid = registryIdFn.applyAsInt(v);
                if (rid >= 0 && rid < fast.length) fast[rid] = i + 1;
            }
        }
        if (fast != null) this.fastIds = fast;
        this.ids = extended;
    }

    void markAllUsedUpTo(int count) {
        synchronized (used) {
            used.set(0, count);
        }
    }

    /** Adds the values that are not known yet */
    void add(Iterable<PalettedContainer.Data<T>> sections) {
        Map<T, Integer> missing = new HashMap<>();
        Map<T, Integer> ids = this.ids;
        int[] fast = this.fastIds;
        ToIntFunction<T> ridFn = this.registryIdFn;

        for (PalettedContainer.Data<T> section : sections) {
            Palette<T> palette = section.palette();
            if (palette instanceof GlobalPalette) {
                Set<T> distinct = new HashSet<>();
                BitStorage storage = section.storage();
                for (int i = 0; i < storage.getSize(); i++) distinct.add(palette.valueFor(storage.get(i)));
                for (T value : distinct) {
                    if (!contains(value, ids, fast, ridFn)) missing.merge(value, 1, Integer::sum);
                }
                continue;
            }
            for (int i = 0; i < palette.getSize(); i++) {
                T value;
                try {
                    value = palette.valueFor(i);
                } catch (RuntimeException e) {
                    // The section may still be changing. Whatever is missed is added with the copy that is saved
                    break;
                }
                if (value != null && !contains(value, ids, fast, ridFn)) missing.merge(value, 1, Integer::sum);
            }
        }
        if (missing.isEmpty()) return;
        List<Map.Entry<T, Integer>> sorted = new ArrayList<>(missing.entrySet());
        // Pre-compute string keys once instead of repeatedly inside Comparator
        Map<T, String> names = new HashMap<>(sorted.size() * 2);
        for (Map.Entry<T, Integer> e : sorted) names.put(e.getKey(), toString.apply(e.getKey()));
        sorted.sort(Comparator.<Map.Entry<T, Integer>>comparingInt(entry -> -entry.getValue()).thenComparing(entry -> names.get(entry.getKey())));

        Map<T, Integer> extended = new HashMap<>(Math.max(ids.size() + sorted.size(), 16) * 2);
        extended.putAll(ids);
        int[] newFast = fast != null ? fast.clone() : null;
        for (Map.Entry<T, Integer> entry : sorted) {
            int tableId = values.size();
            T key = entry.getKey();
            extended.put(key, tableId);
            if (newFast != null && ridFn != null) {
                int rid = ridFn.applyAsInt(key);
                if (rid >= 0) {
                    if (rid >= newFast.length) newFast = Arrays.copyOf(newFast, rid + 1);
                    newFast[rid] = tableId + 1;
                }
            }
            values.add(key);
        }
        if (values.size() > 1 << 16) throw new IllegalStateException("The world has too many different blocks or biomes");
        if (newFast != null) this.fastIds = newFast;
        this.ids = extended;
    }

    private boolean contains(T value, Map<T, Integer> ids, int @Nullable [] fast, @Nullable ToIntFunction<T> ridFn) {
        if (fast != null && ridFn != null) {
            int rid = ridFn.applyAsInt(value);
            if (rid >= 0 && rid < fast.length) return fast[rid] != 0;
        }
        return ids.containsKey(value);
    }

    int id(T value) {
        int[] fast = this.fastIds;
        if (fast != null && registryIdFn != null) {
            int rid = registryIdFn.applyAsInt(value);
            if (rid >= 0 && rid < fast.length) {
                int cached = fast[rid];
                if (cached != 0) return cached - 1;
            }
        }
        Integer id = ids.get(value);
        if (id == null) throw new IllegalStateException("Unknown palette entry " + value);
        return id;
    }

    void mergeUsed(BitSet localUsed) {
        synchronized (used) {
            used.or(localUsed);
        }
    }

    /** Sorted names + table ids */
    void write(ByteWriter writer) {
        Map<String, Integer> sorted = new TreeMap<>();
        for (int id = used.nextSetBit(0); id >= 0; id = used.nextSetBit(id + 1)) sorted.put(toString.apply(values.get(id)), id);
        writer.writeVarInt(values.size());
        writer.writeVarInt(sorted.size());
        for (String name : sorted.keySet()) writer.writeString(name);
        for (int id : sorted.values()) writer.writeShort(id);
    }

    /** Writes registry hash + numeric registry IDs + fallback sorted names so matching servers skip string parsing */
    void writeWithNumericIds(ByteWriter writer, long registryHash) {
        Map<String, Integer> sorted = new TreeMap<>();
        for (int id = used.nextSetBit(0); id >= 0; id = used.nextSetBit(id + 1)) sorted.put(toString.apply(values.get(id)), id);
        writer.writeLong(registryHash);
        writer.writeVarInt(values.size());
        writer.writeVarInt(sorted.size());
        int[] tableIds = new int[sorted.size()];
        int k = 0;
        for (int id : sorted.values()) tableIds[k++] = id;
        for (int id : tableIds) writer.writeVarInt(registryIdFn.applyAsInt(values.get(id)));
        for (int id : tableIds) writer.writeShort(id);
        // Fallback strings prefixed by total byte length so matching servers skip decoding UTF-8 completely
        ByteWriter strBuf = new ByteWriter(sorted.size() * 24);
        for (String name : sorted.keySet()) strBuf.writeString(name);
        writer.writeVarInt(strBuf.size());
        writer.writeBytes(strBuf.rawArray(), 0, strBuf.size());
    }

    static PaletteTable<BlockState> forBlocks(Function<BlockState, String> toString, List<BlockState> first) {
        return new PaletteTable<>(toString, first, Block::getId, Block.BLOCK_STATE_REGISTRY.size());
    }
}
