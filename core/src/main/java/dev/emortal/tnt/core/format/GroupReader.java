package dev.emortal.tnt.core.format;

import dev.emortal.tnt.core.util.HeightmapUtil;
import dev.emortal.tnt.core.util.LightUtil;
import dev.emortal.tnt.core.util.PaletteUtil;
import dev.emortal.tnt.core.world.*;
import dev.hallock.zstd.ZstdDecompressionContext;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.ticks.SavedTick;
import net.minecraft.world.ticks.TickPriority;
import org.jetbrains.annotations.Nullable;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.RandomAccess;
import java.util.function.Consumer;

import static dev.emortal.tnt.core.format.StreamType.*;
import static dev.emortal.tnt.core.format.TntConstants.*;

/** Decodes TNT v2 chunk groups one after another on a single thread, reusing its buffers */
final class GroupReader implements AutoCloseable {
    private static final int MAX_RETAINED_VALUES_BYTES = 4 << 20; // 4 MiB cap when idle (codec threads time out after 10s)
    private static final int[] EMPTY_INT_ARRAY = new int[0];
    private static final TickPriority[] TICK_PRIORITIES = TickPriority.values();

    private static TickPriority tickPriority(int value) {
        int idx = value + 3;
        if (idx >= 0 && idx < TICK_PRIORITIES.length && TICK_PRIORITIES[idx].getValue() == value) {
            return TICK_PRIORITIES[idx];
        }
        return TickPriority.byValue(value);
    }

    private final TntReader file;
    private final int sectionCount;
    private final @Nullable Frames.CachedDecompressor cachedDecompressor;
    private final @Nullable ZstdDecompressionContext context;
    private final Buffers buffers = BUFFERS.get();
    private final PackedIndices.Decoder indices = buffers.indices;
    private final int[] paletteIds = buffers.paletteIds;

    // Of the group being read
    private MemorySegment body = MemorySegment.NULL;
    private final ByteReader[] streams = new ByteReader[COUNT];
    private final long[] bulkOffsets = new long[COUNT];
    private final long[] bulkEnds = new long[COUNT];
    private boolean keepPackedHeightmaps = true;

    /** Zero-allocation reusable List view passed to Paper palette constructors (never retained past construction) */
    private static final class ReusableList<T> extends AbstractList<T> implements RandomAccess {
        final Object[] elements;
        int size;

        ReusableList(int capacity) {
            this.elements = new Object[capacity];
        }

        @Override
        @SuppressWarnings("unchecked")
        public T get(int index) {
            return (T) elements[index];
        }

        @Override
        public int size() {
            return size;
        }
    }

    /** Kept for the next world. The threads that decode stop when there is nothing to do, which also frees these */
    private static final class Buffers {
        private @Nullable Arena bodyArena;
        private @Nullable Arena compressedArena;
        MemorySegment body = MemorySegment.NULL;
        MemorySegment compressed = MemorySegment.NULL;
        byte[] values = new byte[0];
        final PackedIndices.Decoder indices = new PackedIndices.Decoder();
        final int[] firstHeightmap = new int[HEIGHTMAP_SIZE];
        final int[] nextHeightmap = new int[HEIGHTMAP_SIZE];
        final long[] lightRows = new long[LightPrediction.ROWS];
        final int[] paletteIds = new int[SECTION_BLOCKS];
        final ReusableList<BlockState> blockPalette = new ReusableList<>(SECTION_BLOCKS);
        final ReusableList<Holder<Biome>> biomePalette = new ReusableList<>(SECTION_BLOCKS);

        MemorySegment ensureBody(int size) {
            if (body.byteSize() < size) {
                long alloc = Math.max(size, 1);
                if (bodyArena != null) bodyArena.close();
                bodyArena = Arena.ofShared();
                body = bodyArena.allocate(alloc);
            }
            return body;
        }

        MemorySegment ensureCompressed(int size) {
            if (compressed.byteSize() < size) {
                long alloc = Math.max(size, 1);
                if (compressedArena != null) compressedArena.close();
                compressedArena = Arena.ofShared();
                compressed = compressedArena.allocate(alloc);
            }
            return compressed;
        }

        void trimLargeNative() {
            if (bodyArena != null && body.byteSize() > MAX_RETAINED_VALUES_BYTES) {
                bodyArena.close();
                bodyArena = null;
                body = MemorySegment.NULL;
            }
            if (compressedArena != null && compressed.byteSize() > MAX_RETAINED_VALUES_BYTES) {
                compressedArena.close();
                compressedArena = null;
                compressed = MemorySegment.NULL;
            }
        }
    }

    private static final ThreadLocal<Buffers> BUFFERS = ThreadLocal.withInitial(Buffers::new);

    GroupReader(TntReader file) {
        this.file = file;
        this.sectionCount = file.maxSection - file.minSection + 1;
        if (file.compression != CompressionType.NONE) {
            this.cachedDecompressor = Frames.borrowDecompressor();
            this.context = this.cachedDecompressor.prepare(file.compression);
        } else {
            this.cachedDecompressor = null;
            this.context = null;
        }
    }

