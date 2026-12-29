package dev.emortal.tnt.minestom;

import dev.emortal.tnt.core.format.*;
import dev.emortal.tnt.core.util.CodecExecutors;
import dev.emortal.tnt.core.util.LightArrays;
import dev.emortal.tnt.core.util.PaletteUtil;
import net.kyori.adventure.nbt.CompoundBinaryTag;
import org.jetbrains.annotations.Nullable;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.*;

import static dev.emortal.tnt.core.format.StreamType.*;
import static dev.emortal.tnt.core.format.TntConstants.*;

/** Encodes a group of Minestom {@link TntChunk}s into TNT v2 frames in parallel. */
final class MinestomGroupWriter {
    private static final int MIN_FRAME_SIZE = 2048;
    private static final int MAX_RETAINED_STREAM_BYTES = 1 << 20;
    private static final int MAX_RETAINED_NATIVE_BYTES = 4 << 20;

    record EncodedGroup(int chunks, int[] chunkXs, int[] chunkZs, int[] streamSizes, int[] frameSizes, byte[][] frames) {
    }

    private static final class EncodeBuffers {
        final ByteWriter[] encodeStreams = new ByteWriter[COUNT];
        final PaletteEncoder encoder = new PaletteEncoder();
        final PackedIndices.WriteScratch packScratch = new PackedIndices.WriteScratch();
        final DedupTables.SectionDedupTable blockDedup = new DedupTables.SectionDedupTable();
        final DedupTables.SectionDedupTable biomeDedup = new DedupTables.SectionDedupTable();
        final DedupTables.LightDedupTable blockLightDedup = new DedupTables.LightDedupTable();
        final DedupTables.LightDedupTable skyLightDedup = new DedupTables.LightDedupTable();
        final long[] lightRows = new long[LightPrediction.ROWS];
        final int[] hmFirst = new int[HEIGHTMAP_SIZE];
        final int[] hmNext = new int[HEIGHTMAP_SIZE];
        final BitSet usedBlocks = new BitSet();
        final BitSet usedBiomes = new BitSet();
        private @Nullable Arena nativeBodyArena;
        MemorySegment nativeBody = MemorySegment.NULL;

        EncodeBuffers() {
            Arrays.setAll(encodeStreams, _ -> new ByteWriter(512));
        }

        void reset() {
            for (ByteWriter w : encodeStreams) w.resetAndCap(MAX_RETAINED_STREAM_BYTES);
            blockDedup.reset();
            biomeDedup.reset();
            blockLightDedup.reset();
            skyLightDedup.reset();
            usedBlocks.clear();
            usedBiomes.clear();
        }

        MemorySegment ensureBody(long size) {
            if (nativeBody.byteSize() < size) {
                long alloc = Math.max(size, Math.min(size * 2, MAX_FRAME_SIZE));
                if (nativeBodyArena != null) nativeBodyArena.close();
                nativeBodyArena = Arena.ofShared();
                nativeBody = nativeBodyArena.allocate(alloc);
            }
            return nativeBody;
        }

        void trimLargeNative() {
            if (nativeBodyArena != null && nativeBody.byteSize() > MAX_RETAINED_NATIVE_BYTES) {
                nativeBodyArena.close();
                nativeBodyArena = null;
                nativeBody = MemorySegment.NULL;
            }
        }
    }

    private static final ThreadLocal<EncodeBuffers> ENCODE_BUFFERS = ThreadLocal.withInitial(EncodeBuffers::new);

    private final int minSection;
    private final int sectionCount;
    private final int maxGroupChunks;
    private final boolean compactFraming;
    private final int biomeEntries;
    private final MinestomPaletteTable blockTable;
    private final MinestomPaletteTable biomeTable;
    private final NbtTables nbtTables;

    private final ByteWriter[] addStreams = new ByteWriter[COUNT];
    private final AdventureNbtWriter nbt;
    private final List<TntChunk> chunks = new ArrayList<>();
    private boolean hasStructures;

