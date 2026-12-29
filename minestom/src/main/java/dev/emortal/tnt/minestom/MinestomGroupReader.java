package dev.emortal.tnt.minestom;

import dev.emortal.tnt.core.format.*;
import dev.emortal.tnt.core.util.CodecExecutors;
import dev.emortal.tnt.core.util.LightArrays;
import dev.emortal.tnt.core.util.PaletteUtil;
import dev.hallock.zstd.ZstdDecompressionContext;
import net.kyori.adventure.nbt.CompoundBinaryTag;
import net.minestom.server.instance.block.Block;
import net.minestom.server.instance.palette.Palette;
import org.jetbrains.annotations.Nullable;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static dev.emortal.tnt.core.format.StreamType.*;
import static dev.emortal.tnt.core.format.TntConstants.*;

/** Decodes TNT v2 chunk groups directly into Minestom-native {@link TntChunk}s, reusing per-thread scratch buffers. */
final class MinestomGroupReader implements AutoCloseable {
    private static final int MAX_RETAINED_VALUES_BYTES = 4 << 20;
    private static final int AIR_STATE_ID = Block.AIR.stateId();
    static final int TARGET_BIOME_DIM = Palette.BIOME_DIMENSION;
    static final int TARGET_BIOME_ENTRIES = TARGET_BIOME_DIM * TARGET_BIOME_DIM * TARGET_BIOME_DIM;

    private final MinestomTntReader file;
    private final int sectionCount;
    private final @Nullable Frames.CachedDecompressor cachedDecompressor;
    private final @Nullable ZstdDecompressionContext context;
    private final Buffers buffers;
    private final boolean borrowedVirtualBuffers;
    private final PackedIndices.Decoder indices;
    private final int[] paletteIds;

    private MemorySegment body = MemorySegment.NULL;
    private final ByteReader[] streams = new ByteReader[COUNT];
    private final long[] bulkOffsets = new long[COUNT];
    private final long[] bulkEnds = new long[COUNT];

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

