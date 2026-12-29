package dev.emortal.tnt.minestom;

import dev.emortal.tnt.core.format.*;
import dev.emortal.tnt.core.source.BytesTntSource;
import dev.emortal.tnt.core.source.FileTntSource;
import dev.emortal.tnt.core.source.TntSource;
import dev.emortal.tnt.core.util.CodecExecutors;
import net.minestom.server.instance.block.Block;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;

/**
 * Writes Minestom worlds in TNT v2 format with parallel group encoding, 2D Morton Z-order sorting,
 * compact footer framing, and zero-copy verbatim group transfer for incremental saves.
 */
public final class MinestomTntWriter {
    private static final int AIR_STATE_ID = Block.AIR.stateId();

    private final int minSection;
    private final int sectionCount;
    private final CompressionType compression;
    private final int compressionLevel;
    private boolean compactGroups = true;
    private final int maxGroupChunks;
    private final int biomeEntries;
    private final int plainsBiomeId;
    private long seed;
    private byte[] sidecarData = TntWorldAccess.EMPTY;
    private boolean releaseLightBuffers;
    private final Semaphore encodePermits;

    private record VerbatimRef(MinestomTntReader reader, int groupIndex) {
    }

    private record GroupSlot(@Nullable CompletableFuture<MinestomGroupWriter.EncodedGroup> encodedFuture,
                             @Nullable VerbatimRef verbatim) {
    }

    private final MinestomPaletteTable blocks;
    private final MinestomPaletteTable biomes;
    private final NbtTables nbt = new NbtTables();
    private final List<GroupSlot> groups = new ArrayList<>();
    private MinestomGroupWriter group;

    public MinestomTntWriter(int minSection, int maxSection, CompressionType compression, int compressionLevel) {
        this(minSection, maxSection, compression, compressionLevel, TntConstants.GROUP_CHUNKS, TntWorldAccess.DEFAULT);
    }

    public MinestomTntWriter(int minSection, int maxSection, CompressionType compression, int compressionLevel,
                             int maxGroupChunks, TntWorldAccess worldAccess) {
        this.minSection = minSection;
        this.sectionCount = maxSection - minSection + 1;
        this.compression = compression;
        this.compressionLevel = compressionLevel;
        this.maxGroupChunks = Math.max(1, maxGroupChunks);
        this.biomeEntries = MinestomGroupReader.TARGET_BIOME_ENTRIES;
        this.plainsBiomeId = worldAccess.getBiomeId("minecraft:plains");

        this.blocks = new MinestomPaletteTable(TntBlockStateCodec::toString, AIR_STATE_ID, Block.statesCount());
        this.biomes = new MinestomPaletteTable(worldAccess::getBiomeName, plainsBiomeId, Math.max(256, plainsBiomeId + 1));
        this.group = newGroup();
        this.encodePermits = new Semaphore(Math.max(2, CodecExecutors.CODEC_THREADS * 2));
    }

    public void setReleaseLightBuffers(boolean release) {
        this.releaseLightBuffers = release;
    }

    public void setSeed(long seed) {
        this.seed = seed;
    }

    public void setSidecarData(byte[] sidecarData) {
        this.sidecarData = sidecarData == null ? TntWorldAccess.EMPTY : sidecarData;
    }

    private MinestomGroupWriter newGroup() {
        return new MinestomGroupWriter(minSection, sectionCount, maxGroupChunks, compactGroups, biomeEntries, blocks, biomes, nbt);
    }

    public static void write(Path path, TntWorld world) throws IOException {
        write(new FileTntSource(path), world);
    }

    public static byte[] writeBytes(TntWorld world) throws IOException {
        return writeBytes(world, TntConstants.DEFAULT_COMPRESSION, TntConstants.DEFAULT_COMPRESSION_LEVEL,
                TntConstants.GROUP_CHUNKS, TntWorldAccess.DEFAULT);
    }

    public static byte[] writeBytes(TntWorld world, CompressionType compression, int compressionLevel,
                                    int groupSize, TntWorldAccess worldAccess) throws IOException {
        BytesTntSource out = new BytesTntSource();
        write(out, world, compression, compressionLevel, groupSize, worldAccess);
        return out.bytes();
    }

