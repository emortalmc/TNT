package dev.emortal.tnt.minestom;

import dev.emortal.tnt.core.format.*;
import dev.emortal.tnt.core.source.BytesTntSource;
import dev.emortal.tnt.core.source.FileTntSource;
import dev.emortal.tnt.core.source.TntSource;
import dev.emortal.tnt.core.util.CodecExecutors;
import dev.emortal.tnt.core.util.CoordConversion;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import net.minestom.server.instance.block.Block;
import org.jetbrains.annotations.Nullable;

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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;

/**
 * Reads TNT v2 files for Minestom. Supports parallel eager full-world decode, lazy on-demand single-group decode
 * (with automatic POSIX {@code mmap} on local filesystems), and zero-copy verbatim group transfer for incremental saves.
 */
public final class MinestomTntReader implements AutoCloseable {
    private static final int SMALL_WORLD_GROUPS = 16;
    private static final long STREAM_FILE_THRESHOLD = 32L << 20; // 32 MiB
    private static final boolean IS_WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    private static final int MIN_HEADER_SIZE = 6;
    private static final int MAX_HEADER_SIZE = MIN_HEADER_SIZE + 2 * 5;
    private static final long SHARED_TILE_SENTINEL = -2L;
    private static final int AIR_STATE_ID = Block.AIR.stateId();

    public static final class Group {
        final int chunks;
        final int minX;
        final int minZ;
        final byte @Nullable [] compactCoords;
        final int @Nullable [] fullXs;
        final int @Nullable [] fullZs;
        final int @Nullable [] streamSizes;
        final long firstFrameOffset;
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
    private final Long2LongOpenHashMap tileToGroup;
    private final @Nullable Long2IntOpenHashMap overflowChunkToGroup;
    final int[] blockStateIds;
    final int[] biomes;
    private final AtomicReferenceArray<TntSection> singleAirSections;
    final String[] strings;
    final NbtShape[] shapes;
    final TntDataConverter converter;

