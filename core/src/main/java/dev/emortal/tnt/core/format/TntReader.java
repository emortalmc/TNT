package dev.emortal.tnt.core.format;

import dev.emortal.tnt.core.source.BytesTntSource;
import dev.emortal.tnt.core.source.TntSource;
import dev.emortal.tnt.core.util.BlockStateStrings;
import dev.emortal.tnt.core.util.CoordConversion;
import dev.emortal.tnt.core.util.TaskFutures;
import dev.emortal.tnt.core.world.Sections;
import dev.emortal.tnt.core.world.TntChunk;
import dev.emortal.tnt.core.world.TntDataConverter;
import dev.emortal.tnt.core.world.TntSection;
import dev.emortal.tnt.core.world.TntWorld;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import net.minecraft.core.DefaultedRegistry;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.material.Fluid;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.SeekableByteChannel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;

/**
 * Reads TNT v2 format. Opening only reads what is shared by all chunks; groups can then be decoded in parallel
 * or individually on demand (for lazy chunk loading). Supports both in-memory reading (small eager worlds) and
 * positional {@link FileChannel} streaming (lazy worlds and multi-gigabyte files > 2 GiB with zero mmap SIGBUS risk).
 */
public final class TntReader implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(TntReader.class);
    private static final int SMALL_WORLD_GROUPS = 16;
    /** Files larger than this always stream via FileChannel rather than copying the whole file into off-heap RAM */
    private static final long STREAM_FILE_THRESHOLD = 32L << 20; // 32 MiB
    private static final boolean IS_WINDOWS = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
    /** Magic, version, header flags byte */
    private static final int MIN_HEADER_SIZE = 6;
    private static final int MAX_HEADER_SIZE = MIN_HEADER_SIZE + 2 * 5;
    private static final long SHARED_TILE_SENTINEL = -2L;
    private static final Object MISSING_TICK_TYPE = new Object();

    /**
     * Compact group metadata. For Morton-tiled groups (dx < 16, dz < 16), coordinates are packed into 1 byte per chunk
     * and frame lengths are stored in a single flat {@code int[]} to keep memory tiny even with 100k+ groups.
     */
    public static final class Group {
        final int chunks;
        final int minX;
        final int minZ;
        final byte @Nullable [] compactCoords;
        final int @Nullable [] fullXs;
        final int @Nullable [] fullZs;
        final int @Nullable [] streamSizes;
        final long firstFrameOffset;
        /** Interleaved [rawSize0, compressedSize0, rawSize1, compressedSize1, ...] */
        final int[] frameSizes;
        final int totalCompressedSize;
        final int size;

        Group(int chunks, int minX, int minZ, byte @Nullable [] compactCoords,
              int @Nullable [] fullXs, int @Nullable [] fullZs,
              int @Nullable [] streamSizes, long firstFrameOffset, int[] frameSizes, int totalCompressedSize, int size) {
            this.chunks = chunks;
            this.minX = minX;
            this.minZ = minZ;
            this.compactCoords = compactCoords;
            this.fullXs = fullXs;
            this.fullZs = fullZs;
            this.streamSizes = streamSizes;
            this.firstFrameOffset = firstFrameOffset;
            this.frameSizes = frameSizes;
            this.totalCompressedSize = totalCompressedSize;
            this.size = size;
        }

        public int chunks() {
            return chunks;
        }

        public int @Nullable [] chunkXs() {
            if (fullXs != null) return fullXs;
            if (compactCoords == null) return null;
            int[] xs = new int[chunks];
            for (int i = 0; i < chunks; i++) xs[i] = minX + (compactCoords[i] & 0x0F);
            return xs;
        }

        public int @Nullable [] chunkZs() {
            if (fullZs != null) return fullZs;
            if (compactCoords == null) return null;
            int[] zs = new int[chunks];
            for (int i = 0; i < chunks; i++) zs[i] = minZ + ((compactCoords[i] >>> 4) & 0x0F);
            return zs;
        }

        public int chunkX(int i) {
            return fullXs != null ? fullXs[i] : minX + (compactCoords[i] & 0x0F);
        }

        public int chunkZ(int i) {
            return fullZs != null ? fullZs[i] : minZ + ((compactCoords[i] >>> 4) & 0x0F);
        }

        public int @Nullable [] streamSizes() {
            return streamSizes;
        }

        public long firstFrameOffset() {
            return firstFrameOffset;
        }

        public int frameCount() {
            return frameSizes.length >>> 1;
        }

        public int frameRawSize(int i) {
            return frameSizes[i << 1];
        }

        public int frameCompressedSize(int i) {
            return frameSizes[(i << 1) | 1];
        }

        public int[] rawFrameSizes() {
            int count = frameCount();
            int[] raw = new int[count];
            for (int i = 0; i < count; i++) raw[i] = frameSizes[i << 1];
            return raw;
        }

        public int totalCompressedSize() {
            return totalCompressedSize;
        }

        public int size() {
            return size;
        }
    }

    private record Frame(long offset, int compressedSize, int size) {
    }

    private record HeaderInfo(CompressionType compression, boolean footerTables,
                              boolean sectionYOrder, boolean hasSeed, boolean hasSidecar) {
    }

    private final @Nullable Arena arena;
    final @Nullable MemorySegment file;
    private final @Nullable FileChannel fileChannel;
    private final ReentrantReadWriteLock ioLock = new ReentrantReadWriteLock();
    private volatile boolean closed;
    private final long fileSize;
    final CompressionType compression;
    final boolean sectionYOrder;
    final boolean compactGroups;
    final int dataVersion;
    final int minSection;
    final int maxSection;
    final int biomeEntries;
    private final long seed;
    private final byte[] userData;
    private final byte[] sidecarData;
    private final Group[] groups;
    /**
     * Compact 4x4 tile spatial index: tileKey(cx >> 2, cz >> 2) -> (groupIndex << 16) | bitmask16.
     * Uses ~15x less RAM than a per-chunk map on large Morton-tiled worlds. Tiles split across multiple groups
     * store SHARED_TILE_SENTINEL (-2L) and fall back to {@link #overflowChunkToGroup}.
     */
    private final Long2LongOpenHashMap tileToGroup;
    private final @Nullable Long2IntOpenHashMap overflowChunkToGroup;
    final BlockTable blocks;
    final Holder<Biome>[] biomes;
    private final AtomicReferenceArray<PalettedContainer.Data<Holder<Biome>>> singleBiomes;
    private final AtomicReferenceArray<TntSection> singleAirSections;
    final Registry<Biome> biomeRegistry;
    final String[] strings;
    private final AtomicReferenceArray<Object> resolvedTickBlocks;
    private final AtomicReferenceArray<Object> resolvedTickFluids;
    final NbtShape[] shapes;
    final TntDataConverter converter;

    private TntReader(@Nullable Arena arena, @Nullable MemorySegment file, @Nullable FileChannel fileChannel,
                      long fileSize, TntDataConverter converter) throws IOException {
        this.arena = arena;
        this.file = file;
        this.fileChannel = fileChannel;
        this.fileSize = fileSize;
        this.converter = converter;

        int headerSize = (int) Math.min(fileSize, MAX_HEADER_SIZE);
        if (headerSize < MIN_HEADER_SIZE) throw new CorruptWorldException("Not a TNT world");
        ByteReader header = new ByteReader(readExactBytes(0, headerSize));
        HeaderInfo info = readHeader(header);
        this.compression = info.compression();
        this.sectionYOrder = info.sectionYOrder();

        ByteReader tables;
        long groupsStart;
        long groupsEnd;
        if (info.footerTables()) {
            if (fileSize < MIN_HEADER_SIZE + TntConstants.FOOTER_TRAILER_SIZE) {
                throw new CorruptWorldException("Truncated TNT footer");
            }
            long trailerPos = fileSize - TntConstants.FOOTER_TRAILER_SIZE;
            byte[] trailerBytes = readExactBytes(trailerPos, TntConstants.FOOTER_TRAILER_SIZE);
            ByteBuffer tb = ByteBuffer.wrap(trailerBytes).order(ByteOrder.LITTLE_ENDIAN);
            long tablesOffset = tb.getLong(0);
            int tablesSize = tb.getInt(8);
            int compressedTablesSize = tb.getInt(12);
            if (tablesOffset < MIN_HEADER_SIZE || tablesOffset > trailerPos || compressedTablesSize < 0
                    || tablesOffset + compressedTablesSize != trailerPos) {
                throw new CorruptWorldException("Invalid TNT footer offsets");
            }
            tables = new ByteReader(readFrame(new Frame(tablesOffset, compressedTablesSize, tablesSize)));
            groupsStart = MIN_HEADER_SIZE;
            groupsEnd = tablesOffset;
        } else {
            int tablesSize = header.readVarInt();
            int compressedTablesSize = header.readVarInt();
            tables = new ByteReader(readFrame(new Frame(header.position(), compressedTablesSize, tablesSize)));
            groupsStart = (long) header.position() + compressedTablesSize;
            groupsEnd = fileSize;
        }

        this.dataVersion = tables.readVarInt();
        this.minSection = tables.readByte();
        this.maxSection = tables.readByte();
        if (maxSection < minSection) throw new CorruptWorldException("Invalid world height");
        int biomeByte = tables.readByte() & 0xFF;
        int biomeBits = biomeByte & 0x0F;
        boolean hasNumericBlocks = (biomeByte & TntConstants.TABLE_FLAG_NUMERIC_BLOCKS) != 0;
        this.compactGroups = (biomeByte & TntConstants.TABLE_FLAG_COMPACT_GROUPS) != 0;
        if (biomeBits != 2 && biomeBits != 4) throw new CorruptWorldException("Invalid biome resolution");
        this.biomeEntries = 1 << biomeBits * 3;
        this.seed = info.hasSeed() ? tables.readLong() : 0L;
        this.userData = tables.readBytes(tables.readCount(1));
        this.sidecarData = info.hasSidecar() ? tables.readBytes(tables.readCount(1)) : new byte[0];

        int groupCount = tables.readCount(1);
        this.groups = new Group[groupCount];
        Long2LongOpenHashMap tiles = new Long2LongOpenHashMap(Math.max(16, groupCount));
        tiles.defaultReturnValue(-1L);
        Long2IntOpenHashMap overflow = null;

        long offset = groupsStart;
        for (int i = 0; i < groups.length; i++) {
            Group g = compactGroups ? readCompactGroup(tables, offset) : readGroup(tables, offset);
            groups[i] = g;
            overflow = indexGroupSpatial(g, i, tiles, overflow);
            offset += g.totalCompressedSize;
        }
        if (offset != groupsEnd) throw new CorruptWorldException("File has " + fileSize + " bytes instead of expected end " + offset);
        this.tileToGroup = tiles;
        this.overflowChunkToGroup = overflow;

        int currentVersion = TntDataConverter.currentDataVersion();
        boolean convert = dataVersion < currentVersion;
        BlockState[] states;
        if (hasNumericBlocks) {
            states = readBlockStatesWithNumericIds(tables, convert, currentVersion);
        } else {
            String[] blockNames = readPalette(tables, "minecraft:air");
            states = resolveBlockStates(blockNames, convert, currentVersion);
        }
        this.blocks = new BlockTable(states);

        this.biomeRegistry = MinecraftServer.getServer().registryAccess().lookupOrThrow(Registries.BIOME);
        String[] biomeNames = readPalette(tables, "minecraft:plains");
        @SuppressWarnings("unchecked")
        Holder<Biome>[] biomes = new Holder[biomeNames.length];
        for (int i = 0; i < biomes.length; i++) {
            biomes[i] = parseBiome(convert ? converter.convertBiome(biomeNames[i], dataVersion, currentVersion) : biomeNames[i]);
        }
        this.biomes = biomes;
        this.singleBiomes = new AtomicReferenceArray<>(biomes.length);
        this.singleAirSections = new AtomicReferenceArray<>(biomes.length);

        this.strings = new String[tables.readCount(1)];
        for (int i = 0; i < strings.length; i++) strings[i] = tables.readString();
        this.resolvedTickBlocks = new AtomicReferenceArray<>(strings.length);
        this.resolvedTickFluids = new AtomicReferenceArray<>(strings.length);
        this.shapes = new NbtShape[tables.readCount(1)];
        for (int i = 0; i < shapes.length; i++) {
            byte[] types = tables.readBytes(tables.readCount(2));
            String[] names = new String[types.length];
            for (int j = 0; j < names.length; j++) {
                int name = tables.readVarInt();
                if (name < 0 || name >= strings.length) throw new CorruptWorldException("Invalid tag name");
                names[j] = strings[name];
            }
            shapes[i] = new NbtShape(types, names);
        }
        if (tables.remaining() != 0) throw new CorruptWorldException("Tables have data left over");
    }

    private @Nullable Long2IntOpenHashMap indexGroupSpatial(Group g, int groupIdx, Long2LongOpenHashMap tiles,
                                                            @Nullable Long2IntOpenHashMap overflow) {
        int n = g.chunks;
        if (n == 0) return overflow;
        int tx0 = g.chunkX(0) >> 2;
        int tz0 = g.chunkZ(0) >> 2;
        boolean singleTile = true;
        int mask = 0;
        for (int c = 0; c < n; c++) {
            int cx = g.chunkX(c);
            int cz = g.chunkZ(c);
            if ((cx >> 2) != tx0 || (cz >> 2) != tz0) {
                singleTile = false;
                break;
            }
            int bit = 1 << ((cx & 3) | ((cz & 3) << 2));
            if ((mask & bit) != 0) throw new CorruptWorldException("Chunk " + cx + " " + cz + " exists twice");
            mask |= bit;
        }
        if (singleTile) {
            long tKey = CoordConversion.chunkIndex(tx0, tz0);
            long existing = tiles.get(tKey);
            if (existing == -1L) {
                tiles.put(tKey, ((long) groupIdx << 16) | (mask & 0xFFFFL));
                return overflow;
            }
            return promoteTileToOverflow(tKey, existing, g, groupIdx, tiles, overflow);
        }

        for (int c = 0; c < n; c++) {
            int cx = g.chunkX(c);
            int cz = g.chunkZ(c);
            long tKey = CoordConversion.chunkIndex(cx >> 2, cz >> 2);
            int bit = 1 << ((cx & 3) | ((cz & 3) << 2));
            long existing = tiles.get(tKey);
            if (existing == -1L) {
                tiles.put(tKey, ((long) groupIdx << 16) | (bit & 0xFFFFL));
            } else if (existing == SHARED_TILE_SENTINEL) {
                overflow = ensureOverflow(overflow);
                if (overflow.put(CoordConversion.chunkIndex(cx, cz), groupIdx) != -1) {
                    throw new CorruptWorldException("Chunk " + cx + " " + cz + " exists twice");
                }
            } else if ((int) (existing >>> 16) == groupIdx) {
                if ((existing & bit) != 0) throw new CorruptWorldException("Chunk " + cx + " " + cz + " exists twice");
                tiles.put(tKey, existing | (bit & 0xFFFFL));
            } else {
                overflow = spillPreviousTileOwner(tKey, existing, tiles, overflow);
                if (overflow.put(CoordConversion.chunkIndex(cx, cz), groupIdx) != -1) {
                    throw new CorruptWorldException("Chunk " + cx + " " + cz + " exists twice");
                }
            }
        }
        return overflow;
    }

    private Long2IntOpenHashMap promoteTileToOverflow(long tKey, long existing, Group g, int groupIdx,
                                                      Long2LongOpenHashMap tiles, @Nullable Long2IntOpenHashMap overflow) {
        if (existing != SHARED_TILE_SENTINEL) {
            overflow = spillPreviousTileOwner(tKey, existing, tiles, overflow);
        } else {
            overflow = ensureOverflow(overflow);
        }
        for (int c = 0; c < g.chunks; c++) {
            int cx = g.chunkX(c);
            int cz = g.chunkZ(c);
            if (overflow.put(CoordConversion.chunkIndex(cx, cz), groupIdx) != -1) {
                throw new CorruptWorldException("Chunk " + cx + " " + cz + " exists twice");
            }
        }
        return overflow;
    }

    private Long2IntOpenHashMap spillPreviousTileOwner(long tKey, long existing, Long2LongOpenHashMap tiles,
                                                       @Nullable Long2IntOpenHashMap overflow) {
        overflow = ensureOverflow(overflow);
        int prevGroup = (int) (existing >>> 16);
        int prevMask = (int) (existing & 0xFFFFL);
        int baseX = CoordConversion.chunkX(tKey) << 2;
        int baseZ = CoordConversion.chunkZ(tKey) << 2;
        for (int b = 0; b < 16; b++) {
            if ((prevMask & (1 << b)) != 0) {
                int px = baseX + (b & 3);
                int pz = baseZ + (b >>> 2);
                overflow.put(CoordConversion.chunkIndex(px, pz), prevGroup);
            }
        }
        tiles.put(tKey, SHARED_TILE_SENTINEL);
        return overflow;
    }

    private static Long2IntOpenHashMap ensureOverflow(@Nullable Long2IntOpenHashMap overflow) {
        if (overflow == null) {
            overflow = new Long2IntOpenHashMap(64);
            overflow.defaultReturnValue(-1);
        }
        return overflow;
    }

    private BlockState[] resolveBlockStates(String[] blockNames, boolean convert, int currentVersion) {
        BlockState[] states = new BlockState[blockNames.length];
        if (states.length > 64) {
            int workers = Math.min(TaskFutures.SMALL_TASK_THREADS, (states.length + 63) / 64);
            int chunk = (states.length + workers - 1) / workers;
            CompletableFuture<?>[] tasks = new CompletableFuture[workers];
            for (int w = 0; w < workers; w++) {
                int start = w * chunk;
                int end = Math.min(states.length, start + chunk);
                tasks[w] = CompletableFuture.runAsync(() -> {
                    for (int i = start; i < end; i++) {
                        String name = blockNames[i];
                        states[i] = name.equals("minecraft:air") ? Blocks.AIR.defaultBlockState()
                                : BlockStateStrings.parse(convert ? converter.convertBlockState(name, dataVersion, currentVersion) : name);
                    }
                }, TaskFutures.CODEC_EXECUTOR);
            }
            TaskFutures.join(CompletableFuture.allOf(tasks));
            return states;
        }

        for (int i = 0; i < states.length; i++) {
            String name = blockNames[i];
            states[i] = name.equals("minecraft:air") ? Blocks.AIR.defaultBlockState()
                    : BlockStateStrings.parse(convert ? converter.convertBlockState(name, dataVersion, currentVersion) : name);
        }
        return states;
    }

    private BlockState[] readBlockStatesWithNumericIds(ByteReader tables, boolean convert, int currentVersion) {
        long savedHash = tables.readLong();
        int totalSize = tables.readVarInt();
        int count = tables.readCount(3);
        if (totalSize <= 0 || totalSize > 1 << 16 || count > totalSize) throw new CorruptWorldException("Invalid block palette");
        int[] regIds = new int[count];
        for (int i = 0; i < count; i++) {
            int rid = tables.readVarInt();
            if (rid < 0) throw new CorruptWorldException("Invalid block registry id " + rid);
            regIds[i] = rid;
        }
        int[] tableIds = new int[count];
        for (int i = 0; i < count; i++) {
            int tid = Short.toUnsignedInt(tables.readShort());
            if (tid >= totalSize) throw new CorruptWorldException("Invalid block palette id " + tid);
            tableIds[i] = tid;
        }
        int strByteLen = tables.readCount(1);
        if (!convert && dataVersion == currentVersion && savedHash == BlockStateStrings.registryHash()) {
            tables.skip(strByteLen);
            BlockState air = Blocks.AIR.defaultBlockState();
            BlockState[] states = new BlockState[totalSize];
            Arrays.fill(states, air);
            for (int i = 0; i < count; i++) {
                BlockState st = Block.BLOCK_STATE_REGISTRY.byId(regIds[i]);
                if (tableIds[i] == 0 && st != null && !st.isAir()) throw new CorruptWorldException("Invalid block palette id 0");
                states[tableIds[i]] = st != null ? st : air;
            }
            return states;
        }
        // Fallback: parse strings when server version or registry layout differs
        String[] blockNames = new String[totalSize];
        Arrays.fill(blockNames, "minecraft:air");
        int endPos = tables.position() + strByteLen;
        for (int i = 0; i < count; i++) {
            String name = tables.readString();
            if (tableIds[i] == 0 && !name.equals("minecraft:air")) throw new CorruptWorldException("Invalid block palette id 0");
            blockNames[tableIds[i]] = name;
        }
        if (tables.position() != endPos) throw new CorruptWorldException("Block fallback strings length mismatch");
        return resolveBlockStates(blockNames, convert, currentVersion);
    }

    private static Group readCompactGroup(ByteReader tables, long offset) {
        int coordMode = tables.readByte() & 0xFF;
        int chunks;
        int minX;
        int minZ;
        byte[] compactCoords = null;
        int[] fullXs = null;
        int[] fullZs = null;
        if (coordMode == 0) {
            minX = tables.readSignedVarInt();
            minZ = tables.readSignedVarInt();
            int mask16 = Short.toUnsignedInt(tables.readShort());
            chunks = Integer.bitCount(mask16);
            compactCoords = new byte[chunks];
            int k = 0;
            for (int bit = 0; bit < 16; bit++) {
                if ((mask16 & (1 << bit)) != 0) {
                    compactCoords[k++] = (byte) ((bit & 3) | ((bit >>> 2) << 4));
                }
            }
        } else if (coordMode == 1) {
            minX = tables.readSignedVarInt();
            minZ = tables.readSignedVarInt();
            long mask64 = tables.readLong();
            chunks = Long.bitCount(mask64);
            compactCoords = new byte[chunks];
            int k = 0;
            for (int bit = 0; bit < 64; bit++) {
                if ((mask64 & (1L << bit)) != 0) {
                    compactCoords[k++] = (byte) ((bit & 7) | ((bit >>> 3) << 4));
                }
            }
        } else if (coordMode == 3) {
            chunks = tables.readCount(1);
            minX = tables.readSignedVarInt();
            minZ = tables.readSignedVarInt();
            compactCoords = tables.readBytes(chunks);
        } else if (coordMode == 2) {
            chunks = tables.readCount(2);
            minX = tables.readSignedVarInt();
            minZ = tables.readSignedVarInt();
            if (chunks > tables.remaining() / 2) throw new CorruptWorldException("Invalid chunk count");
            fullXs = new int[chunks];
            fullZs = new int[chunks];
            for (int i = 0; i < chunks; i++) {
                fullXs[i] = minX + tables.readVarInt();
                fullZs[i] = minZ + tables.readVarInt();
            }
        } else {
            throw new CorruptWorldException("Unknown compact coord mode " + coordMode);
        }
        int frameCount = tables.readCount(2);
        int[] frameSizes = new int[frameCount * 2];
        long totalRaw = 0;
        long totalComp = 0;
        for (int i = 0; i < frameCount; i++) {
            int rawSize = tables.readVarInt();
            int compSize = tables.readVarInt();
            if (rawSize < 0 || compSize < 0) throw new CorruptWorldException("Invalid compact chunk group");
            frameSizes[i << 1] = rawSize;
            frameSizes[(i << 1) | 1] = compSize;
            totalRaw += rawSize;
            totalComp += compSize;
        }
        if (totalRaw > TntConstants.MAX_FRAME_SIZE || totalComp > Integer.MAX_VALUE || chunks > totalRaw) {
            throw new CorruptWorldException("Invalid compact chunk group");
        }
        return new Group(chunks, minX, minZ, compactCoords, fullXs, fullZs, null, offset, frameSizes, (int) totalComp, (int) totalRaw);
    }

    private static Group readGroup(ByteReader tables, long offset) {
        int chunks = tables.readVarInt();
        if (chunks < 0) throw new CorruptWorldException("Invalid chunk count");
        int minX = tables.readSignedVarInt();
        int minZ = tables.readSignedVarInt();
        if (chunks > tables.remaining() / 2) throw new CorruptWorldException("Invalid spatial chunk count");
        byte[] compactCoords = new byte[chunks];
        int[] fullXs = null;
        int[] fullZs = null;
        for (int i = 0; i < chunks; i++) {
            int dx = tables.readVarInt();
            int dz = tables.readVarInt();
            if (fullXs == null && (dx >= 16 || dz >= 16 || dx < 0 || dz < 0)) {
                fullXs = new int[chunks];
                fullZs = new int[chunks];
                for (int j = 0; j < i; j++) {
                    fullXs[j] = minX + (compactCoords[j] & 0x0F);
                    fullZs[j] = minZ + ((compactCoords[j] >>> 4) & 0x0F);
                }
                compactCoords = null;
            }
            if (fullXs != null) {
                fullXs[i] = minX + dx;
                fullZs[i] = minZ + dz;
            } else {
                compactCoords[i] = (byte) (dx | (dz << 4));
            }
        }
        int[] streamSizes = new int[StreamType.COUNT];
        long size = 0;
        for (int i = 0; i < StreamType.COUNT; i++) {
            streamSizes[i] = tables.readVarInt();
            if (streamSizes[i] < 0) throw new CorruptWorldException("Invalid stream size");
            size += streamSizes[i];
        }
        int frameCount = tables.readCount(2);
        int[] frameSizes = new int[frameCount * 2];
        long frameSize = 0;
        long totalComp = 0;
        for (int i = 0; i < frameCount; i++) {
            int rawSize = tables.readVarInt();
            int compressedSize = tables.readVarInt();
            if (rawSize < 0 || compressedSize < 0) throw new CorruptWorldException("Invalid frame size");
            frameSizes[i << 1] = rawSize;
            frameSizes[(i << 1) | 1] = compressedSize;
            frameSize += rawSize;
            totalComp += compressedSize;
        }
        if (size != frameSize || size > TntConstants.MAX_FRAME_SIZE || totalComp > Integer.MAX_VALUE || chunks > size) {
            throw new CorruptWorldException("Invalid chunk group");
        }
        return new Group(chunks, minX, minZ, compactCoords, fullXs, fullZs, streamSizes, offset, frameSizes, (int) totalComp, (int) size);
    }

    private static String[] readPalette(ByteReader tables, String unused) {
        int size = tables.readVarInt();
        if (size <= 0 || size > 1 << 16) throw new CorruptWorldException("Invalid palette size " + size);
        int count = tables.readCount(3);
        String[] sorted = new String[count];
        for (int i = 0; i < count; i++) sorted[i] = tables.readString();
        String[] names = new String[size];
        Arrays.fill(names, unused);
        for (int i = 0; i < count; i++) {
            int id = tables.readShort() & 0xFFFF;
            if (id >= size || id == 0 && !sorted[i].equals(unused)) throw new CorruptWorldException("Invalid palette id " + id);
            names[id] = sorted[i];
        }
        return names;
    }

    private Holder<Biome> parseBiome(String name) {
        Identifier identifier = Identifier.tryParse(name);
        Holder<Biome> biome = identifier == null ? null : biomeRegistry.get(identifier).orElse(null);
        if (biome != null) return biome;
        LOGGER.warn("Unknown biome, using plains instead: {}", name);
        return biomeRegistry.getOrThrow(Biomes.PLAINS);
    }

    /** Shared by all sections that only have this biome */
    PalettedContainer.Data<Holder<Biome>> singleBiome(int id) {
        PalettedContainer.Data<Holder<Biome>> single = singleBiomes.get(id);
        if (single == null) singleBiomes.set(id, single = Sections.singleBiome(biomeRegistry, biomes[id]));
        return single;
    }

    /** Cached resolution of a block tick type by string-table id (avoids Identifier/Optional allocs per tick) */
    @Nullable Block resolveTickBlock(int strId) {
        if (strId < 0 || strId >= strings.length) throw new CorruptWorldException("Invalid string id");
        Object cached = resolvedTickBlocks.get(strId);
        if (cached != null) return cached == MISSING_TICK_TYPE ? null : (Block) cached;
        String name = strings[strId];
        int currentVersion = TntDataConverter.currentDataVersion();
        if (dataVersion < currentVersion) name = converter.convertBlock(name, dataVersion, currentVersion);
        Block resolved = resolveFromRegistry(BuiltInRegistries.BLOCK, name);
        resolvedTickBlocks.set(strId, resolved != null ? resolved : MISSING_TICK_TYPE);
        return resolved;
    }

    /** Cached resolution of a fluid tick type by string-table id (avoids Identifier/Optional allocs per tick) */
    @Nullable Fluid resolveTickFluid(int strId) {
        if (strId < 0 || strId >= strings.length) throw new CorruptWorldException("Invalid string id");
        Object cached = resolvedTickFluids.get(strId);
        if (cached != null) return cached == MISSING_TICK_TYPE ? null : (Fluid) cached;
        Fluid resolved = resolveFromRegistry(BuiltInRegistries.FLUID, strings[strId]);
        resolvedTickFluids.set(strId, resolved != null ? resolved : MISSING_TICK_TYPE);
        return resolved;
    }

    private static <T> @Nullable T resolveFromRegistry(DefaultedRegistry<T> registry, String name) {
        Identifier key = Identifier.tryParse(name);
        if (key == null) return null;
        return registry.containsKey(key) ? registry.getValue(key) : null;
    }

    /** Shared immutable TntSection for all-air sections with a single biome (eliminates ~50k+ allocations on 64x64 worlds) */
    TntSection singleAirSection(int biomeId) {
        TntSection cached = singleAirSections.get(biomeId);
        if (cached == null) {
            BlockTable.Single air = blocks.single(0);
            cached = new TntSection(air.blocks(), singleBiome(biomeId), air.counts().nonAir() == 0, air.counts());
            singleAirSections.set(biomeId, cached);
        }
        return cached;
    }

    private byte[] readExactBytes(long offset, int length) throws IOException {
        if (offset < 0 || length < 0 || offset + length > fileSize) throw new CorruptWorldException("Unexpected end of file");
        if (file != null) {
            return file.asSlice(offset, length).toArray(ValueLayout.JAVA_BYTE);
        }
        byte[] out = new byte[length];
        readChannelFully(fileChannel, ByteBuffer.wrap(out), offset);
        return out;
    }

    MemorySegment readRange(long offset, int length, MemorySegment scratch) {
        if (offset < 0 || length < 0 || offset + length > fileSize) throw new CorruptWorldException("Unexpected end of file");
        if (file != null) {
            return file.asSlice(offset, length);
        }
        MemorySegment slice = scratch.asSlice(0, length);
        try {
            readChannelFully(fileChannel, slice.asByteBuffer(), offset);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return slice;
    }

    private static void readChannelFully(FileChannel channel, ByteBuffer buffer, long position) throws IOException {
        long pos = position;
        while (buffer.hasRemaining()) {
            int n = channel.read(buffer, pos);
            if (n < 0) throw new EOFException("Unexpected EOF at offset " + pos);
            pos += n;
        }
    }

    private byte[] readFrame(Frame frame) throws IOException {
        if (frame.size > TntConstants.MAX_FRAME_SIZE) throw new CorruptWorldException("Tables are too big");
        if (frame.size < 0 || frame.compressedSize < 0 || frame.offset + frame.compressedSize > fileSize) {
            throw new CorruptWorldException("Unexpected end of file");
        }
        Frames.CachedDecompressor cached = compression != CompressionType.NONE
                ? Frames.borrowDecompressor() : null;
        try (Arena tmp = Arena.ofConfined()) {
            dev.hallock.zstd.ZstdDecompressionContext context = cached != null ? cached.prepare(compression) : null;
            MemorySegment compressed;
            if (file != null) {
                compressed = file.asSlice(frame.offset, frame.compressedSize);
            } else {
                compressed = tmp.allocate(Math.max(frame.compressedSize, 1)).asSlice(0, frame.compressedSize);
                if (frame.compressedSize > 0) readChannelFully(fileChannel, compressed.asByteBuffer(), frame.offset);
            }
            Frames.checkSize(compressed, frame.size, compression);
            MemorySegment output = tmp.allocate(Math.max(frame.size, 1));
            Frames.decompress(compressed, output.asSlice(0, frame.size), compression, context);
            return output.asSlice(0, frame.size).toArray(ValueLayout.JAVA_BYTE);
        } finally {
            if (cached != null) Frames.returnDecompressor(cached);
        }
    }

    /**
     * Cheap check for whether opening the world is worth trying
     *
     * @throws CorruptWorldException if it isn't a world this version can read
     */
    public static void checkHeader(TntSource source) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(MIN_HEADER_SIZE);
        try (ReadableByteChannel channel = source.read()) {
            while (buffer.hasRemaining() && channel.read(buffer) >= 0) ;
        }
        if (buffer.hasRemaining()) throw new CorruptWorldException("Not a TNT world");
        readHeader(new ByteReader(buffer.array()));
    }

    private static HeaderInfo readHeader(ByteReader header) {
        if (Integer.reverseBytes(header.readInt()) != TntConstants.MAGIC) throw new CorruptWorldException("Not a TNT world");
        byte version = header.readByte();
        if (version != TntConstants.VERSION) {
            throw new CorruptWorldException("Unsupported TNT version " + version + ", this plugin reads version " + TntConstants.VERSION);
        }
        int flags = header.readByte() & 0xFF;
        if ((flags & ~TntConstants.KNOWN_HEADER_FLAGS) != 0) throw new CorruptWorldException("Unknown header flags " + flags);
        CompressionType compression = CompressionType.fromId(flags & TntConstants.COMPRESSION_MASK);
        if (compression == null) throw new CorruptWorldException("Unknown compression type");
        boolean footerTables = (flags & TntConstants.FLAG_FOOTER_TABLES) != 0;
        boolean sectionYOrder = (flags & TntConstants.FLAG_SECTION_Y_ORDER) != 0;
        boolean hasSeed = (flags & TntConstants.FLAG_HAS_SEED) != 0;
        boolean hasSidecar = (flags & TntConstants.FLAG_HAS_SIDECAR) != 0;
        return new HeaderInfo(compression, footerTables, sectionYOrder, hasSeed, hasSidecar);
    }

    public static TntReader open(TntSource source) throws IOException {
        return open(source, TntDataConverter.DEFAULT, false);
    }

    /** @throws CorruptWorldException if it isn't a valid world */
    public static TntReader open(TntSource source, TntDataConverter converter) throws IOException {
        return open(source, converter, false);
    }

    /**
     * Opens a TNT world for reading. When {@code preferStreaming} is true (lazy mode), automatically uses read-only
     * memory mapping on local POSIX filesystems (avoiding syscalls and buffer copies) while falling back to positional
     * {@link FileChannel} reads on Windows, network/FUSE mounts, or non-file sources.
     */
    public static TntReader open(TntSource source, TntDataConverter converter, boolean preferStreaming) throws IOException {
        if (source instanceof BytesTntSource bytesSource) {
            byte[] data = bytesSource.bytes();
            Arena arena = Arena.ofShared();
            try {
                MemorySegment segment = arena.allocate(data.length);
                if (data.length > 0) segment.copyFrom(MemorySegment.ofArray(data));
                return new TntReader(arena, segment.asReadOnly(), null, data.length, converter);
            } catch (Throwable e) {
                arena.close();
                throw e;
            }
        }
        ReadableByteChannel channel = source.read();
        if (channel instanceof FileChannel fc) {
            long size = fc.size();
            boolean localLazyMmap = preferStreaming && size > 0
                    && source instanceof dev.emortal.tnt.core.source.FileTntSource fileSource
                    && isLocalPosixFile(fileSource.path());
            if (localLazyMmap) {
                Arena mmapArena = Arena.ofShared();
                try {
                    MemorySegment mapped = fc.map(FileChannel.MapMode.READ_ONLY, 0, size, mmapArena);
                    fc.close();
                    return new TntReader(mmapArena, mapped, null, size, converter);
                } catch (IOException | UnsupportedOperationException _) {
                    mmapArena.close();
                    // Fall through to positional FileChannel streaming
                } catch (Throwable e) {
                    mmapArena.close();
                    fc.close();
                    throw e;
                }
            }
            if (preferStreaming || size > STREAM_FILE_THRESHOLD) {
                try {
                    return new TntReader(null, null, fc, size, converter);
                } catch (Throwable e) {
                    fc.close();
                    throw e;
                }
            }
        }
        Arena arena = Arena.ofShared();
        try (channel) {
            long size = channel instanceof SeekableByteChannel seekable ? seekable.size() : source.size();
            if (size > Integer.MAX_VALUE) throw new CorruptWorldException("Non-seekable source exceeds 2 GiB");
            MemorySegment segment = arena.allocate(size);
            ByteBuffer buffer = segment.asByteBuffer();
            while (buffer.hasRemaining()) {
                if (channel.read(buffer) < 0) throw new EOFException("Expected " + size + " bytes, got " + buffer.position());
            }
            return new TntReader(arena, segment.asReadOnly(), null, size, converter);
        } catch (Throwable e) {
            arena.close();
            throw e;
        }
    }

    private static boolean isLocalPosixFile(java.nio.file.Path path) {
        if (IS_WINDOWS) return false;
        try {
            String type = java.nio.file.Files.getFileStore(path).type().toLowerCase(java.util.Locale.ROOT);
            if (type.startsWith("nfs") || type.startsWith("cifs") || type.startsWith("smb")
                    || type.startsWith("fuse") || type.equals("9p") || type.contains("sshfs")
                    || type.contains("ceph") || type.contains("gluster") || type.contains("lustre")
                    || type.contains("afs") || type.contains("davfs") || type.contains("ncpfs")
                    || type.contains("vboxsf") || type.contains("virtiofs") || type.contains("vmhgfs")) {
                return false;
            }
            return true;
        } catch (Throwable _) {
            return false;
        }
    }

    /** Reads the whole world into memory */
    public static TntWorld read(TntSource source) throws IOException {
        try (TntReader reader = open(source)) {
            List<TntChunk> chunks = Collections.synchronizedList(new ArrayList<>());
            TaskFutures.join(reader.decode(chunks::add));
            return new TntWorld(reader.minSection, reader.maxSection, reader.dataVersion, reader.userData, chunks);
        }
    }

    public CompletableFuture<Void> decode(Consumer<TntChunk> consumer) {
        return decode(consumer, true);
    }

    public CompletableFuture<Void> decode(Consumer<TntChunk> consumer, boolean keepPackedHeightmaps) {
        if (groups.length == 0) return CompletableFuture.completedFuture(null);
        AtomicInteger next = new AtomicInteger();
        CompletableFuture<?>[] tasks = new CompletableFuture[Math.min(groups.length, groups.length > SMALL_WORLD_GROUPS ? TaskFutures.CODEC_THREADS : TaskFutures.SMALL_TASK_THREADS)];
        for (int i = 0; i < tasks.length; i++) {
            tasks[i] = CompletableFuture.runAsync(() -> {
                ioLock.readLock().lock();
                try {
                    if (closed) return;
                    try (GroupReader reader = new GroupReader(this)) {
                        for (int group; (group = next.getAndIncrement()) < groups.length; ) {
                            if (closed) return;
                            reader.read(groups[group], consumer, keepPackedHeightmaps);
                        }
                    }
                } catch (Throwable e) {
                    next.set(groups.length);
                    throw e;
                } finally {
                    ioLock.readLock().unlock();
                }
            }, TaskFutures.CODEC_EXECUTOR);
        }
        return CompletableFuture.allOf(tasks);
    }

    /** Decodes a single group synchronously on the calling thread (used by lazy on-demand chunk loading) */
    public void decodeGroup(int groupIndex, Consumer<TntChunk> consumer) {
        decodeGroup(groupIndex, consumer, false);
    }

    public void decodeGroup(int groupIndex, Consumer<TntChunk> consumer, boolean keepPackedHeightmaps) {
        ioLock.readLock().lock();
        try {
            if (closed) return;
            try (GroupReader reader = new GroupReader(this)) {
                reader.read(groups[groupIndex], consumer, keepPackedHeightmaps);
            }
        } finally {
            ioLock.readLock().unlock();
        }
    }

    /** Returns the group index containing chunk (x, z), or -1 if absent */
    public int groupIndexOf(int chunkX, int chunkZ) {
        long entry = tileToGroup.get(CoordConversion.chunkIndex(chunkX >> 2, chunkZ >> 2));
        if (entry == -1L) return -1;
        if (entry == SHARED_TILE_SENTINEL) {
            return overflowChunkToGroup == null ? -1 : overflowChunkToGroup.get(CoordConversion.chunkIndex(chunkX, chunkZ));
        }
        int bit = 1 << ((chunkX & 3) | ((chunkZ & 3) << 2));
        return (entry & bit) != 0 ? (int) (entry >>> 16) : -1;
    }

    public int groupCount() {
        return groups.length;
    }

    public Group group(int index) {
        return groups[index];
    }

    /**
     * Transfers a contiguous byte range of verbatim groups directly into {@code dst} using kernel-space
     * {@link FileChannel#transferTo} when backed by a {@link FileChannel} (zero userspace copy / CoW reflink on Btrfs/XFS).
     */
    public long transferRangeTo(long offset, long length, FileChannel dst) throws IOException {
        ioLock.readLock().lock();
        try {
            if (closed) throw new IOException("Reader is closed");
            if (fileChannel != null) {
                long pos = offset;
                long rem = length;
                while (rem > 0) {
                    long moved = fileChannel.transferTo(pos, rem, dst);
                    if (moved <= 0) throw new EOFException("Short transferTo at " + pos);
                    pos += moved;
                    rem -= moved;
                }
                return length;
            }
            long pos = offset;
            long rem = length;
            while (rem > 0) {
                int chunk = (int) Math.min(rem, 1L << 24);
                ByteBuffer bb = file.asSlice(pos, chunk).asByteBuffer();
                while (bb.hasRemaining()) dst.write(bb);
                pos += chunk;
                rem -= chunk;
            }
            return length;
        } finally {
            ioLock.readLock().unlock();
        }
    }

    /**
     * Streams a group's raw compressed bytes directly into {@code output} using {@code copyBuf} with zero per-group
     * byte[][] allocations (supports multi-gigabyte incremental saves).
     */
    public void copyGroupBytesTo(int groupIndex, OutputStream output, byte[] copyBuf) throws IOException {
        ioLock.readLock().lock();
        try {
            if (closed) throw new IOException("Reader is closed");
            Group g = groups[groupIndex];
            long pos = g.firstFrameOffset;
            int remaining = g.totalCompressedSize;
            if (file != null) {
                while (remaining > 0) {
                    int take = Math.min(remaining, copyBuf.length);
                    MemorySegment.copy(file, ValueLayout.JAVA_BYTE, pos, copyBuf, 0, take);
                    output.write(copyBuf, 0, take);
                    pos += take;
                    remaining -= take;
                }
            } else {
                ByteBuffer bb = ByteBuffer.wrap(copyBuf);
                while (remaining > 0) {
                    int take = Math.min(remaining, copyBuf.length);
                    bb.position(0).limit(take);
                    readChannelFully(fileChannel, bb, pos);
                    output.write(copyBuf, 0, take);
                    pos += take;
                    remaining -= take;
                }
            }
        } finally {
            ioLock.readLock().unlock();
        }
    }

    public CompressionType compression() {
        return compression;
    }

    public boolean isSectionYOrder() {
        return sectionYOrder;
    }

    public int biomeEntries() {
        return biomeEntries;
    }

    public int minSection() {
        return minSection;
    }

    public int maxSection() {
        return maxSection;
    }

    public int dataVersion() {
        return dataVersion;
    }

    public long seed() {
        return seed;
    }

    public byte[] userData() {
        return userData;
    }

    public byte[] sidecarData() {
        return sidecarData;
    }

    public int chunkCount() {
        int chunks = 0;
        for (Group group : groups) chunks += group.chunks;
        return chunks;
    }

    @Override
    public void close() {
        ioLock.writeLock().lock();
        try {
            if (closed) return;
            closed = true;
            if (arena != null) arena.close();
            if (fileChannel != null) {
                try {
                    fileChannel.close();
                } catch (IOException ignored) {
                }
            }
        } finally {
            ioLock.writeLock().unlock();
        }
    }
}