    public static void write(TntSource source, TntWorld world) throws IOException {
        write(source, world, TntConstants.DEFAULT_COMPRESSION, TntConstants.DEFAULT_COMPRESSION_LEVEL,
                TntConstants.GROUP_CHUNKS, TntWorldAccess.DEFAULT);
    }

    public static void write(TntSource source, TntWorld world, CompressionType compression, int compressionLevel,
                             int groupSize, TntWorldAccess worldAccess) throws IOException {
        MinestomTntWriter writer = new MinestomTntWriter(
                world.minSection(), world.maxSection(), compression, compressionLevel, groupSize, worldAccess);
        writer.setSeed(world.seed());
        writer.setSidecarData(world.sidecarData());
        List<TntChunk> chunks = new ArrayList<>(world.chunks());
        sortChunks(chunks);
        writer.addPalettes(chunks);
        for (TntChunk chunk : chunks) writer.add(chunk);
        writer.finish(source, world.userData());
    }

    public static void sortChunks(List<TntChunk> chunks) {
        chunks.sort(Comparator.comparingLong(c -> CodecExecutors.mortonOrderKey(c.x(), c.z())));
    }

    /** Seeds existing tables from a loaded TNT reader so unmodified groups can be copied byte-for-byte */
    public void seedForIncremental(MinestomTntReader base) {
        this.compactGroups = base.compactGroups;
        this.group = newGroup();
        this.seed = base.seed();
        this.sidecarData = base.sidecarData();
        blocks.seedExisting(base.blockStateIds);
        blocks.markAllUsedUpTo(base.blockStateIds.length);
        biomes.seedExisting(base.biomes);
        biomes.markAllUsedUpTo(base.biomes.length);
        nbt.seedExisting(base.strings, base.shapes);
    }

    /** Passes through an unmodified compressed group verbatim with zero heap copy until stream-out in finish() */
    public void addVerbatimGroupRef(MinestomTntReader baseReader, int groupIndex) {
        if (group.size() > 0) finishGroup();
        groups.add(new GroupSlot(null, new VerbatimRef(baseReader, groupIndex)));
    }

    public void addPalettes(Collection<TntChunk> chunks) {
        for (TntChunk chunk : chunks) {
            for (TntSection section : chunk.sections()) {
                if (section.isSingleBlock()) {
                    blocks.observe(section.singleBlockStateId());
                } else {
                    for (int st : section.blockPalette()) blocks.observe(st);
                }
                if (section.isSingleBiome()) {
                    biomes.observe(section.singleBiomeId());
                } else {
                    for (int b : section.biomePalette()) biomes.observe(b);
                }
            }
        }
        blocks.commitObserved();
        biomes.commitObserved();
    }

    public void add(TntChunk chunk) {
        if (chunk.isDefault(plainsBiomeId)) return;
        group.add(chunk);
        if (group.isFull()) finishGroup();
    }

    private void finishGroup() {
        MinestomGroupWriter finished = group;
        group = newGroup();
        finished.addPalettes();
        boolean relLight = this.releaseLightBuffers;
        encodePermits.acquireUninterruptibly();
        groups.add(new GroupSlot(
                CompletableFuture.supplyAsync(() -> {
                    try {
                        return finished.encode(compression, compressionLevel, relLight);
                    } finally {
                        encodePermits.release();
                    }
                }, CodecExecutors.CODEC_EXECUTOR),
                null));
    }

    public void finish(TntSource source, byte[] userData) throws IOException {
        if (group.size() > 0) finishGroup();
        finishFooter(source, userData == null ? TntWorldAccess.EMPTY : userData);
    }

