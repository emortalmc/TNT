package dev.emortal.tnt.core.format;

import org.jetbrains.annotations.Nullable;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Stores the palette index of every block or biome of a section, as runs, Y-layered slices, native Paper layout, or
 * power-of-two packed longs.
 */
public final class PackedIndices {
    private static final ValueLayout.OfLong LONG_LE = ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    /** Runs decode slower than packed data that is already in the server's layout, and marginal RLE hurts ZSTD cross-layer matches */
    private static final double RUNS_THRESHOLD = 0.25;
    /** Y-layer mode is used when it saves at least 20% raw bytes over packed (skipping uniform/repeated layers) */
    private static final double Y_LAYER_THRESHOLD = 0.8;
    private static final int LAYER_SIZE = 256;

    // 2-bit per Y-layer codes in Y-layered mode
    private static final int YL_SAME_BELOW = 0;
    private static final int YL_SINGLE = 1;
    private static final int YL_PACKED = 2;

    /** A long with the lowest bit of every entry set, by bits per entry */
    private static final long[] LOWEST_BITS = new long[17];

    static {
        for (int bits = 1; bits <= 16; bits++) {
            for (int i = 0; i < 64 / bits; i++) LOWEST_BITS[bits] |= 1L << i * bits;
        }
    }

    private PackedIndices() {
    }

    public static int ceilLog2(int value) {
        return value <= 1 ? 0 : 32 - Integer.numberOfLeadingZeros(value - 1);
    }

    public static int storedBits(int paletteSize) {
        int bits = ceilLog2(paletteSize);
        return bits <= 1 ? 1 : 1 << ceilLog2(bits);
    }

    public static int storedLongs(int count, int bits) {
        return (count * bits + 63) / 64;
    }

    /** Scratch buffers for single-pass writing */
    public static final class WriteScratch {
        public final int[] runVal = new int[4096];
        public final int[] runLen = new int[4096];
        public final int[] layerMode = new int[16];
        public final int[] layerSingle = new int[16];
    }

    public static int write(int[] indices, int count, int paletteSize, ByteWriter packed, ByteWriter runValues, ByteWriter runLengths,
                     @Nullable ByteWriter meta, WriteScratch scratch, boolean allowYLayers) {
        return write(indices, count, paletteSize, packed, runValues, runLengths, meta, scratch, allowYLayers, -1);
    }

    /** Writes indices, optionally supporting Y-layered encoding and single-pass scratch */
    public static int write(int[] indices, int count, int paletteSize, ByteWriter packed, ByteWriter runValues, ByteWriter runLengths,
                     @Nullable ByteWriter meta, WriteScratch scratch, boolean allowYLayers, int hintTransitions) {
        int bits = storedBits(paletteSize);
        int longs = storedLongs(count, bits);
        int packedBytes = longs * 8;
        int runLimit = (int) (packedBytes * RUNS_THRESHOLD);

        boolean tryRuns = hintTransitions < 0 || (hintTransitions + 1) * 2 < runLimit;
        if (tryRuns) {
            int runCount = collectRuns(indices, count, runLimit, scratch.runVal, scratch.runLen);
            if (runCount > 0) {
                for (int r = 0; r < runCount; r++) {
                    runValues.writeVarInt(scratch.runVal[r]);
                    runLengths.writeVarInt(scratch.runLen[r]);
                }
                return TntConstants.DATA_RUNS;
            }
        }

        // check if Y-layer deduplication / single-layer coding beats packed
        if (allowYLayers && count == TntConstants.SECTION_BLOCKS && meta != null) {
            int layerBytes = (LAYER_SIZE * bits) / 8;
            int yCost = 4; // 16 * 2-bit layer header
            for (int y = 0; y < 16; y++) {
                int base = y * LAYER_SIZE;
                if (y > 0 && Arrays.equals(indices, base, base + LAYER_SIZE, indices, base - LAYER_SIZE, base)) {
                    scratch.layerMode[y] = YL_SAME_BELOW;
                } else {
                    int first = indices[base];
                    boolean uniform = true;
                    for (int i = base + 1; i < base + LAYER_SIZE; i++) {
                        if (indices[i] != first) {
                            uniform = false;
                            break;
                        }
                    }
                    if (uniform) {
                        scratch.layerMode[y] = YL_SINGLE;
                        scratch.layerSingle[y] = first;
                        yCost += ByteWriter.varIntSize(first);
                    } else {
                        scratch.layerMode[y] = YL_PACKED;
                        yCost += layerBytes;
                    }
                }
            }
            if (yCost < (int) (packedBytes * Y_LAYER_THRESHOLD)) {
                int header = 0;
                for (int y = 0; y < 16; y++) header |= scratch.layerMode[y] << (y * 2);
                meta.writeInt(header);
                for (int y = 0; y < 16; y++) {
                    int m = scratch.layerMode[y];
                    if (m == YL_SINGLE) {
                        meta.writeVarInt(scratch.layerSingle[y]);
                    } else if (m == YL_PACKED) {
                        writePackedSlice(indices, y * LAYER_SIZE, LAYER_SIZE, bits, packed);
                    }
                }
                return TntConstants.BLOCK_Y_LAYERED;
            }
        }

        writePackedSlice(indices, 0, count, bits, packed);
        return TntConstants.DATA_PACKED;
    }