    @Override
    public void close() {
        if (cachedDecompressor != null) Frames.returnDecompressor(cachedDecompressor);
        if (buffers.values.length > MAX_RETAINED_VALUES_BYTES) {
            buffers.values = new byte[0];
        }
        buffers.trimLargeNative();
    }

    private ByteReader stream(StreamType type) {
        return streams[type.ordinal()];
    }

    void read(TntReader.Group group, Consumer<TntChunk> consumer) {
        read(group, consumer, true);
    }

    void read(TntReader.Group group, Consumer<TntChunk> consumer, boolean keepPackedHeightmaps) {
        this.keepPackedHeightmaps = keepPackedHeightmaps;
        decompress(group);
        readGroup(group, consumer);
        for (ByteReader stream : streams) {
            if (stream != null && stream.remaining() != 0) throw new CorruptWorldException("Chunk group has data left over");
        }
        for (int i = FIRST_BULK; i <= LAST_BULK; i++) {
            if (bulkOffsets[i] != bulkEnds[i]) throw new CorruptWorldException("Chunk group has data left over");
        }
    }

    private void readGroup(TntReader.Group group, Consumer<TntChunk> consumer) {
        int chunkCount = group.chunks();
        int[] xs = group.chunkXs();
        int[] zs = group.chunkZs();
        if (xs == null || zs == null) throw new CorruptWorldException("Missing spatial coordinates");

        ByteReader meta = stream(SECTION_META);
        int groupFlags = meta.readByte() & 0xFF;
        if ((groupFlags & ~GROUP_FLAGS_KNOWN) != 0) throw new CorruptWorldException("Unknown group flags " + groupFlags);
        boolean paethHm = (groupFlags & GROUP_FLAG_PAETH_HEIGHTMAP) != 0;
        boolean hasStructures = (groupFlags & GROUP_FLAG_HAS_STRUCTURES) != 0;
        boolean hmV2 = (groupFlags & GROUP_FLAG_HM_V2) != 0;

        int[] chunkFlags = new int[chunkCount];
        int[] heightmapMasks = new int[chunkCount];
        ByteReader header = stream(CHUNKS);
        for (int c = 0; c < chunkCount; c++) {
            int f = header.readByte() & 0xFF;
            int hm = header.readByte() & 0xFF;
            if ((f & ~CHUNK_FLAGS_KNOWN) != 0 || hm >> HEIGHTMAP_TYPES != 0) throw new CorruptWorldException("Unknown chunk flags");
            chunkFlags[c] = f;
            heightmapMasks[c] = hm;
        }

        int[][] chunkPois = new int[chunkCount][];
        int[][] chunkDefaultBes = new int[chunkCount][];
        for (int c = 0; c < chunkCount; c++) {
            if ((chunkFlags[c] & CHUNK_SPARSE_POI) != 0) chunkPois[c] = readDeltaPositions(meta);
            if ((chunkFlags[c] & CHUNK_SPARSE_DEFAULT_BE) != 0) chunkDefaultBes[c] = readDeltaPositions(meta);
        }
        int[] structFlags = null;
        if (hasStructures) {
            structFlags = new int[chunkCount];
            for (int c = 0; c < chunkCount; c++) {
                int sf = meta.readByte() & 0xFF;
                if ((sf & ~3) != 0) throw new CorruptWorldException("Unknown structure flags " + sf);
                structFlags[c] = sf;
            }
        }

        TntSection[][] allSections = new TntSection[chunkCount][sectionCount];
        SectionReader sectionReader = new SectionReader();
        ByteReader sectionFlags = stream(SECTIONS);

        if (file.sectionYOrder) {
            for (int s = 0; s < sectionCount; s++) {
                for (int c = 0; c < chunkCount; c++) {
                    int b = sectionFlags.readByte() & 0xFF;
                    if ((b & 0xC0) != 0) throw new CorruptWorldException("Unknown section bits");
                    allSections[c][s] = sectionReader.read(b & 7, (b >>> 3) & 7, meta);
                }
            }
        } else {
            for (int c = 0; c < chunkCount; c++) {
                for (int s = 0; s < sectionCount; s++) {
                    int b = sectionFlags.readByte() & 0xFF;
                    if ((b & 0xC0) != 0) throw new CorruptWorldException("Unknown section bits");
                    allSections[c][s] = sectionReader.read(b & 7, (b >>> 3) & 7, meta);
                }
            }
        }

        int lightSections = sectionCount + 2;
        byte[][][] allBlockLight = new byte[chunkCount][][];
        byte[][][] allSkyLight = new byte[chunkCount][][];
        for (int c = 0; c < chunkCount; c++) {
            if ((chunkFlags[c] & CHUNK_LIGHT) != 0) {
                allBlockLight[c] = new byte[lightSections][];
                allSkyLight[c] = new byte[lightSections][];
            }
        }
        List<byte[]> blockLightHistory = new ArrayList<>();
        List<byte[]> skyLightHistory = new ArrayList<>();
        long[][] prevBlockLayer = null;
        boolean[] hasPrevBlock = null;
        long[][] prevSkyLayer = null;
        boolean[] hasPrevSky = null;

        if (file.sectionYOrder) {
            for (int s = 0; s < lightSections; s++) {
                int skyIdx = lightSections - 1 - s;
                for (int c = 0; c < chunkCount; c++) {
                    if (allBlockLight[c] == null) continue;
                    int b = sectionFlags.readByte() & 0xFF;
                    if ((b & 0xC0) != 0) throw new CorruptWorldException("Unknown light bits");
                    int blMode = b & 7;
                    int slMode = (b >>> 3) & 7;
                    if ((blMode == LIGHT_LAYERED || slMode == LIGHT_LAYERED) && prevBlockLayer == null) {
                        prevBlockLayer = new long[chunkCount][16];
                        hasPrevBlock = new boolean[chunkCount];
                        prevSkyLayer = new long[chunkCount][16];
                        hasPrevSky = new boolean[chunkCount];
                        // Backfill carry from previous section if any
                        if (s > 0) {
                            for (int k = 0; k < chunkCount; k++) {
                                if (allBlockLight[k] != null) {
                                    hasPrevBlock[k] = extractCarry(allBlockLight[k][s - 1], 15, prevBlockLayer[k]);
                                    hasPrevSky[k] = extractCarry(allSkyLight[k][skyIdx + 1], 0, prevSkyLayer[k]);
                                }
                            }
                        }
                    }
                    allBlockLight[c][s] = readLight(blMode, BLOCK_LIGHT, meta, true, blockLightHistory,
                            hasPrevBlock != null && hasPrevBlock[c] ? prevBlockLayer[c] : null);
                    if (prevBlockLayer != null) hasPrevBlock[c] = extractCarry(allBlockLight[c][s], 15, prevBlockLayer[c]);
                    allSkyLight[c][skyIdx] = readLight(slMode, SKY_LIGHT, meta, false, skyLightHistory,
                            hasPrevSky != null && hasPrevSky[c] ? prevSkyLayer[c] : null);
                    if (prevSkyLayer != null) hasPrevSky[c] = extractCarry(allSkyLight[c][skyIdx], 0, prevSkyLayer[c]);
                }
            }
        } else {
            for (int c = 0; c < chunkCount; c++) {
                if (allBlockLight[c] == null) continue;
                for (int s = 0; s < lightSections; s++) {
                    int skyIdx = lightSections - 1 - s;
                    int b = sectionFlags.readByte() & 0xFF;
                    if ((b & 0xC0) != 0) throw new CorruptWorldException("Unknown light bits");
                    int blMode = b & 7;
                    int slMode = (b >>> 3) & 7;
                    if ((blMode == LIGHT_LAYERED || slMode == LIGHT_LAYERED) && prevBlockLayer == null) {
                        prevBlockLayer = new long[chunkCount][16];
                        hasPrevBlock = new boolean[chunkCount];
                        prevSkyLayer = new long[chunkCount][16];
                        hasPrevSky = new boolean[chunkCount];
                        if (s > 0) {
                            hasPrevBlock[c] = extractCarry(allBlockLight[c][s - 1], 15, prevBlockLayer[c]);
                            hasPrevSky[c] = extractCarry(allSkyLight[c][skyIdx + 1], 0, prevSkyLayer[c]);
                        }
                    }
                    allBlockLight[c][s] = readLight(blMode, BLOCK_LIGHT, meta, true, blockLightHistory,
                            hasPrevBlock != null && hasPrevBlock[c] ? prevBlockLayer[c] : null);
                    if (prevBlockLayer != null) hasPrevBlock[c] = extractCarry(allBlockLight[c][s], 15, prevBlockLayer[c]);
                    allSkyLight[c][skyIdx] = readLight(slMode, SKY_LIGHT, meta, false, skyLightHistory,
                            hasPrevSky != null && hasPrevSky[c] ? prevSkyLayer[c] : null);
                    if (prevSkyLayer != null) hasPrevSky[c] = extractCarry(allSkyLight[c][skyIdx], 0, prevSkyLayer[c]);
                }
            }
        }

        NbtReader nbt = new NbtReader(file.shapes, file.strings, streams);
        int[] prevChunkHm0 = {0};
        for (int c = 0; c < chunkCount; c++) {
            int flags = chunkFlags[c];
            int hmMask = heightmapMasks[c];
            HeightmapResult hm = hmMask == 0 ? null : readHeightmaps(hmMask, meta, paethHm, hmV2, prevChunkHm0);
            List<BlockEntityData> blockEntities = (flags & CHUNK_BLOCK_ENTITIES) != 0 ? readBlockEntities(nbt) : List.of();
            List<TntEntity> entities = (flags & CHUNK_ENTITIES) != 0 ? readEntities(nbt) : List.of();
            ChunkAccess.PackedTicks ticks = null;
            if ((flags & CHUNK_TICKS) != 0) {
                ticks = new ChunkAccess.PackedTicks(readBlockTicks(xs[c], zs[c]), readFluidTicks(xs[c], zs[c]));
            }
            CompoundTag persistentData = (flags & CHUNK_PERSISTENT_DATA) != 0 ? nbt.readCompound() : null;
            byte[] userData = new byte[0];
            if ((flags & CHUNK_USER_DATA) != 0) userData = stream(USER_DATA).readBytes(stream(OBJECTS).readVarInt());
            ChunkStructures structures = (structFlags != null && structFlags[c] != 0)
                    ? readStructures(xs[c], zs[c], structFlags[c], nbt) : null;
            consumer.accept(new TntChunk(xs[c], zs[c], allSections[c], allBlockLight[c], allSkyLight[c],
                    hm == null ? null : hm.packed, blockEntities, entities, ticks, persistentData, userData,
                    hm == null ? null : hm.unpacked, chunkPois[c], chunkDefaultBes[c], structures));
        }
    }

