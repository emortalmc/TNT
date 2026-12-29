package dev.emortal.tnt.core.format;

import java.util.Arrays;

/** Zero-allocation open-addressing intra-group deduplication tables shared across Paper and Minestom writers. */
public final class DedupTables {
    private DedupTables() {
    }

    /** Open-addressing deduplication table comparing encoded stream slices directly in-place */
    public static final class SectionDedupTable {
        private int[] slots = new int[512];
        private int count;
        private int[] hashes = new int[256];
        private int[] modes = new int[256];
        private int[] palOff = new int[256];
        private int[] palLen = new int[256];
        private int[] dataOff = new int[256];
        private int[] dataLen = new int[256];
        private int[] rvOff = new int[256];
        private int[] rvLen = new int[256];
        private int[] rlOff = new int[256];
        private int[] rlLen = new int[256];
        private int[] metaOff = new int[256];
        private int[] metaLen = new int[256];
        private int[] histIdx = new int[256];

        public void reset() {
            if (count > 0) {
                Arrays.fill(slots, 0);
                count = 0;
            }
        }

        public int findOrInsert(int mode, ByteWriter palettes, int pStart, ByteWriter packed, int dStart,
                                ByteWriter runValues, int rvStart, ByteWriter runLengths, int rlStart,
                                ByteWriter meta, int mStart, int historyIdx) {
            int pLen = palettes.size() - pStart;
            int dLen = packed.size() - dStart;
            int rvL = runValues.size() - rvStart;
            int rlL = runLengths.size() - rlStart;
            int mLen = meta.size() - mStart;

            byte[] pArr = palettes.rawArray();
            byte[] dArr = packed.rawArray();
            byte[] rvArr = runValues.rawArray();
            byte[] rlArr = runLengths.rawArray();
            byte[] mArr = meta.rawArray();

            int h = mode * 0x9E3779B9;
            h = hashSlice(h, pArr, pStart, pLen);
            h = hashSlice(h, dArr, dStart, dLen);
            if (rvL > 0) h = hashSlice(h, rvArr, rvStart, rvL);
            if (rlL > 0) h = hashSlice(h, rlArr, rlStart, rlL);
            if (mLen > 0) h = hashSlice(h, mArr, mStart, mLen);

            int mask = slots.length - 1;
            int pos = mix(h) & mask;
            while (true) {
                int slot = slots[pos];
                if (slot == 0) break;
                int e = slot - 1;
                if (hashes[e] == h && modes[e] == mode
                        && palLen[e] == pLen && dataLen[e] == dLen
                        && rvLen[e] == rvL && rlLen[e] == rlL && metaLen[e] == mLen
                        && Arrays.equals(pArr, palOff[e], palOff[e] + pLen, pArr, pStart, pStart + pLen)
                        && Arrays.equals(dArr, dataOff[e], dataOff[e] + dLen, dArr, dStart, dStart + dLen)
                        && (rvL == 0 || Arrays.equals(rvArr, rvOff[e], rvOff[e] + rvL, rvArr, rvStart, rvStart + rvL))
                        && (rlL == 0 || Arrays.equals(rlArr, rlOff[e], rlOff[e] + rlL, rlArr, rlStart, rlStart + rlL))
                        && (mLen == 0 || Arrays.equals(mArr, metaOff[e], metaOff[e] + mLen, mArr, mStart, mStart + mLen))) {
                    return histIdx[e];
                }
                pos = (pos + 1) & mask;
            }

            if (count == hashes.length) growEntries();
            int e = count++;
            hashes[e] = h;
            modes[e] = mode;
            palOff[e] = pStart;
            palLen[e] = pLen;
            dataOff[e] = dStart;
            dataLen[e] = dLen;
            rvOff[e] = rvStart;
            rvLen[e] = rvL;
            rlOff[e] = rlStart;
            rlLen[e] = rlL;
            metaOff[e] = mStart;
            metaLen[e] = mLen;
            histIdx[e] = historyIdx;
            slots[pos] = e + 1;
            if (count * 2 >= slots.length) rehash();
            return -1;
        }