    public static void writePackedSlice(int[] indices, int offset, int count, int bits, ByteWriter packed) {
        int longs = storedLongs(count, bits);
        int perLong = 64 / bits;
        packed.ensure(longs * 8);
        int end = offset + count;
        for (int i = offset; i < end; ) {
            long value = 0;
            for (int slot = 0; slot < perLong && i < end; slot++) value |= (long) indices[i++] << slot * bits;
            packed.writeLongUnchecked(value);
        }
    }

    /** Single-pass run collection; returns number of runs if total encoded size < limit, else -1 */
    private static int collectRuns(int[] indices, int count, int limit, int[] outVal, int[] outLen) {
        int size = 0;
        int runs = 0;
        for (int i = 0; i < count; ) {
            int start = i;
            int value = indices[i];
            do i++; while (i < count && indices[i] == value);
            int lenMinus1 = i - start - 1;
            size += ByteWriter.varIntSize(value) + ByteWriter.varIntSize(lenMinus1);
            if (size >= limit) return -1;
            outVal[runs] = value;
            outLen[runs] = lenMinus1;
            runs++;
        }
        return runs;
    }

    /** Reads indices into the layout the server keeps in memory */
    public static final class Decoder {
        private final int[] byteCounts = new int[256];
        private final long[] stored = new long[1024];
        private final int[] layerBuf = new int[TntConstants.SECTION_BLOCKS];
        private final int[] prevLayerCounts = new int[4096];
        private final int[] curLayerCounts = new int[4096];
        /** How often each palette index occurs in the indices read last */
        public final int[] counts = new int[4096];

        public long[] readRuns(ByteReader values, ByteReader lengths, int count, int paletteSize, int targetBits, int @Nullable [] ids) {
            Arrays.fill(counts, 0, paletteSize, 0);
            int perLong = 64 / targetBits;
            long[] out = new long[(count + perLong - 1) / perLong];
            long lowestBits = LOWEST_BITS[targetBits];
            int index = 0;
            int slot = 0;
            long current = 0;
            int remaining = count;
            while (remaining > 0) {
                int value = values.readVarInt();
                int length = lengths.readVarInt() + 1;
                if (value < 0 || value >= paletteSize || length <= 0 || length > remaining) throw new CorruptWorldException("Invalid run");
                counts[value] += length;
                remaining -= length;
                long pattern = lowestBits * (ids == null ? value : ids[value]);
                int open = perLong - slot;
                if (length < open) {
                    current |= (pattern & (1L << length * targetBits) - 1) << slot * targetBits;
                    slot += length;
                    continue;
                }
                if (slot != 0) {
                    out[index++] = current | pattern << slot * targetBits & lowestBits * ((1L << targetBits) - 1);
                    length -= open;
                }
                int full = length / perLong;
                if (pattern != 0) Arrays.fill(out, index, index + full, pattern);
                index += full;
                slot = length - full * perLong;
                current = slot == 0 ? 0 : pattern & (1L << slot * targetBits) - 1;
            }
            if (slot != 0) out[index] = current;
            return out;
        }