    private void finishFooter(TntSource source, byte[] userData) throws IOException {
        ByteWriter header = new ByteWriter(8);
        header.writeInt(Integer.reverseBytes(TntConstants.MAGIC));
        header.writeByte(TntConstants.VERSION);
        header.writeByte(headerFlags());
        byte[] headerBytes = header.toByteArray();

        if (source.supportsChannelSave()) {
            source.saveChannel(channel -> {
                TntSource.writeAll(channel, headerBytes, 0, headerBytes.length);
                long offset = headerBytes.length;
                ByteWriter tableWriter = new ByteWriter(Math.max(4096, groups.size() * 64));
                writeTablesPrefix(tableWriter, userData, groups.size());

                int i = 0;
                while (i < groups.size()) {
                    GroupSlot slot = groups.get(i);
                    if (slot.verbatim() != null) {
                        VerbatimRef firstRef = slot.verbatim();
                        MinestomTntReader reader = firstRef.reader();
                        MinestomTntReader.Group firstG = reader.group(firstRef.groupIndex());
                        long rangeStart = firstG.firstFrameOffset();
                        long rangeLen = firstG.totalCompressedSize();
                        writeVerbatimGroupMeta(tableWriter, firstG, compactGroups);
                        groups.set(i, null);
                        i++;
                        while (i < groups.size()) {
                            GroupSlot nextSlot = groups.get(i);
                            if (nextSlot.verbatim() == null || nextSlot.verbatim().reader() != reader) break;
                            MinestomTntReader.Group nextG = reader.group(nextSlot.verbatim().groupIndex());
                            if (nextG.firstFrameOffset() != rangeStart + rangeLen) break;
                            rangeLen += nextG.totalCompressedSize();
                            writeVerbatimGroupMeta(tableWriter, nextG, compactGroups);
                            groups.set(i, null);
                            i++;
                        }
                        offset += reader.transferRangeTo(rangeStart, rangeLen, channel);
                    } else if (slot.encodedFuture() != null) {
                        groups.set(i, null);
                        i++;
                        MinestomGroupWriter.EncodedGroup g = CodecExecutors.join(slot.encodedFuture());
                        int[] compLens = new int[g.frames().length];
                        for (int f = 0; f < g.frames().length; f++) {
                            byte[] frame = g.frames()[f];
                            TntSource.writeAll(channel, frame, 0, frame.length);
                            offset += frame.length;
                            compLens[f] = frame.length;
                        }
                        writeEncodedGroupMeta(tableWriter, g, compLens, compactGroups);
                    } else {
                        i++;
                    }
                }

                blocks.writeWithNumericIds(tableWriter, TntBlockStateCodec.registryHash());
                biomes.write(tableWriter);
                writeNbtTables(tableWriter);

                byte[] tables = tableWriter.toByteArray();
                byte[] compressedTables = compressTables(tables);
                TntSource.writeAll(channel, compressedTables, 0, compressedTables.length);

                ByteWriter trailer = new ByteWriter(TntConstants.FOOTER_TRAILER_SIZE);
                trailer.writeLong(offset);
                trailer.writeInt(tables.length);
                trailer.writeInt(compressedTables.length);
                byte[] trailerBytes = trailer.toByteArray();
                TntSource.writeAll(channel, trailerBytes, 0, trailerBytes.length);
            });
            return;
        }

        source.save(output -> {
            output.write(headerBytes);
            long offset = headerBytes.length;
            byte[] copyBuf = new byte[256 << 10];

            ByteWriter tableWriter = new ByteWriter(Math.max(4096, groups.size() * 64));
            writeTablesPrefix(tableWriter, userData, groups.size());

            for (int i = 0; i < groups.size(); i++) {
                GroupSlot slot = groups.get(i);
                groups.set(i, null);
                if (slot.verbatim() != null) {
                    VerbatimRef ref = slot.verbatim();
                    MinestomTntReader.Group g = ref.reader().group(ref.groupIndex());
                    ref.reader().copyGroupBytesTo(ref.groupIndex(), output, copyBuf);
                    offset += g.totalCompressedSize();
                    writeVerbatimGroupMeta(tableWriter, g, compactGroups);
                } else if (slot.encodedFuture() != null) {
                    MinestomGroupWriter.EncodedGroup g = CodecExecutors.join(slot.encodedFuture());
                    int[] compLens = new int[g.frames().length];
                    for (int f = 0; f < g.frames().length; f++) {
                        byte[] frame = g.frames()[f];
                        output.write(frame);
                        offset += frame.length;
                        compLens[f] = frame.length;
                    }
                    writeEncodedGroupMeta(tableWriter, g, compLens, compactGroups);
                }
            }

            blocks.writeWithNumericIds(tableWriter, TntBlockStateCodec.registryHash());
            biomes.write(tableWriter);
            writeNbtTables(tableWriter);

            byte[] tables = tableWriter.toByteArray();
            byte[] compressedTables = compressTables(tables);
            output.write(compressedTables);

            ByteWriter trailer = new ByteWriter(TntConstants.FOOTER_TRAILER_SIZE);
            trailer.writeLong(offset);
            trailer.writeInt(tables.length);
            trailer.writeInt(compressedTables.length);
            output.write(trailer.toByteArray());
        });
    }