    MinestomGroupWriter(int minSection, int sectionCount, int maxGroupChunks, boolean compactFraming, int biomeEntries,
                        MinestomPaletteTable blockTable, MinestomPaletteTable biomeTable, NbtTables nbtTables) {
        this.minSection = minSection;
        this.sectionCount = sectionCount;
        this.maxGroupChunks = maxGroupChunks;
        this.compactFraming = compactFraming;
        this.biomeEntries = biomeEntries;
        this.blockTable = blockTable;
        this.biomeTable = biomeTable;
        this.nbtTables = nbtTables;
        for (int i = 0; i < COUNT; i++) {
            if (isAddStream(i)) addStreams[i] = new ByteWriter(128);
        }
        this.nbt = new AdventureNbtWriter(nbtTables, addStreams);
    }

    private static boolean isAddStream(int ordinal) {
        return ordinal >= OBJECTS.ordinal() && ordinal <= USER_DATA.ordinal();
    }

    private ByteWriter addStream(StreamType type) {
        return addStreams[type.ordinal()];
    }

    int size() {
        return chunks.size();
    }

    boolean isFull() {
        return chunks.size() >= maxGroupChunks
                || addStream(NBT_ARRAYS).size() + (long) addStream(USER_DATA).size() > MAX_FRAME_SIZE / 4;
    }

    void add(TntChunk chunk) {
        if (chunk.sections().length != sectionCount) {
            throw new IllegalArgumentException("Chunk has " + chunk.sections().length + " sections, world has " + sectionCount);
        }
        chunks.add(chunk);

        boolean ticks = !chunk.blockTicks().isEmpty() || !chunk.fluidTicks().isEmpty();
        if (!chunk.blockEntities().isEmpty()) writeBlockEntities(chunk.blockEntities());
        if (!chunk.entities().isEmpty()) writeEntities(chunk.entities());
        if (ticks) {
            writeTicks(chunk.blockTicks());
            writeTicks(chunk.fluidTicks());
        }
        if (chunk.persistentData() != null) nbt.writeCompound(chunk.persistentData());
        if (chunk.userData().length > 0) {
            addStream(OBJECTS).writeVarInt(chunk.userData().length);
            addStream(USER_DATA).writeBytes(chunk.userData());
        }
        TntChunkStructures structures = chunk.structures();
        if (structures != null && !structures.isEmpty()) {
            hasStructures = true;
            writeStructures(chunk.x(), chunk.z(), structures);
        }
    }

    private void writeStructures(int chunkX, int chunkZ, TntChunkStructures structures) {
        ByteWriter objects = addStream(OBJECTS);
        if (!structures.starts().isEmpty()) {
            objects.writeVarInt(structures.starts().size());
            for (Map.Entry<String, CompoundBinaryTag> entry : structures.starts().entrySet()) {
                objects.writeVarInt(nbtTables.string(entry.getKey()));
                nbt.writeCompound(entry.getValue());
            }
        }
        if (!structures.references().isEmpty()) {
            objects.writeVarInt(structures.references().size());
            for (Map.Entry<String, long[]> entry : structures.references().entrySet()) {
                objects.writeVarInt(nbtTables.string(entry.getKey()));
                long[] arr = entry.getValue();
                objects.writeVarInt(arr.length);
                for (long packed : arr) {
                    objects.writeSignedVarInt((int) packed - chunkX);
                    objects.writeSignedVarInt((int) (packed >>> 32) - chunkZ);
                }
            }
        }
    }

    private int position(int x, int y, int z) {
        return ((y - minSection * 16) << 8) | ((z & 15) << 4) | (x & 15);
    }

    private void writeBlockEntities(List<TntBlockEntity> blockEntities) {
        ByteWriter objects = addStream(OBJECTS);
        objects.writeVarInt(blockEntities.size());
        int last = 0;
        for (TntBlockEntity be : blockEntities) {
            int pos = position(be.x(), be.y(), be.z());
            objects.writeSignedVarInt(pos - last);
            last = pos;
            objects.writeVarInt((nbtTables.string(be.id()) << 1) | (be.data() == null ? 0 : 1));
            if (be.data() != null) nbt.writeCompound(be.data());
        }
    }