        /** Decodes Y-layered 4096-block section straight into Paper's long[] layout and fills {@link #counts} */
        public long[] readYLayered(ByteReader meta, MemorySegment bulk, long[] bulkOffset, long bulkEnd,
                            int paletteSize, int targetBits, int @Nullable [] ids) {
            Arrays.fill(counts, 0, paletteSize, 0);
            int bits = storedBits(paletteSize);
            int layerLongs = storedLongs(LAYER_SIZE, bits);
            int layerBytes = layerLongs * 8;
            int header = meta.readInt();

            int perLong = 64 / targetBits;
            long[] out = new long[(TntConstants.SECTION_BLOCKS + perLong - 1) / perLong];
            int outPerLayer = LAYER_SIZE / perLong; // exact for targetBits in {1,2,4,8,16}; fallback for non-dividing bits
            boolean alignedLayers = (LAYER_SIZE % perLong) == 0 && ids == null;
            long lowestBits = LOWEST_BITS[targetBits];

            if (alignedLayers) {
                int[] prevLayerCounts = this.prevLayerCounts;
                int[] curLayerCounts = this.curLayerCounts;
                Arrays.fill(prevLayerCounts, 0, paletteSize, 0);
                long targetMask = (1L << targetBits) - 1;
                for (int y = 0; y < 16; y++) {
                    int mode = (header >>> (y * 2)) & 3;
                    int outBase = y * outPerLayer;
                    if (mode == YL_SAME_BELOW) {
                        if (y == 0) throw new CorruptWorldException("Invalid Y-layer reference at y=0");
                        System.arraycopy(out, outBase - outPerLayer, out, outBase, outPerLayer);
                        for (int p = 0; p < paletteSize; p++) counts[p] += prevLayerCounts[p];
                    } else if (mode == YL_SINGLE) {
                        int val = meta.readVarInt();
                        if (val < 0 || val >= paletteSize) throw new CorruptWorldException("Invalid Y-layer palette id");
                        long pattern = lowestBits * val;
                        Arrays.fill(out, outBase, outBase + outPerLayer, pattern);
                        counts[val] += LAYER_SIZE;
                        Arrays.fill(prevLayerCounts, 0, paletteSize, 0);
                        prevLayerCounts[val] = LAYER_SIZE;
                    } else if (mode == YL_PACKED) {
                        long off = bulkOffset[0];
                        if (off + layerBytes > bulkEnd) throw new CorruptWorldException("Unexpected end of Y-layer data");
                        bulkOffset[0] = off + layerBytes;
                        MemorySegment.copy(bulk, LONG_LE, off, stored, 0, layerLongs);
                        countSlice(stored, layerLongs, bits, LAYER_SIZE, paletteSize, curLayerCounts);
                        for (int p = 0; p < paletteSize; p++) {
                            counts[p] += curLayerCounts[p];
                            prevLayerCounts[p] = curLayerCounts[p];
                        }
                        if (bits == targetBits) {
                            System.arraycopy(stored, 0, out, outBase, layerLongs);
                        } else if (targetBits == 4 && bits == 2) {
                            for (int i = 0; i < layerLongs; i++) {
                                out[outBase + i * 2] = spread2(stored[i] & 0xFFFFFFFFL);
                                out[outBase + i * 2 + 1] = spread2(stored[i] >>> 32);
                            }
                        } else if (targetBits == 4 && bits == 1) {
                            for (int i = 0; i < layerLongs; i++) {
                                for (int part = 0; part < 4; part++) out[outBase + i * 4 + part] = spread1(stored[i] >>> part * 16 & 0xFFFF);
                            }
                        } else {
                            repackSlice(stored, bits, out, outBase, outPerLayer, targetBits, LAYER_SIZE, null);
                        }
                    } else {
                        throw new CorruptWorldException("Unknown Y-layer mode " + mode);
                    }
                }
                return out;
            }

            // General path (e.g. targetBits = 5, 6, 7 or GlobalPalette ids != null)
            int inPerLongShift = Integer.numberOfTrailingZeros(64 / bits);
            int inSlotMask = (64 / bits) - 1;
            int bitsShift = Integer.numberOfTrailingZeros(bits);
            long mask = (1L << bits) - 1;
            for (int y = 0; y < 16; y++) {
                int mode = (header >>> (y * 2)) & 3;
                int base = y * LAYER_SIZE;
                if (mode == YL_SAME_BELOW) {
                    if (y == 0) throw new CorruptWorldException("Invalid Y-layer reference at y=0");
                    System.arraycopy(layerBuf, base - LAYER_SIZE, layerBuf, base, LAYER_SIZE);
                    for (int i = base; i < base + LAYER_SIZE; i++) counts[layerBuf[i]]++;
                } else if (mode == YL_SINGLE) {
                    int val = meta.readVarInt();
                    if (val < 0 || val >= paletteSize) throw new CorruptWorldException("Invalid Y-layer palette id");
                    Arrays.fill(layerBuf, base, base + LAYER_SIZE, val);
                    counts[val] += LAYER_SIZE;
                } else if (mode == YL_PACKED) {
                    long off = bulkOffset[0];
                    if (off + layerBytes > bulkEnd) throw new CorruptWorldException("Unexpected end of Y-layer data");
                    bulkOffset[0] = off + layerBytes;
                    MemorySegment.copy(bulk, LONG_LE, off, stored, 0, layerLongs);
                    if (bits == 8) {
                        for (int i = 0; i < LAYER_SIZE; i++) {
                            int val = (int) (stored[i >>> 3] >>> ((i & 7) << 3)) & 0xFF;
                            if (val >= paletteSize) throw new CorruptWorldException("Invalid palette index " + val);
                            layerBuf[base + i] = val;
                            counts[val]++;
                        }
                    } else {
                        for (int i = 0; i < LAYER_SIZE; i++) {
                            int val = (int) (stored[i >>> inPerLongShift] >>> ((i & inSlotMask) << bitsShift) & mask);
                            if (val >= paletteSize) throw new CorruptWorldException("Invalid palette index " + val);
                            layerBuf[base + i] = val;
                            counts[val]++;
                        }
                    }
                } else {
                    throw new CorruptWorldException("Unknown Y-layer mode " + mode);
                }
            }
            int entry = 0;
            if (ids == null) {
                for (int i = 0; i < out.length; i++) {
                    long value = 0;
                    int shift = 0;
                    for (int slot = 0; slot < perLong && entry < TntConstants.SECTION_BLOCKS; slot++, entry++, shift += targetBits) {
                        value |= (long) layerBuf[entry] << shift;
                    }
                    out[i] = value;
                }
            } else {
                for (int i = 0; i < out.length; i++) {
                    long value = 0;
                    int shift = 0;
                    for (int slot = 0; slot < perLong && entry < TntConstants.SECTION_BLOCKS; slot++, entry++, shift += targetBits) {
                        value |= (long) ids[layerBuf[entry]] << shift;
                    }
                    out[i] = value;
                }
            }
            return out;
        }