    private ChunkStructures readStructures(int chunkX, int chunkZ, int structMask, NbtReader nbt) {
        ByteReader objects = stream(OBJECTS);
        Map<String, CompoundTag> starts = Map.of();
        if ((structMask & 1) != 0) {
            int count = objects.readCount(1);
            starts = new HashMap<>(count * 2);
            for (int i = 0; i < count; i++) {
                int strId = objects.readVarInt();
                if (strId < 0 || strId >= file.strings.length) throw new CorruptWorldException("Invalid structure id");
                starts.put(file.strings[strId], nbt.readCompound());
            }
        }
        Map<String, long[]> refs = Map.of();
        if ((structMask & 2) != 0) {
            int count = objects.readCount(1);
            refs = new HashMap<>(count * 2);
            for (int i = 0; i < count; i++) {
                int strId = objects.readVarInt();
                if (strId < 0 || strId >= file.strings.length) throw new CorruptWorldException("Invalid structure ref id");
                int posCount = objects.readCount(1);
                long[] arr = new long[posCount];
                for (int j = 0; j < posCount; j++) {
                    int rx = chunkX + objects.readSignedVarInt();
                    int rz = chunkZ + objects.readSignedVarInt();
                    arr[j] = ((long) rx & 0xFFFFFFFFL) | (((long) rz & 0xFFFFFFFFL) << 32);
                }
                refs.put(file.strings[strId], arr);
            }
        }
        return new ChunkStructures(starts, refs);
    }