    private void writeEntities(List<TntEntity> entities) {
        addStream(OBJECTS).writeVarInt(entities.size());
        ByteWriter doubles = addStream(NBT_DOUBLES);
        ByteWriter floats = addStream(NBT_FLOATS);
        for (TntEntity entity : entities) {
            doubles.writeLong(Double.doubleToRawLongBits(entity.x()));
            doubles.writeLong(Double.doubleToRawLongBits(entity.y()));
            doubles.writeLong(Double.doubleToRawLongBits(entity.z()));
            floats.writeInt(Float.floatToRawIntBits(entity.yaw()));
            floats.writeInt(Float.floatToRawIntBits(entity.pitch()));
            nbt.writeCompound(entity.data());
        }
    }

    private void writeTicks(List<TntTick> ticks) {
        ByteWriter objects = addStream(OBJECTS);
        objects.writeVarInt(ticks.size());
        for (TntTick tick : ticks) {
            objects.writeVarInt(position(tick.x(), tick.y(), tick.z()));
            objects.writeVarInt(nbtTables.string(tick.id()));
            objects.writeSignedVarInt(tick.delay());
            objects.writeByte(tick.priority());
        }
    }

    void addPalettes() {
        for (TntChunk chunk : chunks) {
            for (TntSection section : chunk.sections()) {
                observeSection(section);
            }
        }
        blockTable.commitObserved();
        biomeTable.commitObserved();
    }

    private void observeSection(TntSection section) {
        if (section.isSingleBlock()) {
            blockTable.observe(section.singleBlockStateId());
        } else {
            for (int st : section.blockPalette()) blockTable.observe(st);
        }
        if (section.isSingleBiome()) {
            biomeTable.observe(section.singleBiomeId());
        } else {
            for (int b : section.biomePalette()) biomeTable.observe(b);
        }
    }

    EncodedGroup encode(CompressionType compression, int level, boolean releaseLightBuffers) {
        EncodeBuffers buf = ENCODE_BUFFERS.get();
        buf.reset();

        ByteWriter[] streams = new ByteWriter[COUNT];
        for (int i = 0; i < COUNT; i++) {
            streams[i] = isAddStream(i) ? addStreams[i] : buf.encodeStreams[i];
        }

        encodeGroup(streams, buf);

        if (releaseLightBuffers) {
            for (TntChunk chunk : chunks) {
                LightArrays.releaseLightBuffers(chunk.blockLight());
                LightArrays.releaseLightBuffers(chunk.skyLight());
            }
        }

        blockTable.mergeUsed(buf.usedBlocks);
        biomeTable.mergeUsed(buf.usedBiomes);

        return compress(streams, buf, compression, level);
    }