        private static void repackSlice(long[] in, int inBits, long[] out, int outBase, int outLen, int targetBits, int count, int @Nullable [] ids) {
            int inPerLongShift = Integer.numberOfTrailingZeros(64 / inBits);
            int inSlotMask = (64 / inBits) - 1;
            int inBitsShift = Integer.numberOfTrailingZeros(inBits);
            int outPerLong = 64 / targetBits;
            long mask = (1L << inBits) - 1;
            int entry = 0;
            if (inBits == 8 && ids == null) {
                for (int i = 0; i < outLen; i++) {
                    long value = 0;
                    int shift = 0;
                    for (int slot = 0; slot < outPerLong && entry < count; slot++, entry++, shift += targetBits) {
                        long s = (in[entry >>> 3] >>> ((entry & 7) << 3)) & 0xFFL;
                        value |= s << shift;
                    }
                    out[outBase + i] = value;
                }
                return;
            }
            for (int i = 0; i < outLen; i++) {
                long value = 0;
                int shift = 0;
                for (int slot = 0; slot < outPerLong && entry < count; slot++, entry++, shift += targetBits) {
                    int s = (int) (in[entry >>> inPerLongShift] >>> ((entry & inSlotMask) << inBitsShift) & mask);
                    value |= (long) (ids == null ? s : ids[s]) << shift;
                }
                out[outBase + i] = value;
            }
        }