    private MinestomTntReader(@Nullable Arena arena, @Nullable MemorySegment file, @Nullable FileChannel fileChannel,
                              long fileSize, TntDataConverter converter, TntWorldAccess worldAccess) throws IOException {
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
        this.biomeEntries = 1 << (biomeBits * 3);
        this.seed = info.hasSeed() ? tables.readLong() : 0L;
        this.userData = tables.readBytes(tables.readCount(1));
        this.sidecarData = info.hasSidecar() ? tables.readBytes(tables.readCount(1)) : TntWorldAccess.EMPTY;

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
        if (offset != groupsEnd) {
            throw new CorruptWorldException("File has " + fileSize + " bytes instead of expected end " + offset);
        }
        this.tileToGroup = tiles;
        this.overflowChunkToGroup = overflow;

        int currentVersion = TntDataConverter.currentDataVersion();
        boolean convert = dataVersion < currentVersion;
        if (hasNumericBlocks) {
            this.blockStateIds = readBlockStatesWithNumericIds(tables, convert, currentVersion);
        } else {
            String[] blockNames = readPalette(tables, "minecraft:air");
            this.blockStateIds = resolveBlockStates(blockNames, convert, currentVersion);
        }

        String[] biomeNames = readPalette(tables, "minecraft:plains");
        int[] biomeIds = new int[biomeNames.length];
        for (int i = 0; i < biomeIds.length; i++) {
            String name = convert ? converter.convertBiome(biomeNames[i], dataVersion, currentVersion) : biomeNames[i];
            biomeIds[i] = worldAccess.getBiomeId(name);
        }
        this.biomes = biomeIds;
        this.singleAirSections = new AtomicReferenceArray<>(biomes.length);

        this.strings = new String[tables.readCount(1)];
        for (int i = 0; i < strings.length; i++) strings[i] = tables.readString();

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

    TntSection singleAirSection(int biomeTableId) {
        TntSection cached = singleAirSections.get(biomeTableId);
        if (cached == null) {
            cached = TntSection.single(AIR_STATE_ID, biomes[biomeTableId], MinestomGroupReader.TARGET_BIOME_DIM);
            singleAirSections.set(biomeTableId, cached);
        }
        return cached;
    }

    private int[] resolveBlockStates(String[] blockNames, boolean convert, int currentVersion) {
        int[] states = new int[blockNames.length];
        if (states.length > 64) {
            int workers = Math.min(CodecExecutors.SMALL_TASK_THREADS, (states.length + 63) / 64);
            int chunk = (states.length + workers - 1) / workers;
            CompletableFuture<?>[] tasks = new CompletableFuture[workers];
            for (int w = 0; w < workers; w++) {
                int start = w * chunk;
                int end = Math.min(states.length, start + chunk);
                tasks[w] = CompletableFuture.runAsync(() -> {
                    for (int i = start; i < end; i++) {
                        String name = blockNames[i];
                        states[i] = name.equals("minecraft:air") ? AIR_STATE_ID
                                : TntBlockStateCodec.parseStateId(convert ? converter.convertBlockState(name, dataVersion, currentVersion) : name);
                    }
                }, CodecExecutors.CODEC_EXECUTOR);
            }
            CodecExecutors.join(CompletableFuture.allOf(tasks));
            return states;
        }
        for (int i = 0; i < states.length; i++) {
            String name = blockNames[i];
            states[i] = name.equals("minecraft:air") ? AIR_STATE_ID
                    : TntBlockStateCodec.parseStateId(convert ? converter.convertBlockState(name, dataVersion, currentVersion) : name);
        }
        return states;
    }

    private int[] readBlockStatesWithNumericIds(ByteReader tables, boolean convert, int currentVersion) {
        long savedHash = tables.readLong();
        int totalSize = tables.readVarInt();
        int count = tables.readCount(3);
        if (totalSize <= 0 || totalSize > (1 << 16) || count > totalSize) {
            throw new CorruptWorldException("Invalid block palette");
        }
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
        if (!convert && dataVersion == currentVersion && savedHash == TntBlockStateCodec.registryHash()) {
            tables.skip(strByteLen);
            int[] states = new int[totalSize];
            Arrays.fill(states, AIR_STATE_ID);
            int maxState = Block.statesCount();
            for (int i = 0; i < count; i++) {
                int rid = regIds[i];
                int resolved = rid < maxState ? rid : AIR_STATE_ID;
                if (tableIds[i] == 0 && resolved != AIR_STATE_ID) throw new CorruptWorldException("Invalid block palette id 0");
                states[tableIds[i]] = resolved;
            }
            return states;
        }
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
                overflow.put(CoordConversion.chunkIndex(baseX + (b & 3), baseZ + (b >>> 2)), prevGroup);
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
        if (size <= 0 || size > (1 << 16)) throw new CorruptWorldException("Invalid palette size " + size);
        int count = tables.readCount(3);
        String[] sorted = new String[count];
        for (int i = 0; i < count; i++) sorted[i] = tables.readString();
        String[] names = new String[size];
        Arrays.fill(names, unused);
        for (int i = 0; i < count; i++) {
            int id = tables.readShort() & 0xFFFF;
            if (id >= size || (id == 0 && !sorted[i].equals(unused))) {
                throw new CorruptWorldException("Invalid palette id " + id);
            }
            names[id] = sorted[i];
        }
        return names;
    }

    private byte[] readExactBytes(long offset, int length) throws IOException {
        if (offset < 0 || length < 0 || offset + length > fileSize) {
            throw new CorruptWorldException("Unexpected end of file");
        }
        if (file != null) {
            return file.asSlice(offset, length).toArray(ValueLayout.JAVA_BYTE);
        }
        byte[] out = new byte[length];
        readChannelFully(fileChannel, ByteBuffer.wrap(out), offset);
        return out;
    }

    MemorySegment readRange(long offset, int length, MemorySegment scratch) {
        if (offset < 0 || length < 0 || offset + length > fileSize) {
            throw new CorruptWorldException("Unexpected end of file");
        }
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
        Frames.CachedDecompressor cached = compression != CompressionType.NONE ? Frames.borrowDecompressor() : null;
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

    public static void checkHeader(TntSource source) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(MIN_HEADER_SIZE);
        try (ReadableByteChannel channel = source.read()) {
            while (buffer.hasRemaining() && channel.read(buffer) >= 0) ;
        }
        if (buffer.hasRemaining()) throw new CorruptWorldException("Not a TNT world");
        readHeader(new ByteReader(buffer.array()));
    }

    private static HeaderInfo readHeader(ByteReader header) {
        if (Integer.reverseBytes(header.readInt()) != TntConstants.MAGIC) {
            throw new CorruptWorldException("Not a TNT world");
        }
        byte version = header.readByte();
        if (version != TntConstants.VERSION) {
            throw new CorruptWorldException("Unsupported TNT version " + version + ", expected " + TntConstants.VERSION);
        }
        int flags = header.readByte() & 0xFF;
        if ((flags & ~TntConstants.KNOWN_HEADER_FLAGS) != 0) {
            throw new CorruptWorldException("Unknown header flags " + flags);
        }
        CompressionType compression = CompressionType.fromId(flags & TntConstants.COMPRESSION_MASK);
        if (compression == null) throw new CorruptWorldException("Unknown compression type");
        return new HeaderInfo(
                compression,
                (flags & TntConstants.FLAG_FOOTER_TABLES) != 0,
                (flags & TntConstants.FLAG_SECTION_Y_ORDER) != 0,
                (flags & TntConstants.FLAG_HAS_SEED) != 0,
                (flags & TntConstants.FLAG_HAS_SIDECAR) != 0);
    }

    public static MinestomTntReader open(TntSource source) throws IOException {
        return open(source, TntDataConverter.DEFAULT, TntWorldAccess.DEFAULT, false);
    }

    public static MinestomTntReader open(TntSource source, boolean preferStreaming) throws IOException {
        return open(source, TntDataConverter.DEFAULT, TntWorldAccess.DEFAULT, preferStreaming);
    }

    public static MinestomTntReader open(TntSource source, TntDataConverter converter,
                                         TntWorldAccess worldAccess, boolean preferStreaming) throws IOException {
        if (source instanceof BytesTntSource bytesSource) {
            byte[] data = bytesSource.bytes();
            Arena arena = Arena.ofShared();
            try {
                MemorySegment segment = arena.allocate(Math.max(data.length, 1));
                if (data.length > 0) segment.copyFrom(MemorySegment.ofArray(data));
                return new MinestomTntReader(arena, segment.asSlice(0, data.length).asReadOnly(), null, data.length, converter, worldAccess);
            } catch (Throwable e) {
                arena.close();
                throw e;
            }
        }
        ReadableByteChannel channel = source.read();
        if (channel instanceof FileChannel fc) {
            long size = fc.size();
            boolean localLazyMmap = preferStreaming && size > 0
                    && source instanceof FileTntSource fileSource
                    && isLocalPosixFile(fileSource.path());
            if (localLazyMmap) {
                Arena mmapArena = Arena.ofShared();
                try {
                    MemorySegment mapped = fc.map(FileChannel.MapMode.READ_ONLY, 0, size, mmapArena);
                    fc.close();
                    return new MinestomTntReader(mmapArena, mapped, null, size, converter, worldAccess);
                } catch (IOException | UnsupportedOperationException _) {
                    mmapArena.close();
                } catch (Throwable e) {
                    mmapArena.close();
                    fc.close();
                    throw e;
                }
            }
            if (preferStreaming || size > STREAM_FILE_THRESHOLD) {
                try {
                    return new MinestomTntReader(null, null, fc, size, converter, worldAccess);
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
            MemorySegment segment = arena.allocate(Math.max(size, 1));
            ByteBuffer buffer = segment.asSlice(0, size).asByteBuffer();
            while (buffer.hasRemaining()) {
                if (channel.read(buffer) < 0) {
                    throw new EOFException("Expected " + size + " bytes, got " + buffer.position());
                }
            }
            return new MinestomTntReader(arena, segment.asSlice(0, size).asReadOnly(), null, size, converter, worldAccess);
        } catch (Throwable e) {
            arena.close();
            throw e;
        }
    }

    private static boolean isLocalPosixFile(Path path) {
        if (IS_WINDOWS) return false;
        try {
            String type = Files.getFileStore(path).type().toLowerCase(Locale.ROOT);
            return !(type.startsWith("nfs") || type.startsWith("cifs") || type.startsWith("smb")
                    || type.startsWith("fuse") || type.equals("9p") || type.contains("sshfs")
                    || type.contains("ceph") || type.contains("gluster") || type.contains("lustre")
                    || type.contains("afs") || type.contains("davfs") || type.contains("ncpfs")
                    || type.contains("vboxsf") || type.contains("virtiofs") || type.contains("vmhgfs"));
        } catch (Throwable _) {
            return false;
        }
    }

    /** Reads an entire TNT world into memory in parallel */
    public static TntWorld read(TntSource source) throws IOException {
        return read(source, TntDataConverter.DEFAULT, TntWorldAccess.DEFAULT);
    }

    public static TntWorld read(Path path) throws IOException {
        return read(new FileTntSource(path), TntDataConverter.DEFAULT, TntWorldAccess.DEFAULT);
    }

    public static TntWorld read(byte[] bytes) throws IOException {
        return read(new BytesTntSource(bytes), TntDataConverter.DEFAULT, TntWorldAccess.DEFAULT);
    }

    public static TntWorld read(TntSource source, TntDataConverter converter, TntWorldAccess worldAccess) throws IOException {
        try (MinestomTntReader reader = open(source, converter, worldAccess, false)) {
            List<TntChunk> chunks = Collections.synchronizedList(new ArrayList<>(reader.chunkCount()));
            CodecExecutors.join(reader.decode(chunks::add));
            return new TntWorld(reader.minSection, reader.maxSection, reader.dataVersion,
                    reader.seed, reader.userData, reader.sidecarData, chunks);
        }
    }

    public CompletableFuture<Void> decode(Consumer<TntChunk> consumer) {
        if (groups.length == 0) return CompletableFuture.completedFuture(null);
        AtomicInteger next = new AtomicInteger();
        int threads = Math.min(groups.length, groups.length > SMALL_WORLD_GROUPS
                ? CodecExecutors.CODEC_THREADS : CodecExecutors.SMALL_TASK_THREADS);
        CompletableFuture<?>[] tasks = new CompletableFuture[threads];
        for (int i = 0; i < tasks.length; i++) {
            tasks[i] = CompletableFuture.runAsync(() -> {
                ioLock.readLock().lock();
                try {
                    if (closed) return;
                    try (MinestomGroupReader reader = new MinestomGroupReader(this)) {
                        for (int g; (g = next.getAndIncrement()) < groups.length; ) {
                            if (closed) return;
                            reader.read(groups[g], consumer);
                        }
                    }
                } catch (Throwable e) {
                    next.set(groups.length);
                    throw e;
                } finally {
                    ioLock.readLock().unlock();
                }
            }, CodecExecutors.CODEC_EXECUTOR);
        }
        return CompletableFuture.allOf(tasks);
    }

    /** Decodes a single group synchronously on the calling thread (for lazy on-demand chunk loading) */
    public void decodeGroup(int groupIndex, Consumer<TntChunk> consumer) {
        ioLock.readLock().lock();
        try {
            if (closed) return;
            try (MinestomGroupReader reader = new MinestomGroupReader(this)) {
                reader.read(groups[groupIndex], consumer);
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

    /** Zero-copy verbatim transfer of contiguous groups into {@code dst} */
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