    private void encodeGroup(ByteWriter[] streams, EncodeBuffers buf) {
        PaletteEncoder encoder = buf.encoder;
        BitSet usedBlocks = buf.usedBlocks;
        BitSet usedBiomes = buf.usedBiomes;
        ByteWriter meta = streams[SECTION_META.ordinal()];
        ByteWriter chunksStream = streams[CHUNKS.ordinal()];
        ByteWriter sectionsStream = streams[SECTIONS.ordinal()];

        int groupFlags = GROUP_FLAG_PAETH_HEIGHTMAP | GROUP_FLAG_HM_V2;
        if (hasStructures) groupFlags |= GROUP_FLAG_HAS_STRUCTURES;
        meta.writeByte(groupFlags);

        int chunkCount = chunks.size();
        for (int c = 0; c < chunkCount; c++) {
            TntChunk chunk = chunks.get(c);
            boolean light = chunk.blockLight() != null && chunk.skyLight() != null;
            if (light && (chunk.blockLight().length != sectionCount + 2 || chunk.skyLight().length != sectionCount + 2)) {
                throw new IllegalArgumentException("Chunk has light for wrong number of sections");
            }
            boolean ticks = !chunk.blockTicks().isEmpty() || !chunk.fluidTicks().isEmpty();
            int flags = 0;
            if (light) flags |= CHUNK_LIGHT;
            if (!chunk.blockEntities().isEmpty()) flags |= CHUNK_BLOCK_ENTITIES;
            if (!chunk.entities().isEmpty()) flags |= CHUNK_ENTITIES;
            if (ticks) flags |= CHUNK_TICKS;
            if (chunk.persistentData() != null) flags |= CHUNK_PERSISTENT_DATA;
            if (chunk.userData().length > 0) flags |= CHUNK_USER_DATA;
            int heightmapMask = 0;
            if (chunk.heightmaps() != null) {
                for (int i = 0; i < HEIGHTMAP_TYPES; i++) {
                    if (chunk.heightmaps()[i] != null) heightmapMask |= (1 << i);
                }
            }
            chunksStream.writeByte(flags);
            chunksStream.writeByte(heightmapMask);
        }

        if (hasStructures) {
            for (int c = 0; c < chunkCount; c++) {
                TntChunkStructures s = chunks.get(c).structures();
                int sf = 0;
                if (s != null) {
                    if (!s.starts().isEmpty()) sf |= 1;
                    if (!s.references().isEmpty()) sf |= 2;
                }
                meta.writeByte(sf);
            }
        }

        DedupTables.SectionDedupTable blockDedup = buf.blockDedup;
        int blockHistorySize = 0;
        DedupTables.SectionDedupTable biomeDedup = buf.biomeDedup;
        int biomeHistorySize = 0;
        DedupTables.LightDedupTable blockLightDedup = buf.blockLightDedup;
        int blockLightHistorySize = 0;
        DedupTables.LightDedupTable skyLightDedup = buf.skyLightDedup;
        int skyLightHistorySize = 0;

        int lastBiome = 0;
        for (int s = 0; s < sectionCount; s++) {
            for (int c = 0; c < chunkCount; c++) {
                TntSection section = chunks.get(c).sections()[s];
                int bMode = encodeBlockSection(section, streams, buf, usedBlocks, blockDedup, blockHistorySize);
                if (bMode != DATA_DEFAULT && bMode != DATA_SINGLE && bMode != DATA_REF) blockHistorySize++;
                int bioMode = encodeBiomeSection(section, streams, buf, usedBiomes, lastBiome, biomeDedup, biomeHistorySize);
                if (bioMode == DATA_SINGLE) lastBiome = encoder.singleId;
                if (bioMode != DATA_DEFAULT && bioMode != DATA_SINGLE && bioMode != DATA_REF) biomeHistorySize++;
                sectionsStream.writeByte(bMode | (bioMode << 3));
            }
        }

        int lightSections = sectionCount + 2;
        long[][] prevBlockLayer = new long[chunkCount][16];
        boolean[] hasPrevBlock = new boolean[chunkCount];
        long[][] prevSkyLayer = new long[chunkCount][16];
        boolean[] hasPrevSky = new boolean[chunkCount];

        for (int s = 0; s < lightSections; s++) {
            int skyIdx = lightSections - 1 - s;
            for (int c = 0; c < chunkCount; c++) {
                TntChunk chunk = chunks.get(c);
                if (chunk.blockLight() == null || chunk.skyLight() == null) continue;
                int blMode = writeLight(chunk.blockLight()[s], streams[BLOCK_LIGHT.ordinal()], meta, buf.lightRows, true,
                        blockLightDedup, blockLightHistorySize, hasPrevBlock[c] ? prevBlockLayer[c] : null);
                if (blMode == LIGHT_PRESENT || blMode == LIGHT_LAYERED) blockLightHistorySize++;
                hasPrevBlock[c] = updateCarryLayer(chunk.blockLight()[s], 15, prevBlockLayer[c]);

                int slMode = writeLight(chunk.skyLight()[skyIdx], streams[SKY_LIGHT.ordinal()], meta, buf.lightRows, false,
                        skyLightDedup, skyLightHistorySize, hasPrevSky[c] ? prevSkyLayer[c] : null);
                if (slMode == LIGHT_PRESENT || slMode == LIGHT_LAYERED) skyLightHistorySize++;
                hasPrevSky[c] = updateCarryLayer(chunk.skyLight()[skyIdx], 0, prevSkyLayer[c]);
                sectionsStream.writeByte(blMode | (slMode << 3));
            }
        }

        int[] prevChunkHm0 = {0};
        for (TntChunk chunk : chunks) {
            if (chunk.heightmaps() != null) {
                writeHeightmaps(chunk.heightmaps(), streams[HEIGHTMAPS.ordinal()], meta, buf, prevChunkHm0);
            }
        }
    }