        /**
         * Reads 2D column biomes (16 entries for 64-entry worlds, or 256 entries for 4096-entry worlds)
         * and repeats vertically across Y-layers into Paper's layout.
         */
        public long[] read2DBiomes(int mode, MemorySegment bulk, long offset, ByteReader runValues, ByteReader runLengths,
                            int paletteSize, int targetBits, int @Nullable [] ids, int totalEntries) {
            int layerSize = totalEntries == 64 ? 16 : LAYER_SIZE;
            int yLayers = totalEntries == 64 ? 4 : 16;
            long[] layer;
            int perLong = 64 / targetBits;
            if (mode == TntConstants.BIOME_2D_RUNS) {
                layer = readRuns(runValues, runLengths, layerSize, paletteSize, targetBits, ids);
            } else {
                layer = readPacked(bulk, offset, layerSize, paletteSize, targetBits, ids, false);
            }
            long[] out = new long[(totalEntries + perLong - 1) / perLong];
            if ((layerSize % perLong) == 0 && layerSize >= perLong) {
                int layerLongs = layerSize / perLong;
                for (int y = 0; y < yLayers; y++) {
                    System.arraycopy(layer, 0, out, y * layerLongs, layerLongs);
                }
                return out;
            }
            long mask = (1L << targetBits) - 1;
            for (int i = 0; i < layerSize; i++) {
                layerBuf[i] = (int) (layer[i / perLong] >>> (i % perLong) * targetBits & mask);
            }
            int layerMask = layerSize - 1;
            int entry = 0;
            for (int i = 0; i < out.length; i++) {
                long value = 0;
                for (int slot = 0; slot < perLong && entry < totalEntries; slot++, entry++) {
                    value |= (long) layerBuf[entry & layerMask] << slot * targetBits;
                }
                out[i] = value;
            }
            return out;
        }

        public long[] readPacked(MemorySegment source, long offset, int count, int paletteSize, int targetBits, int @Nullable [] ids) {
            return readPacked(source, offset, count, paletteSize, targetBits, ids, true);
        }

