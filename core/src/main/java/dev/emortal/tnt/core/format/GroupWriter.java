package dev.emortal.tnt.core.format;

import dev.emortal.tnt.core.util.HeightmapUtil;
import dev.emortal.tnt.core.util.LightUtil;
import dev.emortal.tnt.core.util.PaletteUtil;
import dev.emortal.tnt.core.world.BlockCounts;
import dev.emortal.tnt.core.world.BlockEntityData;
import dev.emortal.tnt.core.world.ChunkStructures;
import dev.emortal.tnt.core.world.Sections;
import dev.emortal.tnt.core.world.TntChunk;
import dev.emortal.tnt.core.world.TntEntity;
import dev.emortal.tnt.core.world.TntSection;
import net.minecraft.core.DefaultedRegistry;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.GlobalPalette;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.ticks.SavedTick;
import org.jetbrains.annotations.Nullable;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.*;

import static dev.emortal.tnt.core.format.StreamType.*;
import static dev.emortal.tnt.core.format.TntConstants.*;

/**
 * Encodes a group of chunks in TNT v2 format. Everything that fills the NBT tables runs in {@link #add}, while
 * palette encoding, light prediction, zero-allocation section deduplication, and compression run in parallel in
 * {@link #encode}.
 */
final class GroupWriter {
    /** Streams smaller than this share a frame with the next ones, a frame has a fixed cost */
    private static final int MIN_FRAME_SIZE = 2048;
    private static final int MAX_RETAINED_STREAM_BYTES = 1 << 20; // 1 MiB cap per stream when idle
    private static final int MAX_RETAINED_NATIVE_BYTES = 4 << 20; // 4 MiB cap for native group body
    /** Maximum sparse POI or default block-entity entries per chunk before falling back to palette scan */
    private static final int SPARSE_POS_LIMIT = 32;

    record EncodedGroup(int chunks, int[] chunkXs, int[] chunkZs, int[] streamSizes, int[] frameSizes, byte[][] frames) {
    }

    /** Per-codec-thread reusable scratch buffers (freed automatically when codec threads time out after 10s) */
    private static final class EncodeBuffers {
        final ByteWriter[] encodeStreams = new ByteWriter[COUNT];
        final PaletteEncoder encoder = new PaletteEncoder();
        final PackedIndices.WriteScratch packScratch = new PackedIndices.WriteScratch();
        final SectionDedupTable blockDedup = new SectionDedupTable();
        final SectionDedupTable biomeDedup = new SectionDedupTable();
        final LightDedupTable blockLightDedup = new LightDedupTable();
        final LightDedupTable skyLightDedup = new LightDedupTable();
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
    private final PaletteTable<BlockState> blockTable;
    private final PaletteTable<Holder<Biome>> biomeTable;
    private final NbtTables nbtTables;

    /** Streams populated sequentially during {@link #add} (objects & NBT) */
    private final ByteWriter[] addStreams = new ByteWriter[COUNT];
    private final NbtWriter nbt;
    private final List<TntChunk> chunks = new ArrayList<>();
    private boolean hasStructures;

    GroupWriter(int minSection, int sectionCount, int maxGroupChunks, boolean compactFraming,
                PaletteTable<BlockState> blockTable, PaletteTable<Holder<Biome>> biomeTable, NbtTables nbtTables) {
        this.minSection = minSection;
        this.sectionCount = sectionCount;
        this.maxGroupChunks = maxGroupChunks;
        this.compactFraming = compactFraming;
        this.blockTable = blockTable;
        this.biomeTable = biomeTable;
        this.nbtTables = nbtTables;
        for (int i = 0; i < COUNT; i++) {
            if (isAddStream(i)) addStreams[i] = new ByteWriter(128);
        }
        this.nbt = new NbtWriter(nbtTables, addStreams);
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
            throw new IllegalArgumentException("Chunk has " + chunk.sections().length + " sections, the world has " + sectionCount);
        }
        chunks.add(chunk);