    private static boolean updateCarryLayer(byte @Nullable [] light, int y, long[] dst) {
        if (light == null) return false;
        if (light == LightArrays.DARK) {
            Arrays.fill(dst, 0L);
            return true;
        }
        if (light == LightArrays.FULL) {
            Arrays.fill(dst, -1L);
            return true;
        }
        LightPrediction.extractLayer(light, y, dst);
        return true;
    }

    private int encodeBlockSection(TntSection section, ByteWriter[] streams, EncodeBuffers buf,
                                   BitSet usedBlocks, DedupTables.SectionDedupTable dedup, int historySize) {
        PaletteEncoder encoder = buf.encoder;
        ByteWriter palettes = streams[BLOCK_PALETTES.ordinal()];
        ByteWriter packed = streams[BLOCK_DATA.ordinal()];
        ByteWriter runValues = streams[BLOCK_RUN_VALUES.ordinal()];
        ByteWriter runLengths = streams[BLOCK_RUN_LENGTHS.ordinal()];
        ByteWriter meta = streams[SECTION_META.ordinal()];

        int distinct = encoder.prepare(section.isSingleBlock(), section.singleBlockStateId(),
                section.blockPalette(), section.blockData(), section.blockBits(), SECTION_BLOCKS, blockTable, usedBlocks);
        if (distinct == 1) {
            int singleId = encoder.distinctIds[0];
            if (singleId == 0) return DATA_DEFAULT;
            palettes.writeVarInt(singleId);
            return DATA_SINGLE;
        }

        int palStart = palettes.size();
        int dataStart = packed.size();
        int rvStart = runValues.size();
        int rlStart = runLengths.size();
        int metaStart = meta.size();

        palettes.writeVarInt(distinct);
        int last = -1;
        for (int i = 0; i < distinct; i++) {
            palettes.writeVarInt(encoder.distinctIds[i] - last - 1);
            last = encoder.distinctIds[i];
        }
        int mode = PackedIndices.write(encoder.indices, SECTION_BLOCKS, distinct, packed,
                runValues, runLengths, meta, buf.packScratch, true, encoder.lastTransitions);

        int existing = dedup.findOrInsert(mode,
                palettes, palStart, packed, dataStart, runValues, rvStart, runLengths, rlStart, meta, metaStart,
                historySize);
        if (existing >= 0) {
            palettes.truncate(palStart);
            packed.truncate(dataStart);
            runValues.truncate(rvStart);
            runLengths.truncate(rlStart);
            meta.truncate(metaStart);
            meta.writeVarInt(existing);
            return DATA_REF;
        }
        return mode;
    }