        private void growEntries() {
            int n = hashes.length * 2;
            hashes = Arrays.copyOf(hashes, n);
            modes = Arrays.copyOf(modes, n);
            palOff = Arrays.copyOf(palOff, n);
            palLen = Arrays.copyOf(palLen, n);
            dataOff = Arrays.copyOf(dataOff, n);
            dataLen = Arrays.copyOf(dataLen, n);
            rvOff = Arrays.copyOf(rvOff, n);
            rvLen = Arrays.copyOf(rvLen, n);
            rlOff = Arrays.copyOf(rlOff, n);
            rlLen = Arrays.copyOf(rlLen, n);
            metaOff = Arrays.copyOf(metaOff, n);
            metaLen = Arrays.copyOf(metaLen, n);
            histIdx = Arrays.copyOf(histIdx, n);
        }

        private void rehash() {
            int newSize = slots.length * 2;
            int[] newSlots = new int[newSize];
            int mask = newSize - 1;
            for (int e = 0; e < count; e++) {
                int pos = mix(hashes[e]) & mask;
                while (newSlots[pos] != 0) pos = (pos + 1) & mask;
                newSlots[pos] = e + 1;
            }
            slots = newSlots;
        }

        static int hashSlice(int h, byte[] arr, int off, int len) {
            h = h * 31 + len;
            int end = off + len;
            int i = off;
            for (; i + 4 <= end; i += 4) {
                int v = (arr[i] & 0xFF) | ((arr[i + 1] & 0xFF) << 8)
                        | ((arr[i + 2] & 0xFF) << 16) | ((arr[i + 3] & 0xFF) << 24);
                h = h * 0x9E3779B9 + v;
            }
            for (; i < end; i++) h = h * 31 + (arr[i] & 0xFF);
            return h;
        }

        static int mix(int h) {
            h ^= h >>> 16;
            h *= 0x85EBCA6B;
            h ^= h >>> 13;
            return h;
        }
    }

    /** Open-addressing dedup table for 2048-byte light arrays */
    public static final class LightDedupTable {
        private int[] slots = new int[256];
        private int count;
        private byte[][] entries = new byte[128][];
        private int[] hashes = new int[128];
        private int[] histIdx = new int[128];

        public void reset() {
            if (count > 0) {
                Arrays.fill(entries, 0, count, null);
                Arrays.fill(slots, 0);
                count = 0;
            }
        }

        public int findOrInsert(byte[] light, int historyIdx) {
            int h = SectionDedupTable.hashSlice(0, light, 0, light.length);
            int mask = slots.length - 1;
            int pos = SectionDedupTable.mix(h) & mask;
            while (true) {
                int slot = slots[pos];
                if (slot == 0) break;
                int e = slot - 1;
                if (hashes[e] == h && Arrays.equals(entries[e], light)) {
                    return histIdx[e];
                }
                pos = (pos + 1) & mask;
            }
            if (count == hashes.length) {
                int n = hashes.length * 2;
                entries = Arrays.copyOf(entries, n);
                hashes = Arrays.copyOf(hashes, n);
                histIdx = Arrays.copyOf(histIdx, n);
            }
            int e = count++;
            entries[e] = light;
            hashes[e] = h;
            histIdx[e] = historyIdx;
            slots[pos] = e + 1;
            if (count * 2 >= slots.length) {
                int newSize = slots.length * 2;
                int[] newSlots = new int[newSize];
                int newMask = newSize - 1;
                for (int i = 0; i < count; i++) {
                    int p = SectionDedupTable.mix(hashes[i]) & newMask;
                    while (newSlots[p] != 0) p = (p + 1) & newMask;
                    newSlots[p] = i + 1;
                }
                slots = newSlots;
            }
            return -1;
        }
    }
}