    private static int[] readDeltaPositions(ByteReader meta) {
        int count = meta.readCount(1);
        if (count == 0) return EMPTY_INT_ARRAY;
        int[] out = new int[count];
        int last = 0;
        for (int i = 0; i < count; i++) {
            last += meta.readSignedVarInt();
            out[i] = last;
        }
        return out;
    }

    private void decompress(TntReader.Group group) {
        int totalComp = group.totalCompressedSize();
        MemorySegment compBuf = file.file == null ? buffers.ensureCompressed(totalComp) : MemorySegment.NULL;
        MemorySegment groupCompressed = file.readRange(group.firstFrameOffset(), totalComp, compBuf);
        body = buffers.ensureBody(group.size()).asSlice(0, group.size());
        long bodyOff = 0;
        long compOff = 0;
        int frameCount = group.frameCount();
        for (int i = 0; i < frameCount; i++) {
            int rawSize = group.frameRawSize(i);
            int compSize = group.frameCompressedSize(i);
            MemorySegment compSlice = groupCompressed.asSlice(compOff, compSize);
            Frames.checkSize(compSlice, rawSize, file.compression);
            Frames.decompress(compSlice, body.asSlice(bodyOff, rawSize), file.compression, context);
            bodyOff += rawSize;
            compOff += compSize;
        }

        int[] streamSizes = group.streamSizes();
        int bodyPos = 0;
        if (streamSizes == null) {
            // Compact group framing: 4-byte non-empty stream mask + varint sizes live at the start of body
            int hdrLimit = (int) Math.min(group.size(), 4 + COUNT * 5);
            byte[] hdrBytes = new byte[hdrLimit];
            MemorySegment.copy(body, ValueLayout.JAVA_BYTE, 0, hdrBytes, 0, hdrLimit);
            ByteReader hdr = new ByteReader(hdrBytes);
            int mask = hdr.readInt();
            streamSizes = new int[COUNT];
            long sum = 0;
            for (int i = 0; i < COUNT; i++) {
                if ((mask & (1 << i)) != 0) {
                    int sz = hdr.readVarInt();
                    if (sz < 0) throw new CorruptWorldException("Invalid stream size");
                    streamSizes[i] = sz;
                    sum += sz;
                }
            }
            bodyPos = hdr.position();
            if (bodyPos + sum != group.size()) throw new CorruptWorldException("Compact group stream sizes mismatch");
        }

        int valuesSize = 0;
        for (int i = 0; i < COUNT; i++) {
            if (!StreamType.isBulk(i)) valuesSize += streamSizes[i];
        }
        if (buffers.values.length < valuesSize) {
            int grown = buffers.values.length == 0 ? Math.max(valuesSize, 64 << 10) : Math.max(valuesSize, buffers.values.length << 1);
            buffers.values = new byte[grown];
        }
        byte[] values = buffers.values;

        int valPos = 0;
        for (int i = 0; i < COUNT; i++) {
            int size = streamSizes[i];
            if (!StreamType.isBulk(i)) {
                if (size > 0) MemorySegment.copy(body, ValueLayout.JAVA_BYTE, bodyPos, values, valPos, size);
                streams[i] = new ByteReader(values, valPos, size);
                valPos += size;
            } else {
                streams[i] = null;
                bulkOffsets[i] = bodyPos;
                bulkEnds[i] = bodyPos + size;
            }
            bodyPos += size;
        }
    }