    private int encodeBiomeSection(TntSection section, ByteWriter[] streams, EncodeBuffers buf,
                                   BitSet usedBiomes, int lastBiome,
                                   DedupTables.SectionDedupTable dedup, int historySize) {
        PaletteEncoder encoder = buf.encoder;
        ByteWriter palettes = streams[BIOME_PALETTES.ordinal()];
        ByteWriter packed = streams[BIOME_DATA.ordinal()];
        ByteWriter runValues = streams[BIOME_RUN_VALUES.ordinal()];
        ByteWriter runLengths = streams[BIOME_RUN_LENGTHS.ordinal()];
        ByteWriter meta = streams[SECTION_META.ordinal()];

        int distinct = encoder.prepare(section.isSingleBiome(), section.singleBiomeId(),
                section.biomePalette(), section.biomeData(), section.biomeBits(), biomeEntries, biomeTable, usedBiomes);
        if (distinct == 1) {
            encoder.singleId = encoder.distinctIds[0];
            if (encoder.singleId == lastBiome) return DATA_DEFAULT;
            palettes.writeVarInt(encoder.singleId);
            return DATA_SINGLE;
        }

        int palStart = palettes.size();
        int dataStart = packed.size();
        int rvStart = runValues.size();
        int rlStart = runLengths.size();
        int metaStart = meta.size();

        palettes.writeVarInt(distinct);
        int last = -1;
        for (int i = 0; i < distinct; i++) {
            palettes.writeVarInt(encoder.distinctIds[i] - last - 1);
            last = encoder.distinctIds[i];
        }

        int mode;
        if (biomeEntries == SECTION_BLOCKS && is2DUniform(encoder.indices, 256, 16)) {
            int subMode = PackedIndices.write(encoder.indices, 256, distinct, packed,
                    runValues, runLengths, null, buf.packScratch, false);
            mode = subMode == DATA_RUNS ? BIOME_2D_RUNS : BIOME_2D_PACKED;
        } else if (biomeEntries == 64 && is2DUniform(encoder.indices, 16, 4)) {
            int subMode = PackedIndices.write(encoder.indices, 16, distinct, packed,
                    runValues, runLengths, null, buf.packScratch, false);
            mode = subMode == DATA_RUNS ? BIOME_2D_RUNS : BIOME_2D_PACKED;
        } else {
            mode = PackedIndices.write(encoder.indices, biomeEntries, distinct, packed,
                    runValues, runLengths, null, buf.packScratch, false);
        }

        int existing = dedup.findOrInsert(mode,
                palettes, palStart, packed, dataStart, runValues, rvStart, runLengths, rlStart, meta, metaStart,
                historySize);
        if (existing >= 0) {
            palettes.truncate(palStart);
            packed.truncate(dataStart);
            runValues.truncate(rvStart);
            runLengths.truncate(rlStart);
            meta.truncate(metaStart);
            meta.writeVarInt(existing);
            return DATA_REF;
        }
        return mode;
    }

    private static boolean is2DUniform(int[] indices, int layerSize, int layers) {
        for (int y = 1; y < layers; y++) {
            int base = y * layerSize;
            if (!Arrays.equals(indices, 0, layerSize, indices, base, base + layerSize)) return false;
        }
        return true;
    }

    private int writeLight(byte @Nullable [] light, ByteWriter stream, ByteWriter meta, long[] lightRows,
                           boolean isBlockLight, DedupTables.LightDedupTable dedup, int historySize, long @Nullable [] carryLayer) {
        if (light == null) return LIGHT_MISSING;
        if (light == LightArrays.DARK) return LIGHT_DARK;
        if (light == LightArrays.FULL) return LIGHT_FULL;
        if (light.length != LIGHT_LENGTH) throw new IllegalArgumentException("Invalid light data");

        int constant = LightArrays.constantNibble(light);
        if (constant >= 0) {
            if (constant == 0) return LIGHT_DARK;
            if (constant == 15) return LIGHT_FULL;
            meta.writeByte(constant);
            return LIGHT_CONSTANT;
        }

        int existing = dedup.findOrInsert(light, historySize);
        if (existing >= 0) {
            meta.writeVarInt(existing);
            return LIGHT_REF;
        }

        if (isBlockLight) LightPrediction.encodeBlockLayered(light, lightRows, carryLayer, meta, stream);
        else LightPrediction.encodeSkyLayered(light, lightRows, carryLayer, meta, stream);
        return LIGHT_LAYERED;
    }