        public long[] readPacked(MemorySegment source, long offset, int count, int paletteSize, int targetBits, int @Nullable [] ids, boolean needCounts) {
            int bits = storedBits(paletteSize);
            int longs = storedLongs(count, bits);
            if (offset + longs * 8L > source.byteSize()) throw new CorruptWorldException("Unexpected end of data");

            boolean sameLayout = bits == targetBits && ids == null;
            long[] in = sameLayout ? new long[longs] : stored;
            MemorySegment.copy(source, LONG_LE, offset, in, 0, longs);
            if (needCounts) {
                count(in, longs, bits, count, paletteSize);
            } else if (paletteSize < (1 << bits)) {
                // Biomes don't need frequency counts, only bounds validation when paletteSize is not a power of 2
                validateBounds(in, longs, bits, count, paletteSize);
            }
            if (sameLayout) return in;

            int perLong = 64 / targetBits;
            long[] out = new long[(count + perLong - 1) / perLong];
            if (ids == null && targetBits == 4 && bits == 2) {
                for (int i = 0; i < longs; i++) {
                    out[i * 2] = spread2(in[i] & 0xFFFFFFFFL);
                    out[i * 2 + 1] = spread2(in[i] >>> 32);
                }
            } else if (ids == null && targetBits == 4 && bits == 1) {
                for (int i = 0; i < longs; i++) {
                    for (int part = 0; part < 4; part++) out[i * 4 + part] = spread1(in[i] >>> part * 16 & 0xFFFF);
                }
            } else if (ids == null && bits == 8) {
                // Fast power-of-two repack for 5/6/7-bit Overworld sections (17..128 palette entries): zero divisions
                int entry = 0;
                for (int i = 0; i < out.length; i++) {
                    long value = 0;
                    int shift = 0;
                    for (int slot = 0; slot < perLong && entry < count; slot++, entry++, shift += targetBits) {
                        long s = (in[entry >>> 3] >>> ((entry & 7) << 3)) & 0xFFL;
                        value |= s << shift;
                    }
                    out[i] = value;
                }
            } else {
                int inPerLongShift = Integer.numberOfTrailingZeros(64 / bits);
                int inSlotMask = (64 / bits) - 1;
                int bitsShift = Integer.numberOfTrailingZeros(bits);
                long mask = (1L << bits) - 1;
                int entry = 0;
                if (ids == null) {
                    for (int i = 0; i < out.length; i++) {
                        long value = 0;
                        int shift = 0;
                        for (int slot = 0; slot < perLong && entry < count; slot++, entry++, shift += targetBits) {
                            long s = (in[entry >>> inPerLongShift] >>> ((entry & inSlotMask) << bitsShift)) & mask;
                            value |= s << shift;
                        }
                        out[i] = value;
                    }
                } else {
                    for (int i = 0; i < out.length; i++) {
                        long value = 0;
                        int shift = 0;
                        for (int slot = 0; slot < perLong && entry < count; slot++, entry++, shift += targetBits) {
                            int s = (int) (in[entry >>> inPerLongShift] >>> ((entry & inSlotMask) << bitsShift) & mask);
                            value |= (long) ids[s] << shift;
                        }
                        out[i] = value;
                    }
                }
            }
            return out;
        }

        public static int packedBytes(int count, int paletteSize) {
            return storedLongs(count, storedBits(paletteSize)) * 8;
        }

        private static void validateBounds(long[] in, int longs, int bits, int count, int paletteSize) {
            if (bits == 16) {
                for (int i = 0; i < count; i++) {
                    int value = (int) (in[i >> 2] >>> (i & 3) * 16 & 0xFFFF);
                    if (value >= paletteSize) throw new CorruptWorldException("Invalid palette index " + value);
                }
                return;
            }
            int perLong = 64 / bits;
            long mask = (1L << bits) - 1;
            int idx = 0;
            for (int i = 0; i < longs; i++) {
                long v = in[i];
                for (int s = 0; s < perLong && idx < count; s++, idx++) {
                    if ((int) (v & mask) >= paletteSize) throw new CorruptWorldException("Invalid palette index");
                    v >>>= bits;
                }
            }
        }

        private void count(long[] in, int longs, int bits, int count, int paletteSize) {
            countSlice(in, longs, bits, count, paletteSize, counts);
        }