    private static boolean extractCarry(byte @Nullable [] light, int y, long[] dst) {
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

    /** @return the offset of the next bytes in the body */
    private long advance(StreamType type, int length) {
        int stream = type.ordinal();
        long offset = bulkOffsets[stream];
        if (length > bulkEnds[stream] - offset) throw new CorruptWorldException("Unexpected end of " + type);
        bulkOffsets[stream] = offset + length;
        return offset;
    }

    private byte @Nullable [] readLight(int mode, StreamType stream, ByteReader meta, boolean isBlockLight,
                                        List<byte[]> history, long @Nullable [] carryLayer) {
        return switch (mode) {
            case LIGHT_MISSING -> null;
            case LIGHT_DARK -> LightUtil.DARK;
            case LIGHT_FULL -> LightUtil.FULL;
            case LIGHT_CONSTANT -> {
                int nibble = meta.readByte() & 0xFF;
                if (nibble < 1 || nibble > 14) throw new CorruptWorldException("Invalid constant light value " + nibble);
                byte b = (byte) (nibble | (nibble << 4));
                byte[] light = new byte[LIGHT_LENGTH];
                Arrays.fill(light, b);
                yield light;
            }
            case LIGHT_REF -> {
                int ref = meta.readVarInt();
                if (ref < 0 || ref >= history.size()) throw new CorruptWorldException("Invalid light ref " + ref);
                yield history.get(ref).clone();
            }
            case LIGHT_PRESENT -> {
                byte[] light = new byte[LIGHT_LENGTH];
                long offset = advance(stream, LIGHT_LENGTH);
                if (isBlockLight) LightPrediction.decode(body, offset, buffers.lightRows, light);
                else MemorySegment.copy(body, ValueLayout.JAVA_BYTE, offset, light, 0, LIGHT_LENGTH);
                history.add(light);
                yield light;
            }
            case LIGHT_LAYERED -> {
                byte[] light = new byte[LIGHT_LENGTH];
                int ord = stream.ordinal();
                long newPos = isBlockLight
                        ? LightPrediction.decodeBlockLayered(body, bulkOffsets[ord], bulkEnds[ord], meta, buffers.lightRows, carryLayer, light)
                        : LightPrediction.decodeSkyLayered(body, bulkOffsets[ord], bulkEnds[ord], meta, buffers.lightRows, carryLayer, light);
                bulkOffsets[ord] = newPos;
                history.add(light);
                yield light;
            }
            default -> throw new CorruptWorldException("Unknown light mode " + mode);
        };
    }

    private record HeightmapResult(long[][] packed, short @Nullable [][] unpacked) {
    }

    private HeightmapResult readHeightmaps(int mask, ByteReader meta, boolean paeth, boolean hmV2, int[] prevChunkHm0) {
        ByteReader stream = stream(HEIGHTMAPS);
        int height = sectionCount * 16;
        int bits = HeightmapUtil.bitsPerEntry(height);
        boolean directUnpacked = !keepPackedHeightmaps;
        long[][] heightmaps = directUnpacked ? null : new long[HEIGHTMAP_TYPES][];
        short[][] unpacked = directUnpacked ? new short[HEIGHTMAP_TYPES][] : null;
        int[] first = null;
        for (int type = 0; type < HEIGHTMAP_TYPES; type++) {
            if ((mask & 1 << type) == 0) continue;
            int[] values = first == null ? buffers.firstHeightmap : buffers.nextHeightmap;
            if (first == null) {
                int seed0 = hmV2 ? prevChunkHm0[0] : 0;
                int v0 = seed0 + stream.readSignedVarInt();
                if (v0 < 0 || v0 > height) throw new CorruptWorldException("Invalid height " + v0);
                values[0] = v0;
                for (int i = 1; i < HEIGHTMAP_SIZE; i++) {
                    int predicted;
                    if (paeth) {
                        int x = i & 15;
                        int z = i >>> 4;
                        int left = x > 0 ? values[i - 1] : 0;
                        int up = z > 0 ? values[i - 16] : 0;
                        int upLeft = (x > 0 && z > 0) ? values[i - 17] : 0;
                        predicted = GroupWriter.paeth(left, up, upLeft);
                    } else {
                        predicted = i >= 16 ? values[i - 16] : values[i - 1];
                    }
                    int value = predicted + stream.readSignedVarInt();
                    if (value < 0 || value > height) throw new CorruptWorldException("Invalid height " + value);
                    values[i] = value;
                }
                prevChunkHm0[0] = v0;
                first = values;
            } else if (hmV2) {
                int hmMode = meta.readByte() & 0xFF;
                if (hmMode == 0) {
                    System.arraycopy(first, 0, values, 0, HEIGHTMAP_SIZE);
                } else if (hmMode == 1) {
                    System.arraycopy(first, 0, values, 0, HEIGHTMAP_SIZE);
                    int diffCount = stream.readVarInt();
                    if (diffCount < 0 || diffCount > HEIGHTMAP_SIZE) throw new CorruptWorldException("Invalid heightmap diff count");
                    int pos = 0;
                    for (int k = 0; k < diffCount; k++) {
                        pos += stream.readVarInt();
                        if (pos < 0 || pos >= HEIGHTMAP_SIZE) throw new CorruptWorldException("Invalid heightmap diff pos");
                        int value = first[pos] + stream.readSignedVarInt();
                        if (value < 0 || value > height) throw new CorruptWorldException("Invalid height " + value);
                        values[pos] = value;
                    }
                } else if (hmMode == 2) {
                    for (int i = 0; i < HEIGHTMAP_SIZE; i++) {
                        int value = first[i] + stream.readSignedVarInt();
                        if (value < 0 || value > height) throw new CorruptWorldException("Invalid height " + value);
                        values[i] = value;
                    }
                } else {
                    throw new CorruptWorldException("Unknown heightmap mode " + hmMode);
                }
            } else {
                for (int i = 0; i < HEIGHTMAP_SIZE; i++) {
                    int value = first[i] + stream.readSignedVarInt();
                    if (value < 0 || value > height) throw new CorruptWorldException("Invalid height " + value);
                    values[i] = value;
                }
            }
            if (unpacked != null) {
                short[] u = new short[HEIGHTMAP_SIZE];
                for (int i = 0; i < HEIGHTMAP_SIZE; i++) u[i] = (short) values[i];
                unpacked[type] = u;
            } else {
                heightmaps[type] = PaletteUtil.pack(values, bits);
            }
        }
        return new HeightmapResult(heightmaps, unpacked);
    }

    private int y(int position) {
        int y = position >>> 8;
        if (y >= sectionCount * 16) throw new CorruptWorldException("Invalid position");
        return y + file.minSection * 16;
    }

    private List<BlockEntityData> readBlockEntities(NbtReader nbt) {
        ByteReader objects = stream(OBJECTS);
        int count = objects.readCount(2);
        List<BlockEntityData> blockEntities = new ArrayList<>(count);
        int position = 0;
        for (int i = 0; i < count; i++) {
            position += objects.readSignedVarInt();
            int id = objects.readVarInt();
            BlockEntityData data = new BlockEntityData(position & 15, y(position), position >> 4 & 15, nbt.string(id >>> 1), (id & 1) == 0 ? null : nbt.readCompound());
            if (isOutdated()) data = file.converter.convertBlockEntity(data, file.dataVersion, TntDataConverter.currentDataVersion());
            blockEntities.add(data);
        }
        return blockEntities;
    }

    private boolean isOutdated() {
        return file.dataVersion < TntDataConverter.currentDataVersion();
    }

    private List<TntEntity> readEntities(NbtReader nbt) {
        int count = stream(OBJECTS).readVarInt();
        ByteReader doubles = stream(NBT_DOUBLES);
        ByteReader floats = stream(NBT_FLOATS);
        if (count < 0 || count > doubles.remaining() / 24) throw new CorruptWorldException("Invalid entity count");
        List<TntEntity> entities = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            double x = Double.longBitsToDouble(doubles.readLong());
            double y = Double.longBitsToDouble(doubles.readLong());
            double z = Double.longBitsToDouble(doubles.readLong());
            float yaw = Float.intBitsToFloat(floats.readInt());
            float pitch = Float.intBitsToFloat(floats.readInt());
            CompoundTag data = nbt.readCompound();
            if (isOutdated()) data = file.converter.convertEntity(data, file.dataVersion, TntDataConverter.currentDataVersion());
            entities.add(new TntEntity(x, y, z, yaw, pitch, data));
        }
        return entities;
    }