    private void writeHeightmaps(long[][] heightmaps, ByteWriter stream, ByteWriter meta, EncodeBuffers buf, int[] prevChunkHm0) {
        int bits = PackedIndices.ceilLog2(sectionCount * 16 + 1);
        int[] first = null;
        for (long[] heightmap : heightmaps) {
            if (heightmap == null) continue;
            int[] values = first == null ? buf.hmFirst : buf.hmNext;
            PaletteUtil.unpack(values, heightmap, bits);
            if (first == null) {
                stream.writeSignedVarInt(values[0] - prevChunkHm0[0]);
                for (int i = 1; i < HEIGHTMAP_SIZE; i++) {
                    int x = i & 15;
                    int z = i >>> 4;
                    int left = x > 0 ? values[i - 1] : 0;
                    int up = z > 0 ? values[i - 16] : 0;
                    int upLeft = (x > 0 && z > 0) ? values[i - 17] : 0;
                    stream.writeSignedVarInt(values[i] - CodecExecutors.paeth(left, up, upLeft));
                }
                prevChunkHm0[0] = values[0];
                first = values;
            } else {
                int diffCount = 0;
                for (int i = 0; i < HEIGHTMAP_SIZE; i++) {
                    if (values[i] != first[i]) {
                        diffCount++;
                        if (diffCount > 48) break;
                    }
                }
                if (diffCount == 0) {
                    meta.writeByte(0);
                } else if (diffCount <= 48) {
                    meta.writeByte(1);
                    stream.writeVarInt(diffCount);
                    int lastP = 0;
                    for (int i = 0; i < HEIGHTMAP_SIZE; i++) {
                        int d = values[i] - first[i];
                        if (d != 0) {
                            stream.writeVarInt(i - lastP);
                            stream.writeSignedVarInt(d);
                            lastP = i;
                        }
                    }
                } else {
                    meta.writeByte(2);
                    for (int i = 0; i < HEIGHTMAP_SIZE; i++) stream.writeSignedVarInt(values[i] - first[i]);
                }
            }
        }
    }

    private EncodedGroup compress(ByteWriter[] streams, EncodeBuffers buf, CompressionType compression, int level) {
        int[] sizes = new int[COUNT];
        long total = 0;
        for (int i = 0; i < COUNT; i++) {
            sizes[i] = streams[i].size();
            total += sizes[i];
        }
        if (total > MAX_FRAME_SIZE) {
            TntChunk first = chunks.getFirst();
            throw new IllegalStateException("Chunk group around " + first.x() + " " + first.z() + " exceeds 256 MiB: " + total);
        }
        List<byte[]> frames = new ArrayList<>();
        List<Integer> frameSizes = new ArrayList<>();

        int chunkCount = chunks.size();
        int[] chunkXs = new int[chunkCount];
        int[] chunkZs = new int[chunkCount];
        for (int i = 0; i < chunkCount; i++) {
            chunkXs[i] = chunks.get(i).x();
            chunkZs[i] = chunks.get(i).z();
        }

        if (compactFraming) {
            ByteWriter hdr = new ByteWriter(64);
            int mask = 0;
            for (int i = 0; i < COUNT; i++) if (sizes[i] > 0) mask |= (1 << i);
            hdr.writeInt(mask);
            for (int i = 0; i < COUNT; i++) if (sizes[i] > 0) hdr.writeVarInt(sizes[i]);
            int hdrLen = hdr.size();
            long totalWithHdr = total + hdrLen;
            MemorySegment body = buf.ensureBody(Math.max(totalWithHdr, 1));
            hdr.copyTo(body, 0);
            try (Frames.Compressor compressor = new Frames.Compressor(compression, level)) {
                compressFrames(hdrLen, streams, sizes, totalWithHdr, body, compressor, frames, frameSizes);
            }
            buf.trimLargeNative();
        } else {
            MemorySegment body = buf.ensureBody(Math.max(total, 1));
            try (Frames.Compressor compressor = new Frames.Compressor(compression, level)) {
                compressFrames(0, streams, sizes, total, body, compressor, frames, frameSizes);
            }
            buf.trimLargeNative();
        }
        int[] fSizes = new int[frameSizes.size()];
        for (int i = 0; i < fSizes.length; i++) fSizes[i] = frameSizes.get(i);
        return new EncodedGroup(chunkCount, chunkXs, chunkZs, sizes, fSizes, frames.toArray(new byte[0][]));
    }

