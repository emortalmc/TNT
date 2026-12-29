package dev.emortal.tnt.minestom;

import dev.emortal.tnt.core.format.ByteWriter;
import it.unimi.dsi.fastutil.ints.Int2IntMap;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;

import java.util.*;
import java.util.function.IntFunction;

/**
 * Primitive int-keyed global palette table for Minestom block state IDs and biome IDs.
 * Uses a flat {@code int[]} lookup indexed directly by registry ID (zero boxing, O(1) lookup on hot encode loops).
 */
final class MinestomPaletteTable {
    private final IntFunction<String> toString;
    /** Maps registryId -> tableId + 1 (0 = missing) */
    private volatile int[] fastIds;
    /** Maps tableId -> registryId */
    private final IntArrayList values = new IntArrayList();
    private final BitSet used = new BitSet();
    /** Temporary frequency counts collected between {@link #observe} and {@link #commitObserved} */
    private final Int2IntOpenHashMap pendingCounts = new Int2IntOpenHashMap();

    MinestomPaletteTable(IntFunction<String> toString, int defaultRegistryId, int initialRegistrySize) {
        this.toString = toString;
        this.fastIds = new int[Math.max(initialRegistrySize, defaultRegistryId + 1)];
        this.values.add(defaultRegistryId);
        this.fastIds[defaultRegistryId] = 1; // tableId 0 -> stored as 1
    }

    /** Seeds existing entries from a loaded world so incremental saves preserve global table IDs */
    void seedExisting(int[] existingRegistryIds) {
        if (existingRegistryIds.length <= values.size()) return;
        int maxRegId = fastIds.length - 1;
        for (int regId : existingRegistryIds) {
            if (regId > maxRegId) maxRegId = regId;
        }
        int[] nextFast = new int[maxRegId + 1];
        values.clear();
        for (int i = 0; i < existingRegistryIds.length; i++) {
            int regId = existingRegistryIds[i];
            values.add(regId);
            if (regId >= 0) nextFast[regId] = i + 1;
        }
        this.fastIds = nextFast;
    }

    void markAllUsedUpTo(int count) {
        synchronized (used) {
            used.set(0, count);
        }
    }

    /** Observes a registry ID during pre-scan (single-threaded before commit) */
    void observe(int registryId) {
        int[] fast = this.fastIds;
        if (registryId >= 0 && registryId < fast.length && fast[registryId] != 0) return;
        pendingCounts.addTo(registryId, 1);
    }

    /** Commits all observed registry IDs, ordered by descending frequency then lexicographical name */
    void commitObserved() {
        if (pendingCounts.isEmpty()) return;
        int n = pendingCounts.size();
        int[] regIds = new int[n];
        int[] freqs = new int[n];
        String[] names = new String[n];
        int idx = 0;
        for (Int2IntMap.Entry e : pendingCounts.int2IntEntrySet()) {
            regIds[idx] = e.getIntKey();
            freqs[idx] = e.getIntValue();
            names[idx] = toString.apply(regIds[idx]);
            idx++;
        }
        pendingCounts.clear();

        Integer[] order = new Integer[n];
        for (int i = 0; i < n; i++) order[i] = i;
        Arrays.sort(order, (a, b) -> {
            int cmp = Integer.compare(freqs[b], freqs[a]);
            return cmp != 0 ? cmp : names[a].compareTo(names[b]);
        });

        int maxReg = fastIds.length - 1;
        for (int regId : regIds) if (regId > maxReg) maxReg = regId;
        int[] nextFast = maxReg >= fastIds.length ? Arrays.copyOf(fastIds, maxReg + 1) : fastIds.clone();

        for (int pos : order) {
            int regId = regIds[pos];
            if (regId >= 0 && nextFast[regId] != 0) continue;
            int tableId = values.size();
            values.add(regId);
            if (regId >= 0) nextFast[regId] = tableId + 1;
        }
        if (values.size() > (1 << 16)) {
            throw new IllegalStateException("The world has too many different blocks or biomes: " + values.size());
        }
        this.fastIds = nextFast;
    }

    int id(int registryId) {
        int[] fast = this.fastIds;
        if (registryId >= 0 && registryId < fast.length) {
            int cached = fast[registryId];
            if (cached != 0) return cached - 1;
        }
        throw new IllegalStateException("Unknown palette registry id " + registryId);
    }

    void mergeUsed(BitSet localUsed) {
        synchronized (used) {
            used.or(localUsed);
        }
    }

    /** Sorted names + table IDs (used for biomes) */
    void write(ByteWriter writer) {
        Map<String, Integer> sorted = new TreeMap<>();
        for (int id = used.nextSetBit(0); id >= 0; id = used.nextSetBit(id + 1)) {
            sorted.put(toString.apply(values.getInt(id)), id);
        }
        writer.writeVarInt(values.size());
        writer.writeVarInt(sorted.size());
        for (String name : sorted.keySet()) writer.writeString(name);
        for (int id : sorted.values()) writer.writeShort(id);
    }

    /** Writes registry hash + numeric registry IDs + fallback sorted names so matching servers skip string parsing */
    void writeWithNumericIds(ByteWriter writer, long registryHash) {
        Map<String, Integer> sorted = new TreeMap<>();
        for (int id = used.nextSetBit(0); id >= 0; id = used.nextSetBit(id + 1)) {
            sorted.put(toString.apply(values.getInt(id)), id);
        }
        writer.writeLong(registryHash);
        writer.writeVarInt(values.size());
        writer.writeVarInt(sorted.size());
        int[] tableIds = new int[sorted.size()];
        int k = 0;
        for (int id : sorted.values()) tableIds[k++] = id;
        for (int id : tableIds) writer.writeVarInt(values.getInt(id));
        for (int id : tableIds) writer.writeShort(id);
        ByteWriter strBuf = new ByteWriter(sorted.size() * 24);
        for (String name : sorted.keySet()) strBuf.writeString(name);
        writer.writeVarInt(strBuf.size());
        writer.writeBytes(strBuf.rawArray(), 0, strBuf.size());
    }
}