    private List<SavedTick<Block>> readBlockTicks(int chunkX, int chunkZ) {
        ByteReader objects = stream(OBJECTS);
        int count = objects.readCount(4);
        if (count == 0) return List.of();
        List<SavedTick<Block>> ticks = new ArrayList<>(count);
        int baseX = chunkX << 4;
        int baseZ = chunkZ << 4;
        for (int i = 0; i < count; i++) {
            int position = objects.readVarInt();
            BlockPos pos = new BlockPos(baseX + (position & 15), y(position), baseZ + (position >> 4 & 15));
            Block type = file.resolveTickBlock(objects.readVarInt());
            int delay = objects.readSignedVarInt();
            TickPriority priority = tickPriority(objects.readByte());
            if (type != null) ticks.add(new SavedTick<>(type, pos, delay, priority));
        }
        return ticks;
    }

    private List<SavedTick<Fluid>> readFluidTicks(int chunkX, int chunkZ) {
        ByteReader objects = stream(OBJECTS);
        int count = objects.readCount(4);
        if (count == 0) return List.of();
        List<SavedTick<Fluid>> ticks = new ArrayList<>(count);
        int baseX = chunkX << 4;
        int baseZ = chunkZ << 4;
        for (int i = 0; i < count; i++) {
            int position = objects.readVarInt();
            BlockPos pos = new BlockPos(baseX + (position & 15), y(position), baseZ + (position >> 4 & 15));
            Fluid type = file.resolveTickFluid(objects.readVarInt());
            int delay = objects.readSignedVarInt();
            TickPriority priority = tickPriority(objects.readByte());
            if (type != null) ticks.add(new SavedTick<>(type, pos, delay, priority));
        }
        return ticks;
    }