    private void writeTablesPrefix(ByteWriter writer, byte[] userData, int groupCount) {
        writer.writeVarInt(TntDataConverter.currentDataVersion());
        writer.writeByte(minSection);
        writer.writeByte(minSection + sectionCount - 1);
        int biomeBits = (Integer.numberOfTrailingZeros(biomeEntries) / 3) | TntConstants.TABLE_FLAG_NUMERIC_BLOCKS;
        if (compactGroups) biomeBits |= TntConstants.TABLE_FLAG_COMPACT_GROUPS;
        writer.writeByte(biomeBits);
        if (seed != 0L) writer.writeLong(seed);
        writer.writeVarInt(userData.length);
        writer.writeBytes(userData);
        if (sidecarData.length > 0) {
            writer.writeVarInt(sidecarData.length);
            writer.writeBytes(sidecarData);
        }
        writer.writeVarInt(groupCount);
    }

    private static void writeCompactCoords(ByteWriter writer, int n, int[] xs, int[] zs) {
        int minX = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        for (int i = 0; i < n; i++) {
            int cx = xs[i], cz = zs[i];
            if (cx < minX) minX = cx;
            if (cx > maxX) maxX = cx;
            if (cz < minZ) minZ = cz;
            if (cz > maxZ) maxZ = cz;
        }
        if (n == 0) {
            writer.writeByte(2);
            writer.writeVarInt(0);
            writer.writeSignedVarInt(0);
            writer.writeSignedVarInt(0);
            return;
        }
        boolean fit4 = (maxX - minX) < 4 && (maxZ - minZ) < 4;
        boolean fit8 = !fit4 && (maxX - minX) < 8 && (maxZ - minZ) < 8;
        if (fit4) {
            int mask16 = 0;
            int prevBit = -1;
            boolean inBitOrder = true;
            for (int i = 0; i < n; i++) {
                int bit = (xs[i] - minX) | ((zs[i] - minZ) << 2);
                if (bit <= prevBit) {
                    inBitOrder = false;
                    break;
                }
                prevBit = bit;
                mask16 |= (1 << bit);
            }
            if (inBitOrder) {
                writer.writeByte(0);
                writer.writeSignedVarInt(minX);
                writer.writeSignedVarInt(minZ);
                writer.writeShort(mask16);
                return;
            }
        } else if (fit8) {
            long mask64 = 0L;
            int prevBit = -1;
            boolean inBitOrder = true;
            for (int i = 0; i < n; i++) {
                int bit = (xs[i] - minX) | ((zs[i] - minZ) << 3);
                if (bit <= prevBit) {
                    inBitOrder = false;
                    break;
                }
                prevBit = bit;
                mask64 |= (1L << bit);
            }
            if (inBitOrder) {
                writer.writeByte(1);
                writer.writeSignedVarInt(minX);
                writer.writeSignedVarInt(minZ);
                writer.writeLong(mask64);
                return;
            }
        }
        if ((maxX - minX) < 16 && (maxZ - minZ) < 16) {
            writer.writeByte(3);
            writer.writeVarInt(n);
            writer.writeSignedVarInt(minX);
            writer.writeSignedVarInt(minZ);
            for (int i = 0; i < n; i++) writer.writeByte((xs[i] - minX) | ((zs[i] - minZ) << 4));
            return;
        }
        writer.writeByte(2);
        writer.writeVarInt(n);
        writer.writeSignedVarInt(minX);
        writer.writeSignedVarInt(minZ);
        for (int i = 0; i < n; i++) {
            writer.writeVarInt(xs[i] - minX);
            writer.writeVarInt(zs[i] - minZ);
        }
    }