        /** Counting also proves that every index is inside the palette */
        private void countSlice(long[] in, int longs, int bits, int count, int paletteSize, int[] targetCounts) {
            int possible = 1 << Math.min(bits, 12);
            Arrays.fill(targetCounts, 0, Math.min(possible, targetCounts.length), 0);
            if (bits == 16) {
                for (int i = 0; i < count; i++) {
                    int value = (int) (in[i >> 2] >>> (i & 3) * 16 & 0xFFFF);
                    if (value >= paletteSize) throw new CorruptWorldException("Invalid palette index " + value);
                    targetCounts[value]++;
                }
                return;
            }

            if (bits == 1) {
                int ones = 0;
                for (int i = 0; i < longs; i++) ones += Long.bitCount(in[i]);
                targetCounts[1] = ones;
                targetCounts[0] = count - ones;
                return;
            }
            if (bits == 2) {
                int c1 = 0, c2 = 0, c3 = 0;
                for (int i = 0; i < longs; i++) {
                    long v = in[i];
                    long lo = v & 0x5555555555555555L;
                    long hi = (v >>> 1) & 0x5555555555555555L;
                    c3 += Long.bitCount(lo & hi);
                    c2 += Long.bitCount(~lo & hi);
                    c1 += Long.bitCount(lo & ~hi);
                }
                targetCounts[0] = count - c1 - c2 - c3;
                targetCounts[1] = c1;
                targetCounts[2] = c2;
                if (paletteSize <= 3 && c3 != 0) throw new CorruptWorldException("Invalid palette index 3");
                if (3 < targetCounts.length) targetCounts[3] = c3;
                return;
            }
            if (bits == 8) {
                // Direct byte counting into targetCounts (skips byteCounts[] copy)
                for (int i = 0; i < longs; i++) {
                    long value = in[i];
                    targetCounts[(int) value & 0xFF]++;
                    targetCounts[(int) (value >>> 8) & 0xFF]++;
                    targetCounts[(int) (value >>> 16) & 0xFF]++;
                    targetCounts[(int) (value >>> 24) & 0xFF]++;
                    targetCounts[(int) (value >>> 32) & 0xFF]++;
                    targetCounts[(int) (value >>> 40) & 0xFF]++;
                    targetCounts[(int) (value >>> 48) & 0xFF]++;
                    targetCounts[(int) (value >>> 56)]++;
                }
                for (int value = paletteSize; value < 256; value++) {
                    if (targetCounts[value] != 0) throw new CorruptWorldException("Invalid palette index " + value);
                }
                return;
            }
            // bits == 4
            int[] bytes = byteCounts;
            Arrays.fill(bytes, 0);
            for (int i = 0; i < longs; i++) {
                long value = in[i];
                bytes[(int) value & 0xFF]++;
                bytes[(int) (value >>> 8) & 0xFF]++;
                bytes[(int) (value >>> 16) & 0xFF]++;
                bytes[(int) (value >>> 24) & 0xFF]++;
                bytes[(int) (value >>> 32) & 0xFF]++;
                bytes[(int) (value >>> 40) & 0xFF]++;
                bytes[(int) (value >>> 48) & 0xFF]++;
                bytes[(int) (value >>> 56)]++;
            }
            for (int value = 0; value < 256; value++) {
                int occurrences = bytes[value];
                if (occurrences == 0) continue;
                targetCounts[value & 15] += occurrences;
                targetCounts[value >>> 4] += occurrences;
            }
            for (int value = paletteSize; value < 16; value++) {
                if (targetCounts[value] != 0) throw new CorruptWorldException("Invalid palette index " + value);
            }
        }

        /** Moves each of the 16 2 bit entries into its own 4 bits */
        private static long spread2(long value) {
            value = (value | value << 16) & 0x0000FFFF0000FFFFL;
            value = (value | value << 8) & 0x00FF00FF00FF00FFL;
            value = (value | value << 4) & 0x0F0F0F0F0F0F0F0FL;
            return (value | value << 2) & 0x3333333333333333L;
        }

        /** Moves each of the 16 1 bit entries into its own 4 bits */
        private static long spread1(long value) {
            value = (value | value << 24) & 0x000000FF000000FFL;
            value = (value | value << 12) & 0x000F000F000F000FL;
            value = (value | value << 6) & 0x0303030303030303L;
            return (value | value << 3) & 0x1111111111111111L;
        }
    }
}