    private record BlockHistoryEntry(PalettedContainer.Data<BlockState> blocks, BlockCounts counts) {
    }

    private final class SectionReader {
        private int lastBiomeId = 0;
        private PalettedContainer.Data<Holder<Biome>> lastBiome;
        private final List<BlockHistoryEntry> blockHistory = new ArrayList<>();
        private final List<PalettedContainer.Data<Holder<Biome>>> biomeHistory = new ArrayList<>();
        private final long[] yLayerOffsetRef = new long[1];

        SectionReader() {
            this.lastBiome = file.singleBiome(0);
        }

        TntSection read(int blockMode, int biomeMode, ByteReader meta) {
            if (blockMode == DATA_DEFAULT && (biomeMode == DATA_DEFAULT || biomeMode == DATA_SINGLE)) {
                if (biomeMode == DATA_SINGLE) {
                    lastBiomeId = readId(stream(BIOME_PALETTES).readVarInt(), file.biomes.length);
                    lastBiome = file.singleBiome(lastBiomeId);
                }
                return file.singleAirSection(lastBiomeId);
            }
            PalettedContainer.Data<BlockState> blocks;
            BlockCounts counts;
            switch (blockMode) {
                case DATA_DEFAULT, DATA_SINGLE -> {
                    int id = blockMode == DATA_DEFAULT ? 0 : readId(stream(BLOCK_PALETTES).readVarInt(), file.blocks.states.length);
                    BlockTable.Single single = file.blocks.single(id);
                    blocks = single.blocks();
                    counts = single.counts();
                }
                case DATA_REF -> {
                    int ref = meta.readVarInt();
                    if (ref < 0 || ref >= blockHistory.size()) throw new CorruptWorldException("Invalid block section ref " + ref);
                    BlockHistoryEntry entry = blockHistory.get(ref);
                    blocks = Sections.copy(entry.blocks);
                    counts = entry.counts;
                }
                case BLOCK_Y_LAYERED -> {
                    int size = readPalette(stream(BLOCK_PALETTES), file.blocks.states.length);
                    ReusableList<BlockState> palette = buffers.blockPalette;
                    palette.size = size;
                    for (int i = 0; i < size; i++) palette.elements[i] = file.blocks.states[paletteIds[i]];
                    blocks = Sections.blocks(palette, (bits, ids) -> {
                        yLayerOffsetRef[0] = bulkOffsets[BLOCK_DATA.ordinal()];
                        long[] out = indices.readYLayered(meta, body, yLayerOffsetRef, bulkEnds[BLOCK_DATA.ordinal()], size, bits, ids);
                        bulkOffsets[BLOCK_DATA.ordinal()] = yLayerOffsetRef[0];
                        return out;
                    });
                    counts = file.blocks.count(paletteIds, indices.counts, size);
                    blockHistory.add(new BlockHistoryEntry(blocks, counts));
                }
                case DATA_PACKED, DATA_RUNS -> {
                    int size = readPalette(stream(BLOCK_PALETTES), file.blocks.states.length);
                    ReusableList<BlockState> palette = buffers.blockPalette;
                    palette.size = size;
                    for (int i = 0; i < size; i++) palette.elements[i] = file.blocks.states[paletteIds[i]];
                    blocks = Sections.blocks(palette, (bits, ids) -> readIndices(blockMode, SECTION_BLOCKS, size, bits, ids, BLOCK_DATA, BLOCK_RUN_VALUES, BLOCK_RUN_LENGTHS, true));
                    counts = file.blocks.count(paletteIds, indices.counts, size);
                    blockHistory.add(new BlockHistoryEntry(blocks, counts));
                }
                default -> throw new CorruptWorldException("Unknown block section mode " + blockMode);
            }
            return new TntSection(blocks, readBiomes(biomeMode, meta), counts.nonAir() == 0, counts);
        }