    private static void compressFrames(int prefixLen, ByteWriter[] streams, int[] sizes, long totalWithPrefix,
                                       MemorySegment body, Frames.Compressor compressor,
                                       List<byte[]> frames, List<Integer> frameSizes) {
        long offset = prefixLen;
        long frameStart = 0;
        for (int i = 0; i < COUNT; i++) {
            streams[i].copyTo(body, offset);
            offset += sizes[i];
            boolean last = offset == totalWithPrefix;
            if (offset > frameStart && (last || (offset - frameStart >= MIN_FRAME_SIZE && totalWithPrefix - offset >= MIN_FRAME_SIZE)
                    || (i + 1 < COUNT && sizes[i + 1] >= MIN_FRAME_SIZE && offset - frameStart >= MIN_FRAME_SIZE / 4))) {
                frames.add(compressor.compress(body.asSlice(frameStart, offset - frameStart)));
                frameSizes.add((int) (offset - frameStart));
                frameStart = offset;
            }
            if (last) break;
        }
    }

    /** Re-indexes a section's palette to ascending global table IDs, eliminating unused entries and counting transitions */
    private static final class PaletteEncoder {
        final int[] indices = new int[SECTION_BLOCKS];
        final long[] ids = new long[SECTION_BLOCKS];
        final int[] distinctIds = new int[SECTION_BLOCKS];
        private int[] seenEpoch = new int[256];
        private int[] storedMap = new int[256];
        private int epoch = 1;
        int singleId;
        int lastTransitions = -1;

        int prepare(boolean isSingle, int singleRegistryId, int @Nullable [] palette, long @Nullable [] packed,
                    int bits, int count, MinestomPaletteTable table, BitSet localUsed) {
            int distinct = 0;
            lastTransitions = -1;
            if (isSingle || palette == null || palette.length <= 1) {
                int regId = isSingle ? singleRegistryId : palette[0];
                distinctIds[distinct++] = table.id(regId);
            } else {
                PaletteUtil.unpack(indices, packed, bits);
                int max = palette.length;
                if (seenEpoch.length < max) {
                    int newLen = Math.max(max, seenEpoch.length * 2);
                    seenEpoch = new int[newLen];
                    storedMap = new int[newLen];
                    epoch = 1;
                }
                int curEpoch = ++epoch;
                if (curEpoch == 0) {
                    Arrays.fill(seenEpoch, 0);
                    curEpoch = epoch = 1;
                }
                int[] seen = seenEpoch;
                int transitions = 0;
                int prevIdx = indices[0];
                for (int i = 0; i < count; i++) {
                    int index = indices[i];
                    if (index != prevIdx) {
                        transitions++;
                        prevIdx = index;
                    }
                    if (seen[index] == curEpoch) continue;
                    seen[index] = curEpoch;
                    ids[distinct++] = ((long) table.id(palette[index]) << 32) | (index & 0xFFFFFFFFL);
                }
                lastTransitions = transitions;
                Arrays.sort(ids, 0, distinct);
                int entries = distinct;
                distinct = 0;
                boolean identity = true;
                for (int i = 0; i < entries; i++) {
                    int id = (int) (ids[i] >>> 32);
                    int origIdx = (int) ids[i];
                    if (distinct == 0 || distinctIds[distinct - 1] != id) distinctIds[distinct++] = id;
                    int mapped = distinct - 1;
                    storedMap[origIdx] = mapped;
                    if (origIdx != mapped) identity = false;
                }
                if (distinct > 1 && !identity) {
                    for (int i = 0; i < count; i++) indices[i] = storedMap[indices[i]];
                }
            }
            for (int i = 0; i < distinct; i++) localUsed.set(distinctIds[i]);
            return distinct;
        }
    }
}