        boolean ticks = chunk.ticks() != null && !(chunk.ticks().blocks().isEmpty() && chunk.ticks().fluids().isEmpty());
        if (!chunk.blockEntities().isEmpty()) writeBlockEntities(chunk.blockEntities());
        if (!chunk.entities().isEmpty()) writeEntities(chunk.entities());
        if (ticks) {
            writeTicks(chunk.ticks().blocks(), BuiltInRegistries.BLOCK);
            writeTicks(chunk.ticks().fluids(), BuiltInRegistries.FLUID);
        }
        if (chunk.persistentData() != null) nbt.writeCompound(chunk.persistentData());
        if (chunk.userData().length > 0) {
            addStream(OBJECTS).writeVarInt(chunk.userData().length);
            addStream(USER_DATA).writeBytes(chunk.userData());
        }
        ChunkStructures structures = chunk.structures();
        if (structures != null && !structures.isEmpty()) {
            hasStructures = true;
            writeStructures(chunk.x(), chunk.z(), structures);
        }
    }

    private void writeStructures(int chunkX, int chunkZ, ChunkStructures structures) {
        ByteWriter objects = addStream(OBJECTS);
        if (!structures.starts().isEmpty()) {
            objects.writeVarInt(structures.starts().size());
            for (Map.Entry<String, CompoundTag> entry : structures.starts().entrySet()) {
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
        return (y - minSection * 16) << 8 | (z & 15) << 4 | x & 15;
    }

    private void writeBlockEntities(List<BlockEntityData> blockEntities) {
        ByteWriter objects = addStream(OBJECTS);
        objects.writeVarInt(blockEntities.size());
        int last = 0;
        for (BlockEntityData blockEntity : blockEntities) {
            int position = position(blockEntity.x(), blockEntity.y(), blockEntity.z());
            objects.writeSignedVarInt(position - last);
            last = position;
            objects.writeVarInt(nbtTables.string(blockEntity.id()) << 1 | (blockEntity.data() == null ? 0 : 1));
            if (blockEntity.data() != null) nbt.writeCompound(blockEntity.data());
        }
    }

    private void writeEntities(List<TntEntity> entities) {
        addStream(OBJECTS).writeVarInt(entities.size());
        for (TntEntity entity : entities) {
            addStream(NBT_DOUBLES).writeLong(Double.doubleToRawLongBits(entity.x()));
            addStream(NBT_DOUBLES).writeLong(Double.doubleToRawLongBits(entity.y()));
            addStream(NBT_DOUBLES).writeLong(Double.doubleToRawLongBits(entity.z()));
            addStream(NBT_FLOATS).writeInt(Float.floatToRawIntBits(entity.yaw()));
            addStream(NBT_FLOATS).writeInt(Float.floatToRawIntBits(entity.pitch()));
            nbt.writeCompound(entity.data());
        }
    }

    private <T> void writeTicks(List<SavedTick<T>> ticks, DefaultedRegistry<T> registry) {
        ByteWriter objects = addStream(OBJECTS);
        objects.writeVarInt(ticks.size());
        for (SavedTick<T> tick : ticks) {
            objects.writeVarInt(position(tick.pos().getX(), tick.pos().getY(), tick.pos().getZ()));
            objects.writeVarInt(nbtTables.string(registry.getKey(tick.type()).toString()));
            objects.writeSignedVarInt(tick.delay());
            objects.writeByte(tick.priority().getValue());
        }
    }

    /** Has to be called before {@link #encode}, while no other group is adding to the tables */
    void addPalettes() {
        List<PalettedContainer.Data<BlockState>> blocks = new ArrayList<>(chunks.size() * sectionCount);
        List<PalettedContainer.Data<Holder<Biome>>> biomes = new ArrayList<>(chunks.size() * sectionCount);
        for (TntChunk chunk : chunks) {
            for (TntSection section : chunk.sections()) {
                blocks.add(section.blocks());
                biomes.add(section.biomes());
            }
        }
        blockTable.add(blocks);
        biomeTable.add(biomes);
    }

    EncodedGroup encode(CompressionType compression, int level) {
        return encode(compression, level, false);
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
                LightUtil.releaseLightBuffers(chunk.blockLight());
                LightUtil.releaseLightBuffers(chunk.skyLight());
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
        // Per-chunk sparse POI and default BE lists: only emitted when a chunk actually has a POI/BE section
        // and <= SPARSE_POS_LIMIT positions, avoiding file bloat on dense storage/POI chunks.
        @SuppressWarnings("unchecked")
        List<Integer>[] chunkPois = new List[chunkCount];
        @SuppressWarnings("unchecked")
        List<Integer>[] chunkDefaultBes = new List[chunkCount];
        boolean[] emitSparsePoi = new boolean[chunkCount];
        boolean[] emitSparseBe = new boolean[chunkCount];

        for (int c = 0; c < chunkCount; c++) {
            TntChunk chunk = chunks.get(c);
            List<Integer> pois = null;
            List<Integer> defaultBes = null;
            boolean hasPoiSec = false;
            boolean hasBeSec = false;
            boolean poiOverflow = false;
            boolean beOverflow = false;
            Set<Integer> storedBePos = null;
            if (!chunk.blockEntities().isEmpty()) {
                storedBePos = new HashSet<>(chunk.blockEntities().size() * 2);
                for (BlockEntityData be : chunk.blockEntities()) {
                    storedBePos.add(position(be.x(), be.y(), be.z()));
                }
            }
            for (int s = 0; s < sectionCount; s++) {
                TntSection sec = chunk.sections()[s];
                if (sec.onlyAir()) continue;
                PalettedContainer.Data<BlockState> bd = sec.blocks();
                Palette<BlockState> pal = bd.palette();
                boolean mayPoi = !poiOverflow && pal.maybeHas(PoiTypes::hasPoi);
                boolean mayBe = !beOverflow && pal.maybeHas(BlockState::hasBlockEntity);
                if (mayPoi) hasPoiSec = true;
                if (mayBe) hasBeSec = true;
                if (!mayPoi && !mayBe) continue;

                int baseY = s << 4;
                if (!(pal instanceof GlobalPalette) && pal.getSize() == 1) {
                    BlockState st = pal.valueFor(0);
                    if (mayPoi && PoiTypes.hasPoi(st)) {
                        poiOverflow = true;
                        pois = null;
                    }
                    if (mayBe && st.hasBlockEntity()) {
                        int count = 0;
                        for (int idx = 0; idx < SECTION_BLOCKS; idx++) {
                            int p = (baseY + (idx >>> 8)) << 8 | (idx & 0xFF);
                            if (storedBePos == null || !storedBePos.contains(p)) {
                                if (++count > SPARSE_POS_LIMIT) {
                                    beOverflow = true;
                                    defaultBes = null;
                                    break;
                                }
                                if (defaultBes == null) defaultBes = new ArrayList<>();
                                defaultBes.add(p);
                            }
                        }
                    }
                } else {
                    bd.storage().unpack(encoder.indices);
                    boolean[] pPoi = null;
                    boolean[] pBe = null;
                    if (!(pal instanceof GlobalPalette)) {
                        int ps = pal.getSize();
                        pPoi = mayPoi ? new boolean[ps] : null;
                        pBe = mayBe ? new boolean[ps] : null;
                        for (int p = 0; p < ps; p++) {
                            BlockState st = pal.valueFor(p);
                            if (pPoi != null) pPoi[p] = PoiTypes.hasPoi(st);
                            if (pBe != null) pBe[p] = st.hasBlockEntity();
                        }
                    }
                    for (int idx = 0; idx < SECTION_BLOCKS; idx++) {
                        int pi = encoder.indices[idx];
                        if (mayPoi && !poiOverflow && (pPoi != null ? pPoi[pi] : PoiTypes.hasPoi(pal.valueFor(pi)))) {
                            if (pois == null) pois = new ArrayList<>();
                            if (pois.size() >= SPARSE_POS_LIMIT) {
                                poiOverflow = true;
                                pois = null;
                            } else {
                                pois.add((baseY + (idx >>> 8)) << 8 | (idx & 0xFF));
                            }
                        }
                        if (mayBe && !beOverflow && (pBe != null ? pBe[pi] : pal.valueFor(pi).hasBlockEntity())) {
                            int p = (baseY + (idx >>> 8)) << 8 | (idx & 0xFF);
                            if (storedBePos == null || !storedBePos.contains(p)) {
                                if (defaultBes == null) defaultBes = new ArrayList<>();
                                if (defaultBes.size() >= SPARSE_POS_LIMIT) {
                                    beOverflow = true;
                                    defaultBes = null;
                                } else {
                                    defaultBes.add(p);
                                }
                            }
                        }
                        if ((poiOverflow || !mayPoi) && (beOverflow || !mayBe)) break;
                    }
                }
            }
            if (hasPoiSec && !poiOverflow) {
                emitSparsePoi[c] = true;
                chunkPois[c] = pois;
            }
            if (hasBeSec && !beOverflow) {
                emitSparseBe[c] = true;
                chunkDefaultBes[c] = defaultBes;
            }
        }

        // Write CHUNKS flags & heightmap masks (coordinates live in the spatial group index)
        for (int c = 0; c < chunkCount; c++) {
            TntChunk chunk = chunks.get(c);
            boolean light = chunk.blockLight() != null && chunk.skyLight() != null;
            if (light && (chunk.blockLight().length != sectionCount + 2 || chunk.skyLight().length != sectionCount + 2)) {
                throw new IllegalArgumentException("Chunk has light for the wrong amount of sections");
            }
            boolean ticks = chunk.ticks() != null && !(chunk.ticks().blocks().isEmpty() && chunk.ticks().fluids().isEmpty());
            int flags = 0;
            if (light) flags |= CHUNK_LIGHT;
            if (!chunk.blockEntities().isEmpty()) flags |= CHUNK_BLOCK_ENTITIES;
            if (!chunk.entities().isEmpty()) flags |= CHUNK_ENTITIES;
            if (ticks) flags |= CHUNK_TICKS;
            if (chunk.persistentData() != null) flags |= CHUNK_PERSISTENT_DATA;
            if (chunk.userData().length > 0) flags |= CHUNK_USER_DATA;
            if (emitSparsePoi[c]) flags |= CHUNK_SPARSE_POI;
            if (emitSparseBe[c]) flags |= CHUNK_SPARSE_DEFAULT_BE;
            int heightmapMask = 0;
            if (chunk.heightmaps() != null) {
                for (int i = 0; i < HEIGHTMAP_TYPES; i++) if (chunk.heightmaps()[i] != null) heightmapMask |= 1 << i;
            }
            chunksStream.writeByte(flags);
            chunksStream.writeByte(heightmapMask);
        }

        for (int c = 0; c < chunkCount; c++) {
            if (emitSparsePoi[c]) writeDeltaPositions(meta, chunkPois[c]);
            if (emitSparseBe[c]) writeDeltaPositions(meta, chunkDefaultBes[c]);
        }
        if (hasStructures) {
            for (int c = 0; c < chunkCount; c++) {
                ChunkStructures s = chunks.get(c).structures();
                int sf = 0;
                if (s != null) {
                    if (!s.starts().isEmpty()) sf |= 1;
                    if (!s.references().isEmpty()) sf |= 2;
                }
                meta.writeByte(sf);
            }
        }

        SectionDedupTable blockDedup = buf.blockDedup;
        int blockHistorySize = 0;
        SectionDedupTable biomeDedup = buf.biomeDedup;
        int biomeHistorySize = 0;
        LightDedupTable blockLightDedup = buf.blockLightDedup;
        int blockLightHistorySize = 0;
        LightDedupTable skyLightDedup = buf.skyLightDedup;
        int skyLightHistorySize = 0;

        int lastBiome = 0;
        for (int s = 0; s < sectionCount; s++) {
            for (int c = 0; c < chunkCount; c++) {
                TntSection section = chunks.get(c).sections()[s];
                int bMode = encodeBlockSection(section.blocks(), streams, buf, usedBlocks, blockDedup, blockHistorySize);
                if (bMode != DATA_DEFAULT && bMode != DATA_SINGLE && bMode != DATA_REF) blockHistorySize++;
                int bioMode = encodeBiomeSection(section.biomes(), streams, buf, usedBiomes, lastBiome, biomeDedup, biomeHistorySize);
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
            if (chunk.heightmaps() != null) writeHeightmaps(chunk.heightmaps(), streams[HEIGHTMAPS.ordinal()], meta, buf, prevChunkHm0);
        }
    }

    private static boolean updateCarryLayer(byte @Nullable [] light, int y, long[] dst) {
        if (light == null) return false;
        if (light == LightUtil.DARK) {
            Arrays.fill(dst, 0L);
            return true;
        }
        if (light == LightUtil.FULL) {
            Arrays.fill(dst, -1L);
            return true;
        }
        LightPrediction.extractLayer(light, y, dst);
        return true;
    }

    private int encodeBlockSection(PalettedContainer.Data<BlockState> data,
                                   ByteWriter[] streams, EncodeBuffers buf,
                                   BitSet usedBlocks, SectionDedupTable dedup, int historySize) {
        PaletteEncoder encoder = buf.encoder;
        ByteWriter palettes = streams[BLOCK_PALETTES.ordinal()];
        ByteWriter packed = streams[BLOCK_DATA.ordinal()];
        ByteWriter runValues = streams[BLOCK_RUN_VALUES.ordinal()];
        ByteWriter runLengths = streams[BLOCK_RUN_LENGTHS.ordinal()];
        ByteWriter meta = streams[SECTION_META.ordinal()];

        int distinct = encoder.prepare(data, SECTION_BLOCKS, blockTable, usedBlocks);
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

        // Zero-allocation content-addressed deduplication directly against encoded stream slices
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

    private int encodeBiomeSection(PalettedContainer.Data<Holder<Biome>> data, ByteWriter[] streams, EncodeBuffers buf,
                                   BitSet usedBiomes, int lastBiome,
                                   SectionDedupTable dedup, int historySize) {
        PaletteEncoder encoder = buf.encoder;
        ByteWriter palettes = streams[BIOME_PALETTES.ordinal()];
        ByteWriter packed = streams[BIOME_DATA.ordinal()];
        ByteWriter runValues = streams[BIOME_RUN_VALUES.ordinal()];
        ByteWriter runLengths = streams[BIOME_RUN_LENGTHS.ordinal()];
        ByteWriter meta = streams[SECTION_META.ordinal()];

        int distinct = encoder.prepare(data, Sections.BIOME_ENTRIES, biomeTable, usedBiomes);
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
        if (Sections.BIOME_ENTRIES == SECTION_BLOCKS && is2DUniform(encoder.indices, 256, 16)) {
            int subMode = PackedIndices.write(encoder.indices, 256, distinct, packed,
                    runValues, runLengths, null, buf.packScratch, false);
            mode = subMode == DATA_RUNS ? BIOME_2D_RUNS : BIOME_2D_PACKED;
        } else if (Sections.BIOME_ENTRIES == 64 && is2DUniform(encoder.indices, 16, 4)) {
            int subMode = PackedIndices.write(encoder.indices, 16, distinct, packed,
                    runValues, runLengths, null, buf.packScratch, false);
            mode = subMode == DATA_RUNS ? BIOME_2D_RUNS : BIOME_2D_PACKED;
        } else {
            mode = PackedIndices.write(encoder.indices, Sections.BIOME_ENTRIES, distinct, packed,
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

    private static void writeDeltaPositions(ByteWriter meta, @Nullable List<Integer> positions) {
        if (positions == null || positions.isEmpty()) {
            meta.writeVarInt(0);
            return;
        }
        meta.writeVarInt(positions.size());
        int last = 0;
        for (int p : positions) {
            meta.writeSignedVarInt(p - last);
            last = p;
        }
    }

    private int writeLight(byte @Nullable [] light, ByteWriter stream, ByteWriter meta, long[] lightRows,
                           boolean isBlockLight, LightDedupTable dedup, int historySize, long @Nullable [] carryLayer) {
        if (light == null) return LIGHT_MISSING;
        if (light == LightUtil.DARK) return LIGHT_DARK;
        if (light == LightUtil.FULL) return LIGHT_FULL;
        if (light.length != LIGHT_LENGTH) throw new IllegalArgumentException("Invalid light data");

        int constant = LightUtil.constantNibble(light);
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
        int bits = HeightmapUtil.bitsPerEntry(sectionCount * 16);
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
                    stream.writeSignedVarInt(values[i] - paeth(left, up, upLeft));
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
                    meta.writeByte(0); // identical to first heightmap -> 0 bytes
                } else if (diffCount <= 48) {
                    meta.writeByte(1); // sparse diffs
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
                    meta.writeByte(2); // full 256 diffs
                    for (int i = 0; i < HEIGHTMAP_SIZE; i++) stream.writeSignedVarInt(values[i] - first[i]);
                }
            }
        }
    }

    static int paeth(int a, int b, int c) {
        int p = a + b - c;
        int pa = Math.abs(p - a);
        int pb = Math.abs(p - b);
        int pc = Math.abs(p - c);
        if (pa <= pb && pa <= pc) return a;
        return pb <= pc ? b : c;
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
            throw new IllegalStateException("The chunks around " + first.x() + " " + first.z() + " have too much data to be saved: " + total + " bytes");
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
            // Prepend compact 4-byte non-empty stream mask + varint sizes inside the group, keeping homogeneous multi-frame ZSTD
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
            if (offset > frameStart && (last || offset - frameStart >= MIN_FRAME_SIZE && totalWithPrefix - offset >= MIN_FRAME_SIZE
                    || i + 1 < COUNT && sizes[i + 1] >= MIN_FRAME_SIZE && offset - frameStart >= MIN_FRAME_SIZE / 4)) {
                frames.add(compressor.compress(body.asSlice(frameStart, offset - frameStart)));
                frameSizes.add((int) (offset - frameStart));
                frameStart = offset;
            }
            if (last) break;
        }
    }

    /** Zero-allocation open-addressing deduplication table comparing encoded stream slices directly in-place */
    private static final class SectionDedupTable {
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

        void reset() {
            if (count > 0) {
                Arrays.fill(slots, 0);
                count = 0;
            }
        }

        int findOrInsert(int mode, ByteWriter palettes, int pStart, ByteWriter packed, int dStart,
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

        private static int hashSlice(int h, byte[] arr, int off, int len) {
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

        private static int mix(int h) {
            h ^= h >>> 16;
            h *= 0x85EBCA6B;
            h ^= h >>> 13;
            return h;
        }
    }

    /** Zero-allocation open-addressing dedup table for 2048-byte light arrays */
    private static final class LightDedupTable {
        private int[] slots = new int[256];
        private int count;
        private byte[][] entries = new byte[128][];
        private int[] hashes = new int[128];
        private int[] histIdx = new int[128];

        void reset() {
            if (count > 0) {
                Arrays.fill(entries, 0, count, null);
                Arrays.fill(slots, 0);
                count = 0;
            }
        }

        int findOrInsert(byte[] light, int historyIdx) {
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

    /** Turns the palette and indices of the server into ones that only have what is used, sorted by the table of the world */
    private static final class PaletteEncoder {
        final int[] indices = new int[SECTION_BLOCKS];
        final long[] ids = new long[SECTION_BLOCKS];
        final int[] distinctIds = new int[SECTION_BLOCKS];
        private int[] seenEpoch = new int[256];
        private int[] storedMap = new int[256];
        private int epoch = 1;
        int singleId;
        int lastTransitions = -1;

        <T> int prepare(PalettedContainer.Data<T> data, int count, PaletteTable<T> table, BitSet localUsed) {
            Palette<T> palette = data.palette();
            int distinct = 0;
            lastTransitions = -1;
            if (!(palette instanceof GlobalPalette) && palette.getSize() == 1) {
                distinctIds[distinct++] = table.id(palette.valueFor(0));
            } else {
                data.storage().unpack(indices);
                int max;
                if (!(palette instanceof GlobalPalette)) {
                    max = palette.getSize();
                } else {
                    max = 0;
                    for (int i = 0; i < count; i++) if (indices[i] > max) max = indices[i];
                    max++;
                }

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
                    ids[distinct++] = (long) table.id(palette.valueFor(index)) << 32 | index;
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