        void closeNative() {
            if (bodyArena != null) {
                bodyArena.close();
                bodyArena = null;
                body = MemorySegment.NULL;
            }
            if (compressedArena != null) {
                compressedArena.close();
                compressedArena = null;
                compressed = MemorySegment.NULL;
            }
        }
    }

    private static final int MAX_VIRTUAL_BUFFER_POOL = 16;
    private static final ThreadLocal<Buffers> BUFFERS = ThreadLocal.withInitial(Buffers::new);
    private static final ConcurrentLinkedQueue<Buffers> VIRTUAL_BUFFER_POOL = new ConcurrentLinkedQueue<>();
    private static final AtomicInteger VIRTUAL_BUFFER_COUNT = new AtomicInteger();

    private static Buffers borrowBuffers() {
        if (Thread.currentThread().isVirtual()) {
            Buffers b = VIRTUAL_BUFFER_POOL.poll();
            if (b != null) {
                VIRTUAL_BUFFER_COUNT.decrementAndGet();
                return b;
            }
            return new Buffers();
        }
        return BUFFERS.get();
    }

    private static void returnBuffers(Buffers b, boolean virtual) {
        if (b.values.length > MAX_RETAINED_VALUES_BYTES) {
            b.values = new byte[0];
        }
        b.trimLargeNative();
        if (virtual) {
            if (VIRTUAL_BUFFER_COUNT.get() < MAX_VIRTUAL_BUFFER_POOL) {
                VIRTUAL_BUFFER_COUNT.incrementAndGet();
                VIRTUAL_BUFFER_POOL.offer(b);
            } else {
                b.closeNative();
            }
        }
    }

    MinestomGroupReader(MinestomTntReader file) {
        this.file = file;
        this.sectionCount = file.maxSection - file.minSection + 1;
        this.borrowedVirtualBuffers = Thread.currentThread().isVirtual();
        this.buffers = borrowBuffers();
        this.indices = buffers.indices;
        this.paletteIds = buffers.paletteIds;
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
        returnBuffers(buffers, borrowedVirtualBuffers);
    }

    private ByteReader stream(StreamType type) {
        return streams[type.ordinal()];
    }

    void read(MinestomTntReader.Group group, Consumer<TntChunk> consumer) {
        decompress(group);
        readGroup(group, consumer);
        for (ByteReader stream : streams) {
            if (stream != null && stream.remaining() != 0) {
                throw new CorruptWorldException("Chunk group has data left over");
            }
        }
        for (int i = FIRST_BULK; i <= LAST_BULK; i++) {
            if (bulkOffsets[i] != bulkEnds[i]) {
                throw new CorruptWorldException("Chunk group has data left over");
            }
        }
    }

    private void readGroup(MinestomTntReader.Group group, Consumer<TntChunk> consumer) {
        int chunkCount = group.chunks();
        int[] xs = group.chunkXs();
        int[] zs = group.chunkZs();
        if (xs == null || zs == null) throw new CorruptWorldException("Missing spatial coordinates");

        ByteReader meta = stream(SECTION_META);
        int groupFlags = meta.readByte() & 0xFF;
        if ((groupFlags & ~GROUP_FLAGS_KNOWN) != 0) {
            throw new CorruptWorldException("Unknown group flags " + groupFlags);
        }
        boolean paethHm = (groupFlags & GROUP_FLAG_PAETH_HEIGHTMAP) != 0;
        boolean hasStructures = (groupFlags & GROUP_FLAG_HAS_STRUCTURES) != 0;
        boolean hmV2 = (groupFlags & GROUP_FLAG_HM_V2) != 0;

        int[] chunkFlags = new int[chunkCount];
        int[] heightmapMasks = new int[chunkCount];
        ByteReader header = stream(CHUNKS);
        for (int c = 0; c < chunkCount; c++) {
            int f = header.readByte() & 0xFF;
            int hm = header.readByte() & 0xFF;
            if ((f & ~CHUNK_FLAGS_KNOWN) != 0 || (hm >> HEIGHTMAP_TYPES) != 0) {
                throw new CorruptWorldException("Unknown chunk flags");
            }
            chunkFlags[c] = f;
            heightmapMasks[c] = hm;
        }

        // Skip Paper-specific sparse POI / default BE position lists (kept format-exact)
        for (int c = 0; c < chunkCount; c++) {
            if ((chunkFlags[c] & CHUNK_SPARSE_POI) != 0) skipDeltaPositions(meta);
            if ((chunkFlags[c] & CHUNK_SPARSE_DEFAULT_BE) != 0) skipDeltaPositions(meta);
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

        AdventureNbtReader nbt = new AdventureNbtReader(file.shapes, file.strings, streams);
        int[] prevChunkHm0 = {0};
        for (int c = 0; c < chunkCount; c++) {
            int flags = chunkFlags[c];
            int hmMask = heightmapMasks[c];
            long[][] heightmaps = hmMask == 0 ? null : readHeightmaps(hmMask, meta, paethHm, hmV2, prevChunkHm0);
            List<TntBlockEntity> blockEntities = (flags & CHUNK_BLOCK_ENTITIES) != 0 ? readBlockEntities(nbt) : List.of();
            List<TntEntity> entities = (flags & CHUNK_ENTITIES) != 0 ? readEntities(nbt) : List.of();
            List<TntTick> blockTicks = List.of();
            List<TntTick> fluidTicks = List.of();
            if ((flags & CHUNK_TICKS) != 0) {
                blockTicks = readTicks(xs[c], zs[c], true);
                fluidTicks = readTicks(xs[c], zs[c], false);
            }
            CompoundBinaryTag persistentData = (flags & CHUNK_PERSISTENT_DATA) != 0 ? nbt.readCompound() : null;
            byte[] userData = TntWorldAccess.EMPTY;
            if ((flags & CHUNK_USER_DATA) != 0) userData = stream(USER_DATA).readBytes(stream(OBJECTS).readVarInt());
            TntChunkStructures structures = (structFlags != null && structFlags[c] != 0)
                    ? readStructures(xs[c], zs[c], structFlags[c], nbt) : null;
            consumer.accept(new TntChunk(xs[c], zs[c], allSections[c], allBlockLight[c], allSkyLight[c],
                    heightmaps, blockEntities, entities, blockTicks, fluidTicks, persistentData, userData, structures));
        }
    }

    private static void skipDeltaPositions(ByteReader meta) {
        int count = meta.readCount(1);
        for (int i = 0; i < count; i++) meta.readSignedVarInt();
    }

    private TntChunkStructures readStructures(int chunkX, int chunkZ, int structMask, AdventureNbtReader nbt) {
        ByteReader objects = stream(OBJECTS);
        Map<String, CompoundBinaryTag> starts = Map.of();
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
        return new TntChunkStructures(starts, refs);
    }

    private void decompress(MinestomTntReader.Group group) {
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
            int hdrLimit = Math.min(group.size(), 4 + COUNT * 5);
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
            int grown = buffers.values.length == 0
                    ? Math.max(valuesSize, 64 << 10)
                    : Math.max(valuesSize, buffers.values.length << 1);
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
            case LIGHT_DARK -> LightArrays.DARK;
            case LIGHT_FULL -> LightArrays.FULL;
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
                yield history.get(ref);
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

    private long[][] readHeightmaps(int mask, ByteReader meta, boolean paeth, boolean hmV2, int[] prevChunkHm0) {
        ByteReader stream = stream(HEIGHTMAPS);
        int height = sectionCount * 16;
        int bits = PackedIndices.ceilLog2(height + 1);
        long[][] heightmaps = new long[HEIGHTMAP_TYPES][];
        int[] first = null;
        for (int type = 0; type < HEIGHTMAP_TYPES; type++) {
            if ((mask & (1 << type)) == 0) continue;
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
                        predicted = CodecExecutors.paeth(left, up, upLeft);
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
            heightmaps[type] = PaletteUtil.pack(values, bits);
        }
        return heightmaps;
    }

    private int y(int position) {
        int y = position >>> 8;
        if (y >= sectionCount * 16) throw new CorruptWorldException("Invalid position");
        return y + file.minSection * 16;
    }

    private boolean isOutdated() {
        return file.dataVersion < TntDataConverter.currentDataVersion();
    }

    private List<TntBlockEntity> readBlockEntities(AdventureNbtReader nbt) {
        ByteReader objects = stream(OBJECTS);
        int count = objects.readCount(2);
        List<TntBlockEntity> blockEntities = new ArrayList<>(count);
        int position = 0;
        for (int i = 0; i < count; i++) {
            position += objects.readSignedVarInt();
            int id = objects.readVarInt();
            TntBlockEntity data = new TntBlockEntity(
                    position & 15, y(position), (position >> 4) & 15,
                    nbt.string(id >>> 1),
                    (id & 1) == 0 ? null : nbt.readCompound());
            if (isOutdated()) {
                data = file.converter.convertBlockEntity(data, file.dataVersion, TntDataConverter.currentDataVersion());
            }
            blockEntities.add(data);
        }
        return blockEntities;
    }

    private List<TntEntity> readEntities(AdventureNbtReader nbt) {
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
            CompoundBinaryTag data = nbt.readCompound();
            if (isOutdated()) data = file.converter.convertEntity(data, file.dataVersion, TntDataConverter.currentDataVersion());
            entities.add(new TntEntity(x, y, z, yaw, pitch, data));
        }
        return entities;
    }

    private List<TntTick> readTicks(int chunkX, int chunkZ, boolean isBlock) {
        ByteReader objects = stream(OBJECTS);
        int count = objects.readCount(4);
        if (count == 0) return List.of();
        List<TntTick> ticks = new ArrayList<>(count);
        int baseX = chunkX << 4;
        int baseZ = chunkZ << 4;
        int curVer = TntDataConverter.currentDataVersion();
        for (int i = 0; i < count; i++) {
            int position = objects.readVarInt();
            int strId = objects.readVarInt();
            if (strId < 0 || strId >= file.strings.length) throw new CorruptWorldException("Invalid tick string id");
            String name = file.strings[strId];
            if (isBlock && isOutdated()) name = file.converter.convertBlock(name, file.dataVersion, curVer);
            int delay = objects.readSignedVarInt();
            byte priority = objects.readByte();
            ticks.add(new TntTick(baseX + (position & 15), y(position), baseZ + ((position >> 4) & 15), name, delay, priority));
        }
        return ticks;
    }

    private record BlockPart(int singleStateId, int @Nullable [] palette, long @Nullable [] data, int bits, int nonAirCount) {
    }

    private record BiomePart(int singleBiomeId, int @Nullable [] palette, long @Nullable [] data, int bits) {
    }

    private final class SectionReader {
        private int lastBiomeTableId = 0;
        private int lastBiomeId = file.biomes[0];
        private final List<BlockPart> blockHistory = new ArrayList<>();
        private final List<BiomePart> biomeHistory = new ArrayList<>();
        private final long[] yLayerOffsetRef = new long[1];

        TntSection read(int blockMode, int biomeMode, ByteReader meta) {
            if (blockMode == DATA_DEFAULT && (biomeMode == DATA_DEFAULT || biomeMode == DATA_SINGLE)) {
                if (biomeMode == DATA_SINGLE) {
                    lastBiomeTableId = readId(stream(BIOME_PALETTES).readVarInt(), file.biomes.length);
                    lastBiomeId = file.biomes[lastBiomeTableId];
                }
                return file.singleAirSection(lastBiomeTableId);
            }

            BlockPart blk = readBlocks(blockMode, meta);
            BiomePart bio = readBiomes(biomeMode, meta);
            return new TntSection(
                    blk.singleStateId, blk.palette, blk.data, blk.bits, blk.nonAirCount,
                    bio.singleBiomeId, bio.palette, bio.data, bio.bits, TARGET_BIOME_DIM);
        }

        private BlockPart readBlocks(int blockMode, ByteReader meta) {
            return switch (blockMode) {
                case DATA_DEFAULT -> new BlockPart(AIR_STATE_ID, null, null, 0, 0);
                case DATA_SINGLE -> {
                    int id = readId(stream(BLOCK_PALETTES).readVarInt(), file.blockStateIds.length);
                    int stateId = file.blockStateIds[id];
                    yield new BlockPart(stateId, null, null, 0, stateId == AIR_STATE_ID ? 0 : SECTION_BLOCKS);
                }
                case DATA_REF -> {
                    int ref = meta.readVarInt();
                    if (ref < 0 || ref >= blockHistory.size()) throw new CorruptWorldException("Invalid block section ref " + ref);
                    yield blockHistory.get(ref);
                }
                case BLOCK_Y_LAYERED -> {
                    int size = readPalette(stream(BLOCK_PALETTES), file.blockStateIds.length);
                    int[] pal = new int[size];
                    int airPalIdx = -1;
                    for (int i = 0; i < size; i++) {
                        int st = file.blockStateIds[paletteIds[i]];
                        pal[i] = st;
                        if (st == AIR_STATE_ID && airPalIdx < 0) airPalIdx = i;
                    }
                    int targetBits = Math.max(Palette.BLOCK_PALETTE_MIN_BITS, PackedIndices.ceilLog2(size));
                    yLayerOffsetRef[0] = bulkOffsets[BLOCK_DATA.ordinal()];
                    long[] packed = indices.readYLayered(meta, body, yLayerOffsetRef, bulkEnds[BLOCK_DATA.ordinal()], size, targetBits, null);
                    bulkOffsets[BLOCK_DATA.ordinal()] = yLayerOffsetRef[0];
                    int nonAir = airPalIdx >= 0 ? SECTION_BLOCKS - indices.counts[airPalIdx] : SECTION_BLOCKS;
                    BlockPart part = new BlockPart(-1, pal, packed, targetBits, nonAir);
                    blockHistory.add(part);
                    yield part;
                }
                case DATA_PACKED, DATA_RUNS -> {
                    int size = readPalette(stream(BLOCK_PALETTES), file.blockStateIds.length);
                    int[] pal = new int[size];
                    int airPalIdx = -1;
                    for (int i = 0; i < size; i++) {
                        int st = file.blockStateIds[paletteIds[i]];
                        pal[i] = st;
                        if (st == AIR_STATE_ID && airPalIdx < 0) airPalIdx = i;
                    }
                    int targetBits = Math.max(Palette.BLOCK_PALETTE_MIN_BITS, PackedIndices.ceilLog2(size));
                    long[] packed = readIndices(blockMode, SECTION_BLOCKS, size, targetBits, BLOCK_DATA, BLOCK_RUN_VALUES, BLOCK_RUN_LENGTHS, true);
                    int nonAir = airPalIdx >= 0 ? SECTION_BLOCKS - indices.counts[airPalIdx] : SECTION_BLOCKS;
                    BlockPart part = new BlockPart(-1, pal, packed, targetBits, nonAir);
                    blockHistory.add(part);
                    yield part;
                }
                default -> throw new CorruptWorldException("Unknown block section mode " + blockMode);
            };
        }

        private BiomePart readBiomes(int mode, ByteReader meta) {
            if (mode == DATA_DEFAULT || mode == DATA_SINGLE) {
                if (mode == DATA_SINGLE) {
                    lastBiomeTableId = readId(stream(BIOME_PALETTES).readVarInt(), file.biomes.length);
                    lastBiomeId = file.biomes[lastBiomeTableId];
                }
                return new BiomePart(lastBiomeId, null, null, 0);
            }
            if (mode == DATA_REF) {
                int ref = meta.readVarInt();
                if (ref < 0 || ref >= biomeHistory.size()) throw new CorruptWorldException("Invalid biome section ref " + ref);
                return biomeHistory.get(ref);
            }

            int size = readPalette(stream(BIOME_PALETTES), file.biomes.length);
            int[] pal = new int[size];
            for (int i = 0; i < size; i++) pal[i] = file.biomes[paletteIds[i]];
            int targetBits = Math.max(Palette.BIOME_PALETTE_MIN_BITS, PackedIndices.ceilLog2(size));

            long[] packed;
            if (mode == BIOME_2D_PACKED || mode == BIOME_2D_RUNS) {
                int layerSize = file.biomeEntries == 64 ? 16 : SECTION_BLOCKS / 16;
                if (file.biomeEntries == TARGET_BIOME_ENTRIES) {
                    long off = mode == BIOME_2D_PACKED ? advance(BIOME_DATA, PackedIndices.Decoder.packedBytes(layerSize, size)) : 0;
                    packed = indices.read2DBiomes(mode, body, off, stream(BIOME_RUN_VALUES), stream(BIOME_RUN_LENGTHS),
                            size, targetBits, null, file.biomeEntries);
                } else {
                    int storedBits = Math.max(1, PackedIndices.ceilLog2(size));
                    long[] layerPacked = mode == BIOME_2D_RUNS
                            ? indices.readRuns(stream(BIOME_RUN_VALUES), stream(BIOME_RUN_LENGTHS), layerSize, size, storedBits, null)
                            : indices.readPacked(body, advance(BIOME_DATA, PackedIndices.Decoder.packedBytes(layerSize, size)),
                            layerSize, size, storedBits, null, false);
                    int[] layer = new int[layerSize];
                    PaletteUtil.unpack(layer, layerPacked, storedBits);
                    int[] resized = new int[TARGET_BIOME_ENTRIES];
                    if (layerSize == 256) {
                        // 16x16 -> 4x4x4
                        for (int i = 0; i < resized.length; i++) {
                            int cx = ((i & 3) << 2) | 2;
                            int cz = (((i >> 2) & 3) << 2) | 2;
                            resized[i] = layer[(cz << 4) | cx];
                        }
                    } else {
                        // 4x4 -> 16x16x16
                        for (int i = 0; i < resized.length; i++) {
                            int cx = (i & 15) >>> 2;
                            int cz = ((i >>> 4) & 15) >>> 2;
                            resized[i] = layer[(cz << 2) | cx];
                        }
                    }
                    packed = PaletteUtil.pack(resized, targetBits);
                }
            } else {
                if (file.biomeEntries == TARGET_BIOME_ENTRIES) {
                    packed = readIndices(mode, file.biomeEntries, size, targetBits, BIOME_DATA, BIOME_RUN_VALUES, BIOME_RUN_LENGTHS, false);
                } else {
                    int storedBits = Math.max(1, PackedIndices.ceilLog2(size));
                    int[] stored = new int[file.biomeEntries];
                    PaletteUtil.unpack(stored, readIndices(mode, file.biomeEntries, size, storedBits, BIOME_DATA, BIOME_RUN_VALUES, BIOME_RUN_LENGTHS, false), storedBits);
                    int[] resized = resizeBiomes(stored);
                    packed = PaletteUtil.pack(resized, targetBits);
                }
            }

            BiomePart part = new BiomePart(-1, pal, packed, targetBits);
            biomeHistory.add(part);
            return part;
        }

        private long[] readIndices(int mode, int count, int paletteSize, int bits,
                                   StreamType packed, StreamType runValues, StreamType runLengths, boolean needCounts) {
            if (mode == DATA_RUNS) {
                return indices.readRuns(stream(runValues), stream(runLengths), count, paletteSize, bits, null);
            }
            return indices.readPacked(body, advance(packed, PackedIndices.Decoder.packedBytes(count, paletteSize)),
                    count, paletteSize, bits, null, needCounts);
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

        private static int readId(int id, int tableSize) {
            if (id < 0 || id >= tableSize) throw new CorruptWorldException("Invalid palette id " + id);
            return id;
        }

        private static int[] resizeBiomes(int[] stored) {
            int[] resized = new int[TARGET_BIOME_ENTRIES];
            boolean toBlocks = resized.length == SECTION_BLOCKS;
            for (int i = 0; i < resized.length; i++) {
                resized[i] = toBlocks
                        ? stored[((i >> 10) << 4) | (((i >> 6) & 3) << 2) | ((i >> 2) & 3)]
                        : stored[(((i >> 4) << 2 | 2) << 8) | ((((i >> 2) & 3) << 2 | 2) << 4) | ((i & 3) << 2 | 2)];
            }
            return resized;
        }
    }
}