    private static void writeVerbatimGroupMeta(ByteWriter writer, MinestomTntReader.Group g, boolean compact) {
        int n = g.chunks();
        if (compact) {
            int[] xs = g.chunkXs();
            int[] zs = g.chunkZs();
            writeCompactCoords(writer, n, xs != null ? xs : new int[0], zs != null ? zs : new int[0]);
            int fc = g.frameCount();
            writer.writeVarInt(fc);
            for (int f = 0; f < fc; f++) {
                writer.writeVarInt(g.frameRawSize(f));
                writer.writeVarInt(g.frameCompressedSize(f));
            }
            return;
        }
        writer.writeVarInt(n);
        int minX = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        for (int i = 0; i < n; i++) {
            int cx = g.chunkX(i);
            int cz = g.chunkZ(i);
            if (cx < minX) minX = cx;
            if (cz < minZ) minZ = cz;
        }
        if (n == 0) {
            minX = 0;
            minZ = 0;
        }
        writer.writeSignedVarInt(minX);
        writer.writeSignedVarInt(minZ);
        for (int i = 0; i < n; i++) {
            writer.writeVarInt(g.chunkX(i) - minX);
            writer.writeVarInt(g.chunkZ(i) - minZ);
        }
        int[] streamSizes = g.streamSizes();
        for (int s = 0; s < StreamType.COUNT; s++) writer.writeVarInt(streamSizes[s]);
        int fc = g.frameCount();
        writer.writeVarInt(fc);
        for (int f = 0; f < fc; f++) {
            writer.writeVarInt(g.frameRawSize(f));
            writer.writeVarInt(g.frameCompressedSize(f));
        }
    }

    private static void writeEncodedGroupMeta(ByteWriter writer, MinestomGroupWriter.EncodedGroup g, int[] compLens, boolean compact) {
        if (compact) {
            writeCompactCoords(writer, g.chunks(), g.chunkXs(), g.chunkZs());
            writer.writeVarInt(compLens.length);
            for (int f = 0; f < compLens.length; f++) {
                writer.writeVarInt(g.frameSizes()[f]);
                writer.writeVarInt(compLens[f]);
            }
            return;
        }
        writer.writeVarInt(g.chunks());
        int minX = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        for (int i = 0; i < g.chunks(); i++) {
            if (g.chunkXs()[i] < minX) minX = g.chunkXs()[i];
            if (g.chunkZs()[i] < minZ) minZ = g.chunkZs()[i];
        }
        if (g.chunks() == 0) {
            minX = 0;
            minZ = 0;
        }
        writer.writeSignedVarInt(minX);
        writer.writeSignedVarInt(minZ);
        for (int i = 0; i < g.chunks(); i++) {
            writer.writeVarInt(g.chunkXs()[i] - minX);
            writer.writeVarInt(g.chunkZs()[i] - minZ);
        }
        for (int size : g.streamSizes()) writer.writeVarInt(size);
        writer.writeVarInt(compLens.length);
        for (int i = 0; i < compLens.length; i++) {
            writer.writeVarInt(g.frameSizes()[i]);
            writer.writeVarInt(compLens[i]);
        }
    }

    private int headerFlags() {
        int flags = (compression.ordinal() & TntConstants.COMPRESSION_MASK)
                | TntConstants.FLAG_FOOTER_TABLES
                | TntConstants.FLAG_SECTION_Y_ORDER;
        if (seed != 0L) flags |= TntConstants.FLAG_HAS_SEED;
        if (sidecarData.length > 0) flags |= TntConstants.FLAG_HAS_SIDECAR;
        return flags;
    }

    private byte[] compressTables(byte[] tables) {
        if (tables.length > TntConstants.MAX_FRAME_SIZE) {
            throw new IllegalStateException("World tables exceed 256 MiB: " + tables.length);
        }
        try (Arena arena = Arena.ofConfined(); Frames.Compressor compressor = new Frames.Compressor(compression, compressionLevel)) {
            MemorySegment seg = arena.allocate(Math.max(tables.length, 1));
            if (tables.length > 0) seg.copyFrom(MemorySegment.ofArray(tables));
            return compressor.compress(seg.asSlice(0, tables.length));
        }
    }

    private void writeNbtTables(ByteWriter writer) {
        writer.writeVarInt(nbt.strings.size());
        for (String string : nbt.strings) writer.writeString(string);
        writer.writeVarInt(nbt.shapes.size());
        for (NbtShape shape : nbt.shapes) {
            writer.writeVarInt(shape.types().length);
            writer.writeBytes(shape.types());
            for (String name : shape.names()) writer.writeVarInt(nbt.string(name));
        }
    }
}