        private PalettedContainer.Data<Holder<Biome>> readBiomes(int mode, ByteReader meta) {
            if (mode == DATA_DEFAULT || mode == DATA_SINGLE) {
                if (mode == DATA_SINGLE) {
                    lastBiomeId = readId(stream(BIOME_PALETTES).readVarInt(), file.biomes.length);
                    lastBiome = file.singleBiome(lastBiomeId);
                }
                return lastBiome;
            }
            if (mode == DATA_REF) {
                int ref = meta.readVarInt();
                if (ref < 0 || ref >= biomeHistory.size()) throw new CorruptWorldException("Invalid biome section ref " + ref);
                return Sections.copy(biomeHistory.get(ref));
            }
            int size = readPalette(stream(BIOME_PALETTES), file.biomes.length);
            ReusableList<Holder<Biome>> palette = buffers.biomePalette;
            palette.size = size;
            for (int i = 0; i < size; i++) palette.elements[i] = file.biomes[paletteIds[i]];

            PalettedContainer.Data<Holder<Biome>> result;
            if (mode == BIOME_2D_PACKED || mode == BIOME_2D_RUNS) {
                int layerSize = file.biomeEntries == 64 ? 16 : SECTION_BLOCKS / 16;
                result = Sections.biomes(file.biomeRegistry, palette, (bits, ids) -> {
                    if (file.biomeEntries == Sections.BIOME_ENTRIES) {
                        long off = mode == BIOME_2D_PACKED ? advance(BIOME_DATA, PackedIndices.Decoder.packedBytes(layerSize, size)) : 0;
                        return indices.read2DBiomes(mode, body, off, stream(BIOME_RUN_VALUES), stream(BIOME_RUN_LENGTHS), size, bits, ids, file.biomeEntries);
                    }
                    int storedBits = Math.max(1, PackedIndices.ceilLog2(size));
                    long[] layerPacked = mode == BIOME_2D_RUNS
                            ? indices.readRuns(stream(BIOME_RUN_VALUES), stream(BIOME_RUN_LENGTHS), layerSize, size, storedBits, null)
                            : indices.readPacked(body, advance(BIOME_DATA, PackedIndices.Decoder.packedBytes(layerSize, size)), layerSize, size, storedBits, null, false);
                    int[] layer = new int[layerSize];
                    PaletteUtil.unpack(layer, layerPacked, storedBits);
                    int[] resized = new int[Sections.BIOME_ENTRIES];
                    if (layerSize == 256) {
                        for (int i = 0; i < resized.length; i++) {
                            int cx = (i & 3) << 2 | 2;
                            int cz = (i >> 2 & 3) << 2 | 2;
                            int val = layer[(cz << 4) | cx];
                            resized[i] = ids == null ? val : ids[val];
                        }
                    } else {
                        // 16-entry (4x4) -> 4096-entry (16x16x16)
                        for (int i = 0; i < resized.length; i++) {
                            int cx = (i & 15) >>> 2;
                            int cz = ((i >>> 4) & 15) >>> 2;
                            int val = layer[(cz << 2) | cx];
                            resized[i] = ids == null ? val : ids[val];
                        }
                    }
                    return PaletteUtil.pack(resized, bits);
                });
            } else {
                result = Sections.biomes(file.biomeRegistry, palette, (bits, ids) -> {
                    if (file.biomeEntries == Sections.BIOME_ENTRIES) {
                        return readIndices(mode, file.biomeEntries, size, bits, ids, BIOME_DATA, BIOME_RUN_VALUES, BIOME_RUN_LENGTHS, false);
                    }
                    int storedBits = Math.max(1, PackedIndices.ceilLog2(size));
                    int[] stored = new int[file.biomeEntries];
                    PaletteUtil.unpack(stored, readIndices(mode, file.biomeEntries, size, storedBits, null, BIOME_DATA, BIOME_RUN_VALUES, BIOME_RUN_LENGTHS, false), storedBits);
                    int[] resized = resizeBiomes(stored);
                    if (ids != null) for (int i = 0; i < resized.length; i++) resized[i] = ids[resized[i]];
                    return PaletteUtil.pack(resized, bits);
                });
            }
            biomeHistory.add(result);
            return result;
        }

        private long[] readIndices(int mode, int count, int paletteSize, int bits, int @Nullable [] ids,
                                   StreamType packed, StreamType runValues, StreamType runLengths, boolean needCounts) {
            if (mode == DATA_RUNS) return indices.readRuns(stream(runValues), stream(runLengths), count, paletteSize, bits, ids);
            return indices.readPacked(body, advance(packed, PackedIndices.Decoder.packedBytes(count, paletteSize)), count, paletteSize, bits, ids, needCounts);
        }

        private int readPalette(ByteReader stream, int tableSize) {
            int size = stream.readCount(1);
            if (size < 2 || size > SECTION_BLOCKS) throw new CorruptWorldException("Invalid palette size " + size);
            int last = -1;
            for (int i = 0; i < size; i++) {
                int delta = stream.readVarInt();
                if (delta < 0 || delta >= tableSize - last - 1) throw new CorruptWorldException("Invalid palette delta " + delta);
                last = last + 1 + delta;
                paletteIds[i] = last;
            }
            return size;
        }

        static int readId(int id, int tableSize) {
            if (id < 0 || id >= tableSize) throw new CorruptWorldException("Invalid palette id " + id);
            return id;
        }

        private static int[] resizeBiomes(int[] stored) {
            int[] resized = new int[Sections.BIOME_ENTRIES];
            boolean toBlocks = resized.length == SECTION_BLOCKS;
            for (int i = 0; i < resized.length; i++) {
                resized[i] = toBlocks
                        ? stored[i >> 10 << 4 | (i >> 6 & 3) << 2 | i >> 2 & 3]
                        : stored[(i >> 4 << 2 | 2) << 8 | ((i >> 2 & 3) << 2 | 2) << 4 | (i & 3) << 2 | 2];
            }
            return resized;
        }
    }
}
