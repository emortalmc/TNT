package dev.emortal.tnt.core.format;

import dev.emortal.tnt.core.source.BytesTntSource;
import dev.emortal.tnt.core.source.FileTntSource;
import dev.emortal.tnt.core.source.TntSource;
import dev.emortal.tnt.core.util.CodecExecutors;
import dev.emortal.tnt.core.util.CoordConversion;
import dev.emortal.tnt.core.util.LightArrays;
import dev.emortal.tnt.core.util.PaletteUtil;
import dev.hallock.zstd.Zstd;
import org.jetbrains.annotations.Nullable;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

import static dev.emortal.tnt.core.format.StreamType.*;
import static dev.emortal.tnt.core.format.TntConstants.*;

/**
 * Platform-agnostic converter from Polar ({@code .polar} v4-v8) worlds to TNT v2 ({@code .tnt}) worlds.
 * Runs completely offline without Paper NMS, Minestom, or PolarPaper on the classpath.
 */
public final class PolarConverter {
    private static final int POLAR_MAGIC = 0x506F6C72; // "Polr"
    private static final int MIN_POLAR_VERSION = 4;
    private static final int MAX_POLAR_VERSION = 8;
    private static final int VERSION_BLOCK_BIOMES = 8;
    private static final int POLAR_MAX_HEIGHTMAPS = 32;
    private static final int MIN_FRAME_SIZE = 2048;
    private static final int MAX_NBT_DEPTH = 512;
    private static final int MAX_NBT_TAGS = 4_000_000;
    private static final int MIXED_LIST = 0xFF;

    private static final ValueLayout.OfShort SHORT_BE = ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);
    private static final ValueLayout.OfInt INT_BE = ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);
    private static final ValueLayout.OfLong LONG_BE = ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);

    public record BatchResult(int converted, int skipped, int failed, long inputBytes, long outputBytes, List<String> errors) {
    }

    private PolarConverter() {
    }

    public static void polarToTnt(Path polarFile, Path tntFile) throws IOException {
        polarToTnt(polarFile, new FileTntSource(tntFile), DEFAULT_COMPRESSION, DEFAULT_COMPRESSION_LEVEL, GROUP_CHUNKS);
    }

    public static void polarToTnt(Path polarFile, Path tntFile, CompressionType compression, int compressionLevel, int groupSize) throws IOException {
        polarToTnt(polarFile, new FileTntSource(tntFile), compression, compressionLevel, groupSize);
    }

    public static byte[] polarToTnt(byte[] polarBytes) throws IOException {
        return polarToTnt(polarBytes, DEFAULT_COMPRESSION, DEFAULT_COMPRESSION_LEVEL, GROUP_CHUNKS);
    }

    public static byte[] polarToTnt(byte[] polarBytes, CompressionType compression, int compressionLevel, int groupSize) throws IOException {
        BytesTntSource out = new BytesTntSource();
        convertBytes(polarBytes, out, compression, compressionLevel, groupSize);
        return out.bytes();
    }

    public static void polarToTnt(Path polarFile, TntSource output, CompressionType compression, int compressionLevel, int groupSize) throws IOException {
        convertBytes(Files.readAllBytes(polarFile), output, compression, compressionLevel, groupSize);
    }

    /**
     * Recursively converts all {@code *.polar} files in {@code polarDir} into {@code tntDir}, preserving subfolder
     * structure. Skips existing {@code .tnt} files unless {@code overwrite} is true.
     */
    public static BatchResult convertDirectory(Path polarDir, Path tntDir, CompressionType compression,
                                               int compressionLevel, int groupSize, boolean overwrite) throws IOException {
        return convertDirectory(polarDir, tntDir, compression, compressionLevel, groupSize, overwrite, _ -> false);
    }

    /**
     * Same as {@link #convertDirectory(Path, Path, CompressionType, int, int, boolean)}, but also skips any target
     * {@code .tnt} path matching {@code skip}, even if {@code overwrite} is true.
     */
    public static BatchResult convertDirectory(Path polarDir, Path tntDir, CompressionType compression,
                                               int compressionLevel, int groupSize, boolean overwrite,
                                               Predicate<Path> skip) throws IOException {
        if (!Files.isDirectory(polarDir)) {
            return new BatchResult(0, 0, 0, 0L, 0L, List.of());
        }
        List<Path> polarFiles = new ArrayList<>();
        Files.walkFileTree(polarDir, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (file.getFileName().toString().endsWith(".polar")) {
                    polarFiles.add(file);
                }
                return FileVisitResult.CONTINUE;
            }
        });

        AtomicInteger converted = new AtomicInteger();
        AtomicInteger skipped = new AtomicInteger();
        AtomicInteger failed = new AtomicInteger();
        AtomicLong inBytes = new AtomicLong();
        AtomicLong outBytes = new AtomicLong();
        List<String> errors = Collections.synchronizedList(new ArrayList<>());

        for (Path polarFile : polarFiles) {
            Path rel = polarDir.relativize(polarFile);
            String relStr = rel.toString();
            String tntRel = relStr.substring(0, relStr.length() - ".polar".length()) + ".tnt";
            Path target = tntDir.resolve(tntRel);
            if (skip.test(target) || (!overwrite && Files.exists(target))) {
                skipped.incrementAndGet();
                continue;
            }
            try {
                long beforeSize = Files.size(polarFile);
                polarToTnt(polarFile, target, compression, compressionLevel, groupSize);
                long afterSize = Files.size(target);
                inBytes.addAndGet(beforeSize);
                outBytes.addAndGet(afterSize);
                converted.incrementAndGet();
            } catch (Throwable e) {
                failed.incrementAndGet();
                errors.add(relStr + ": " + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
            }
        }
        return new BatchResult(converted.get(), skipped.get(), failed.get(), inBytes.get(), outBytes.get(), errors);
    }

    // ---- Internal Polar Reader + Direct TNT v2 Writer ----

    private record PolarSec(boolean empty, String[] blockPalette, long @Nullable [] blockData,
                            String[] biomePalette, long @Nullable [] biomeData,
                            byte @Nullable [] blockLight, byte @Nullable [] skyLight) {
    }

    private record PolarBe(int x, int y, int z, String id, @Nullable RawCompound data) {
    }

    private record PolarChunkData(int x, int z, PolarSec[] sections, List<PolarBe> blockEntities,
                                  int[] @Nullable [] heightmaps, byte[] userData, boolean hasLight) {
    }

    private record EncodedGroup(int chunks, int[] chunkXs, int[] chunkZs, int[] frameSizes, byte[][] frames) {
    }

    private static void convertBytes(byte[] polarBytes, TntSource output, CompressionType compression,
                                     int compressionLevel, int groupSize) throws IOException {
        if (polarBytes.length < 10) throw new CorruptWorldException("Not a Polar world");

        byte[] bodyBytes;
        int polarVersion;
        int dataVersion;
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment src = arena.allocate(polarBytes.length);
            src.copyFrom(MemorySegment.ofArray(polarBytes));
            PolarBuf hdr = new PolarBuf(src);
            int magic = hdr.readInt();
            if (magic != POLAR_MAGIC) throw new CorruptWorldException("Invalid Polar magic");
            polarVersion = hdr.readShort() & 0xFFFF;
            if (polarVersion < MIN_POLAR_VERSION || polarVersion > MAX_POLAR_VERSION) {
                throw new CorruptWorldException("Unsupported Polar version " + polarVersion);
            }
            dataVersion = hdr.readVarInt();
            int compId = hdr.readByte() & 0xFF;
            int rawLen = hdr.readVarInt();
            if (rawLen < 0 || rawLen > MAX_FRAME_SIZE) {
                throw new CorruptWorldException("Invalid Polar uncompressed size " + rawLen);
            }
            long bodyOff = hdr.pos;
            long compLen = polarBytes.length - bodyOff;
            if (compId == 0) {
                bodyBytes = Arrays.copyOfRange(polarBytes, (int) bodyOff, polarBytes.length);
            } else if (compId == 1) {
                MemorySegment dst = arena.allocate(Math.max(1, rawLen));
                long actual = Zstd.zstd().decompress(dst, rawLen, src.asSlice(bodyOff, compLen), compLen);
                if (actual != rawLen) throw new CorruptWorldException("Polar ZSTD size mismatch");
                bodyBytes = dst.asSlice(0, rawLen).toArray(ValueLayout.JAVA_BYTE);
            } else {
                throw new CorruptWorldException("Unsupported Polar compression " + compId);
            }
        }

        int biomeBits = polarVersion >= VERSION_BLOCK_BIOMES ? 4 : 2;
        int biomeEntries = 1 << (biomeBits * 3);

        int minSection;
        int maxSection;
        byte[] worldUserData;
        List<PolarChunkData> chunks;

        try (Arena arena = Arena.ofConfined()) {
            MemorySegment body = arena.allocate(Math.max(1, bodyBytes.length));
            if (bodyBytes.length > 0) body.copyFrom(MemorySegment.ofArray(bodyBytes));
            PolarBuf r = new PolarBuf(body);
            minSection = r.readByte();
            maxSection = r.readByte();
            if (maxSection < minSection) throw new CorruptWorldException("Invalid Polar section range");
            int sectionCount = maxSection - minSection + 1;
            worldUserData = r.readByteArray();
            int chunkCount = r.readVarInt();
            if (chunkCount < 0) throw new CorruptWorldException("Invalid Polar chunk count " + chunkCount);

            chunks = new ArrayList<>(chunkCount);
            int expectedHmBits = PackedIndices.ceilLog2(sectionCount * 16 + 1);
            for (int c = 0; c < chunkCount; c++) {
                int cx = r.readVarInt();
                int cz = r.readVarInt();
                PolarSec[] sections = new PolarSec[sectionCount];
                boolean hasLight = false;
                for (int s = 0; s < sectionCount; s++) {
                    if (r.readByte() == 1) {
                        sections[s] = new PolarSec(true, new String[]{"minecraft:air"}, null,
                                new String[]{"minecraft:plains"}, null, null, null);
                        continue;
                    }
                    String[] blockPal = r.readStringArray();
                    long[] blockData = blockPal.length > 1 ? r.readLongArray() : null;
                    String[] biomePal = r.readStringArray();
                    long[] biomeData = biomePal.length > 1 ? r.readLongArray() : null;
                    byte[] bl = readPolarLight(r);
                    byte[] sl = readPolarLight(r);
                    if (bl != null || sl != null) hasLight = true;
                    sections[s] = new PolarSec(false, blockPal, blockData, biomePal, biomeData, bl, sl);
                }

                int beCount = r.readVarInt();
                if (beCount < 0) throw new CorruptWorldException("Invalid Polar block entity count");
                List<PolarBe> blockEntities = beCount == 0 ? List.of() : new ArrayList<>(beCount);
                for (int i = 0; i < beCount; i++) {
                    int posIdx = r.readInt();
                    int x = CoordConversion.chunkBlockIndexGetX(posIdx);
                    int y = CoordConversion.chunkBlockIndexGetY(posIdx);
                    int z = CoordConversion.chunkBlockIndexGetZ(posIdx);
                    String id = r.readByte() == 1 ? r.readString() : null;
                    RawCompound nbt = r.readByte() == 1 ? readPolarNbt(r) : null;
                    if (id != null && !id.isEmpty()) {
                        blockEntities.add(new PolarBe(x, y, z, id, nbt));
                    }
                }

                int hmMask = r.readInt();
                int[][] heightmaps = null;
                for (int i = 0; i < POLAR_MAX_HEIGHTMAPS; i++) {
                    if ((hmMask & (1 << i)) == 0) continue;
                    long[] packed = r.readLongArray();
                    if (i < HEIGHTMAP_TYPES && packed.length > 0) {
                        if (heightmaps == null) heightmaps = new int[HEIGHTMAP_TYPES][];
                        int bits = packed.length == PaletteUtil.packedLength(HEIGHTMAP_SIZE, expectedHmBits)
                                ? expectedHmBits
                                : Math.max(1, packed.length * 64 / HEIGHTMAP_SIZE);
                        int[] unpacked = new int[HEIGHTMAP_SIZE];
                        PaletteUtil.unpack(unpacked, packed, bits);
                        heightmaps[i] = unpacked;
                    }
                }

                byte[] chunkUserData = r.readByteArray();
                if (!isDefaultChunk(sections, blockEntities, heightmaps, chunkUserData, hasLight)) {
                    chunks.add(new PolarChunkData(cx, cz, sections, blockEntities, heightmaps, chunkUserData, hasLight));
                }
            }
        }

        writeTnt(output, dataVersion, minSection, maxSection, biomeBits, biomeEntries, worldUserData,
                chunks, compression, compressionLevel, Math.max(1, groupSize));
    }

    private static boolean isDefaultChunk(PolarSec[] sections, List<PolarBe> blockEntities,
                                          int[] @Nullable [] heightmaps, byte[] userData, boolean hasLight) {
        if (hasLight || !blockEntities.isEmpty() || userData.length > 0 || heightmaps != null) return false;
        for (PolarSec s : sections) {
            if (!s.empty) {
                if (s.blockPalette.length != 1 || !"minecraft:air".equals(s.blockPalette[0])) return false;
                if (s.biomePalette.length != 1 || !"minecraft:plains".equals(s.biomePalette[0])) return false;
            }
        }
        return true;
    }

    private static byte @Nullable [] readPolarLight(PolarBuf r) {
        int mode = r.readByte() & 0xFF;
        return switch (mode) {
            case 0 -> null; // MISSING
            case 1 -> LightArrays.DARK; // EMPTY
            case 2 -> LightArrays.FULL; // FULL
            case 3 -> r.readBytes(LIGHT_LENGTH); // PRESENT
            default -> throw new CorruptWorldException("Invalid Polar light mode " + mode);
        };
    }

    private static void writeTnt(TntSource output, int dataVersion, int minSection, int maxSection,
                                 int biomeBits, int biomeEntries, byte[] worldUserData,
                                 List<PolarChunkData> chunks, CompressionType compression,
                                 int compressionLevel, int maxGroupChunks) throws IOException {
        int sectionCount = maxSection - minSection + 1;
        chunks.sort(Comparator.comparingLong(c -> mortonKey(c.x, c.z)));

        // Build global frequency-sorted string tables for blocks and biomes
        StringTable blockTable = new StringTable("minecraft:air");
        StringTable biomeTable = new StringTable("minecraft:plains");
        for (PolarChunkData chunk : chunks) {
            for (PolarSec sec : chunk.sections) {
                if (sec.empty) continue;
                for (String s : sec.blockPalette) blockTable.observe(s);
                for (String s : sec.biomePalette) biomeTable.observe(s);
            }
        }
        blockTable.finalizeIds();
        biomeTable.finalizeIds();

        NbtTables nbtTables = new NbtTables();
        List<CompletableFuture<EncodedGroup>> encodedGroups = new ArrayList<>();
        Semaphore permits = new Semaphore(Math.max(2, CodecExecutors.CODEC_THREADS * 2));

        int totalChunks = chunks.size();
        for (int start = 0; start < totalChunks; start += maxGroupChunks) {
            int end = Math.min(totalChunks, start + maxGroupChunks);
            List<PolarChunkData> groupChunks = chunks.subList(start, end);

            // Populate NBT tables & addStreams sequentially on the coordinating thread
            ByteWriter[] addStreams = new ByteWriter[COUNT];
            for (int i = OBJECTS.ordinal(); i <= USER_DATA.ordinal(); i++) addStreams[i] = new ByteWriter(128);
            for (PolarChunkData chunk : groupChunks) {
                if (!chunk.blockEntities.isEmpty()) {
                    ByteWriter objects = addStreams[OBJECTS.ordinal()];
                    objects.writeVarInt(chunk.blockEntities.size());
                    int last = 0;
                    for (PolarBe be : chunk.blockEntities) {
                        int pos = (be.y - minSection * 16) << 8 | (be.z & 15) << 4 | (be.x & 15);
                        objects.writeSignedVarInt(pos - last);
                        last = pos;
                        objects.writeVarInt(nbtTables.string(be.id) << 1 | (be.data == null ? 0 : 1));
                        if (be.data != null) writeRawCompound(be.data, nbtTables, addStreams);
                    }
                }
                if (chunk.userData.length > 0) {
                    addStreams[OBJECTS.ordinal()].writeVarInt(chunk.userData.length);
                    addStreams[USER_DATA.ordinal()].writeBytes(chunk.userData);
                }
            }

            permits.acquireUninterruptibly();
            List<PolarChunkData> slice = new ArrayList<>(groupChunks);
            encodedGroups.add(CompletableFuture.supplyAsync(() -> {
                try {
                    return encodeGroup(slice, addStreams, sectionCount, biomeEntries, blockTable, biomeTable, compression, compressionLevel);
                } finally {
                    permits.release();
                }
            }, CodecExecutors.CODEC_EXECUTOR));
        }

        // Write TNT v2 footer-mode file
        ByteWriter header = new ByteWriter(8);
        header.writeInt(Integer.reverseBytes(MAGIC));
        header.writeByte(VERSION);
        header.writeByte(compression.ordinal() | FLAG_FOOTER_TABLES | FLAG_SECTION_Y_ORDER);
        byte[] headerBytes = header.toByteArray();

        output.save(out -> {
            out.write(headerBytes);
            long offset = headerBytes.length;

            ByteWriter tables = new ByteWriter(Math.max(4096, encodedGroups.size() * 64));
            tables.writeVarInt(dataVersion);
            tables.writeByte(minSection);
            tables.writeByte(maxSection);
            tables.writeByte(biomeBits | TABLE_FLAG_COMPACT_GROUPS);
            tables.writeVarInt(worldUserData.length);
            tables.writeBytes(worldUserData);
            tables.writeVarInt(encodedGroups.size());

            for (CompletableFuture<EncodedGroup> future : encodedGroups) {
                EncodedGroup g = CodecExecutors.join(future);
                int[] compLens = new int[g.frames.length];
                for (int f = 0; f < g.frames.length; f++) {
                    byte[] frame = g.frames[f];
                    out.write(frame);
                    offset += frame.length;
                    compLens[f] = frame.length;
                }
                writeCompactCoords(tables, g.chunkXs, g.chunkZs);
                tables.writeVarInt(g.frameSizes.length);
                for (int f = 0; f < g.frameSizes.length; f++) {
                    tables.writeVarInt(g.frameSizes[f]);
                    tables.writeVarInt(compLens[f]);
                }
            }

            blockTable.write(tables);
            biomeTable.write(tables);
            writeNbtTables(tables, nbtTables);

            byte[] rawTables = tables.toByteArray();
            byte[] compTables;
            try (Arena arena = Arena.ofConfined(); var comp = new Frames.Compressor(compression, compressionLevel)) {
                MemorySegment seg = arena.allocate(Math.max(1, rawTables.length)).asSlice(0, rawTables.length);
                if (rawTables.length > 0) seg.copyFrom(MemorySegment.ofArray(rawTables));
                compTables = comp.compress(seg);
            }
            out.write(compTables);

            ByteWriter trailer = new ByteWriter(FOOTER_TRAILER_SIZE);
            trailer.writeLong(offset);
            trailer.writeInt(rawTables.length);
            trailer.writeInt(compTables.length);
            out.write(trailer.toByteArray());
        });
    }

    private static EncodedGroup encodeGroup(List<PolarChunkData> chunks, ByteWriter[] addStreams,
                                            int sectionCount, int biomeEntries,
                                            StringTable blockTable, StringTable biomeTable,
                                            CompressionType compression, int compressionLevel) {
        ByteWriter[] streams = new ByteWriter[COUNT];
        for (int i = 0; i < COUNT; i++) {
            streams[i] = (i >= OBJECTS.ordinal() && i <= USER_DATA.ordinal()) ? addStreams[i] : new ByteWriter(512);
        }

        ByteWriter meta = streams[SECTION_META.ordinal()];
        ByteWriter chunksStream = streams[CHUNKS.ordinal()];
        ByteWriter sectionsStream = streams[SECTIONS.ordinal()];
        meta.writeByte(GROUP_FLAG_PAETH_HEIGHTMAP | GROUP_FLAG_HM_V2);

        int chunkCount = chunks.size();
        for (PolarChunkData chunk : chunks) {
            int flags = 0;
            if (chunk.hasLight) flags |= CHUNK_LIGHT;
            if (!chunk.blockEntities.isEmpty()) flags |= CHUNK_BLOCK_ENTITIES;
            if (chunk.userData.length > 0) flags |= CHUNK_USER_DATA;
            int hmMask = 0;
            if (chunk.heightmaps != null) {
                for (int i = 0; i < HEIGHTMAP_TYPES; i++) if (chunk.heightmaps[i] != null) hmMask |= 1 << i;
            }
            chunksStream.writeByte(flags);
            chunksStream.writeByte(hmMask);
        }

        PackedIndices.WriteScratch scratch = new PackedIndices.WriteScratch();
        DedupTables.SectionDedupTable blockDedup = new DedupTables.SectionDedupTable();
        DedupTables.SectionDedupTable biomeDedup = new DedupTables.SectionDedupTable();
        DedupTables.LightDedupTable blockLightDedup = new DedupTables.LightDedupTable();
        DedupTables.LightDedupTable skyLightDedup = new DedupTables.LightDedupTable();
        int[] indices = new int[SECTION_BLOCKS];
        int[] distinctIds = new int[SECTION_BLOCKS];
        long[] sortBuf = new long[SECTION_BLOCKS];
        int[] remap = new int[SECTION_BLOCKS];
        int blockHist = 0, biomeHist = 0, lastBiome = 0;

        for (int s = 0; s < sectionCount; s++) {
            for (int c = 0; c < chunkCount; c++) {
                PolarSec sec = chunks.get(c).sections[s];
                int bMode = encodeBlocks(sec, streams, blockTable, scratch, blockDedup, blockHist, indices, distinctIds, sortBuf, remap);
                if (bMode != DATA_DEFAULT && bMode != DATA_SINGLE && bMode != DATA_REF) blockHist++;

                int[] singleBiomeOut = {lastBiome};
                int bioMode = encodeBiomes(sec, biomeEntries, streams, biomeTable, scratch, biomeDedup, biomeHist, lastBiome, singleBiomeOut, indices, distinctIds, sortBuf, remap);
                if (bioMode == DATA_SINGLE) lastBiome = singleBiomeOut[0];
                if (bioMode != DATA_DEFAULT && bioMode != DATA_SINGLE && bioMode != DATA_REF) biomeHist++;

                sectionsStream.writeByte(bMode | (bioMode << 3));
            }
        }

        int lightSections = sectionCount + 2;
        long[] lightRows = new long[LightPrediction.ROWS];
        long[][] prevBlockLayer = new long[chunkCount][16];
        boolean[] hasPrevBlock = new boolean[chunkCount];
        long[][] prevSkyLayer = new long[chunkCount][16];
        boolean[] hasPrevSky = new boolean[chunkCount];
        int blHist = 0, slHist = 0;

        for (int s = 0; s < lightSections; s++) {
            int skyIdx = lightSections - 1 - s;
            for (int c = 0; c < chunkCount; c++) {
                PolarChunkData chunk = chunks.get(c);
                if (!chunk.hasLight) continue;
                byte[] bl = (s >= 1 && s <= sectionCount) ? chunk.sections[s - 1].blockLight : null;
                byte[] sl = (skyIdx >= 1 && skyIdx <= sectionCount) ? chunk.sections[skyIdx - 1].skyLight : null;

                int blMode = writeLight(bl, streams[BLOCK_LIGHT.ordinal()], meta, lightRows, true,
                        blockLightDedup, blHist, hasPrevBlock[c] ? prevBlockLayer[c] : null);
                if (blMode == LIGHT_PRESENT || blMode == LIGHT_LAYERED) blHist++;
                hasPrevBlock[c] = updateCarryLayer(bl, 15, prevBlockLayer[c]);

                int slMode = writeLight(sl, streams[SKY_LIGHT.ordinal()], meta, lightRows, false,
                        skyLightDedup, slHist, hasPrevSky[c] ? prevSkyLayer[c] : null);
                if (slMode == LIGHT_PRESENT || slMode == LIGHT_LAYERED) slHist++;
                hasPrevSky[c] = updateCarryLayer(sl, 0, prevSkyLayer[c]);

                sectionsStream.writeByte(blMode | (slMode << 3));
            }
        }

        int[] prevHm0 = {0};
        for (PolarChunkData chunk : chunks) {
            if (chunk.heightmaps != null) writeHeightmaps(chunk.heightmaps, streams[HEIGHTMAPS.ordinal()], meta, prevHm0);
        }

        int[] sizes = new int[COUNT];
        long total = 0;
        for (int i = 0; i < COUNT; i++) {
            sizes[i] = streams[i].size();
            total += sizes[i];
        }
        int[] xs = new int[chunkCount], zs = new int[chunkCount];
        for (int i = 0; i < chunkCount; i++) {
            xs[i] = chunks.get(i).x;
            zs[i] = chunks.get(i).z;
        }

        ByteWriter hdr = new ByteWriter(64);
        int mask = 0;
        for (int i = 0; i < COUNT; i++) if (sizes[i] > 0) mask |= (1 << i);
        hdr.writeInt(mask);
        for (int i = 0; i < COUNT; i++) if (sizes[i] > 0) hdr.writeVarInt(sizes[i]);
        int hdrLen = hdr.size();
        long totalWithHdr = total + hdrLen;

        List<byte[]> frames = new ArrayList<>();
        List<Integer> frameSizes = new ArrayList<>();
        try (Arena arena = Arena.ofConfined(); var compressor = new Frames.Compressor(compression, compressionLevel)) {
            MemorySegment body = arena.allocate(Math.max(1, totalWithHdr));
            hdr.copyTo(body, 0);
            long offset = hdrLen;
            long frameStart = 0;
            for (int i = 0; i < COUNT; i++) {
                streams[i].copyTo(body, offset);
                offset += sizes[i];
                boolean last = offset == totalWithHdr;
                if (offset > frameStart && (last || offset - frameStart >= MIN_FRAME_SIZE && totalWithHdr - offset >= MIN_FRAME_SIZE
                        || i + 1 < COUNT && sizes[i + 1] >= MIN_FRAME_SIZE && offset - frameStart >= MIN_FRAME_SIZE / 4)) {
                    frames.add(compressor.compress(body.asSlice(frameStart, offset - frameStart)));
                    frameSizes.add((int) (offset - frameStart));
                    frameStart = offset;
                }
                if (last) break;
            }
        }
        int[] fSizes = new int[frameSizes.size()];
        for (int i = 0; i < fSizes.length; i++) fSizes[i] = frameSizes.get(i);
        return new EncodedGroup(chunkCount, xs, zs, fSizes, frames.toArray(new byte[0][]));
    }

    private static int encodeBlocks(PolarSec sec, ByteWriter[] streams, StringTable table,
                                    PackedIndices.WriteScratch scratch, DedupTables.SectionDedupTable dedup, int historySize,
                                    int[] indices, int[] distinctIds, long[] sortBuf, int[] remap) {
        if (sec.empty) return DATA_DEFAULT;
        int distinct = preparePalette(sec.blockPalette, sec.blockData, SECTION_BLOCKS, table, indices, distinctIds, sortBuf, remap);
        ByteWriter palettes = streams[BLOCK_PALETTES.ordinal()];
        if (distinct == 1) {
            if (distinctIds[0] == 0) return DATA_DEFAULT;
            palettes.writeVarInt(distinctIds[0]);
            return DATA_SINGLE;
        }
        ByteWriter packed = streams[BLOCK_DATA.ordinal()];
        ByteWriter rv = streams[BLOCK_RUN_VALUES.ordinal()];
        ByteWriter rl = streams[BLOCK_RUN_LENGTHS.ordinal()];
        ByteWriter meta = streams[SECTION_META.ordinal()];
        int pStart = palettes.size(), dStart = packed.size(), rvStart = rv.size(), rlStart = rl.size(), mStart = meta.size();
        writeSectionPalette(palettes, distinctIds, distinct);
        int mode = PackedIndices.write(indices, SECTION_BLOCKS, distinct, packed, rv, rl, meta, scratch, true);
        int existing = dedup.findOrInsert(mode, palettes, pStart, packed, dStart, rv, rvStart, rl, rlStart, meta, mStart, historySize);
        if (existing >= 0) {
            palettes.truncate(pStart); packed.truncate(dStart); rv.truncate(rvStart); rl.truncate(rlStart); meta.truncate(mStart);
            meta.writeVarInt(existing);
            return DATA_REF;
        }
        return mode;
    }

    private static int encodeBiomes(PolarSec sec, int biomeEntries, ByteWriter[] streams, StringTable table,
                                    PackedIndices.WriteScratch scratch, DedupTables.SectionDedupTable dedup, int historySize,
                                    int lastBiome, int[] singleOut, int[] indices, int[] distinctIds, long[] sortBuf, int[] remap) {
        if (sec.empty) {
            singleOut[0] = 0;
            return lastBiome == 0 ? DATA_DEFAULT : writeSingleBiome(streams[BIOME_PALETTES.ordinal()], 0);
        }
        int distinct = preparePalette(sec.biomePalette, sec.biomeData, biomeEntries, table, indices, distinctIds, sortBuf, remap);
        ByteWriter palettes = streams[BIOME_PALETTES.ordinal()];
        if (distinct == 1) {
            singleOut[0] = distinctIds[0];
            if (distinctIds[0] == lastBiome) return DATA_DEFAULT;
            return writeSingleBiome(palettes, distinctIds[0]);
        }
        ByteWriter packed = streams[BIOME_DATA.ordinal()];
        ByteWriter rv = streams[BIOME_RUN_VALUES.ordinal()];
        ByteWriter rl = streams[BIOME_RUN_LENGTHS.ordinal()];
        ByteWriter meta = streams[SECTION_META.ordinal()];
        int pStart = palettes.size(), dStart = packed.size(), rvStart = rv.size(), rlStart = rl.size(), mStart = meta.size();
        writeSectionPalette(palettes, distinctIds, distinct);
        int mode;
        int layerSize = biomeEntries == 64 ? 16 : 256;
        int layers = biomeEntries == 64 ? 4 : 16;
        if (is2DUniform(indices, layerSize, layers)) {
            int sub = PackedIndices.write(indices, layerSize, distinct, packed, rv, rl, null, scratch, false);
            mode = sub == DATA_RUNS ? BIOME_2D_RUNS : BIOME_2D_PACKED;
        } else {
            mode = PackedIndices.write(indices, biomeEntries, distinct, packed, rv, rl, null, scratch, false);
        }
        int existing = dedup.findOrInsert(mode, palettes, pStart, packed, dStart, rv, rvStart, rl, rlStart, meta, mStart, historySize);
        if (existing >= 0) {
            palettes.truncate(pStart); packed.truncate(dStart); rv.truncate(rvStart); rl.truncate(rlStart); meta.truncate(mStart);
            meta.writeVarInt(existing);
            return DATA_REF;
        }
        return mode;
    }

    private static int writeSingleBiome(ByteWriter palettes, int id) {
        palettes.writeVarInt(id);
        return DATA_SINGLE;
    }

    private static boolean is2DUniform(int[] indices, int layerSize, int layers) {
        for (int y = 1; y < layers; y++) {
            int base = y * layerSize;
            if (!Arrays.equals(indices, 0, layerSize, indices, base, base + layerSize)) return false;
        }
        return true;
    }

    private static int preparePalette(String[] palette, long @Nullable [] packedData, int entryCount, StringTable table,
                                      int[] indices, int[] distinctIds, long[] sortBuf, int[] remap) {
        if (palette.length == 1 || packedData == null) {
            distinctIds[0] = table.id(palette[0]);
            return 1;
        }
        int bits = Math.max(1, PackedIndices.ceilLog2(palette.length));
        if (entryCount == SECTION_BLOCKS) {
            PaletteUtil.unpack(indices, packedData, bits);
        } else {
            int[] tmp = new int[entryCount];
            PaletteUtil.unpack(tmp, packedData, bits);
            System.arraycopy(tmp, 0, indices, 0, entryCount);
        }
        boolean[] seen = new boolean[palette.length];
        int found = 0;
        for (int i = 0; i < entryCount; i++) {
            int idx = indices[i];
            if (idx < 0 || idx >= palette.length) throw new CorruptWorldException("Invalid Polar palette index " + idx);
            if (!seen[idx]) {
                seen[idx] = true;
                sortBuf[found++] = ((long) table.id(palette[idx]) << 32) | idx;
            }
        }
        Arrays.sort(sortBuf, 0, found);
        int distinct = 0;
        boolean identity = true;
        for (int i = 0; i < found; i++) {
            int gid = (int) (sortBuf[i] >>> 32);
            int orig = (int) sortBuf[i];
            if (distinct == 0 || distinctIds[distinct - 1] != gid) distinctIds[distinct++] = gid;
            int mapped = distinct - 1;
            remap[orig] = mapped;
            if (orig != mapped) identity = false;
        }
        if (distinct > 1 && !identity) {
            for (int i = 0; i < entryCount; i++) indices[i] = remap[indices[i]];
        }
        return distinct;
    }

    private static void writeSectionPalette(ByteWriter palettes, int[] distinctIds, int distinct) {
        palettes.writeVarInt(distinct);
        int last = -1;
        for (int i = 0; i < distinct; i++) {
            palettes.writeVarInt(distinctIds[i] - last - 1);
            last = distinctIds[i];
        }
    }

    private static int writeLight(byte @Nullable [] light, ByteWriter stream, ByteWriter meta, long[] lightRows,
                                  boolean isBlockLight, DedupTables.LightDedupTable dedup, int historySize, long @Nullable [] carryLayer) {
        if (light == null) return LIGHT_MISSING;
        if (light == LightArrays.DARK) return LIGHT_DARK;
        if (light == LightArrays.FULL) return LIGHT_FULL;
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

    private static boolean updateCarryLayer(byte @Nullable [] light, int y, long[] dst) {
        if (light == null) return false;
        if (light == LightArrays.DARK) { Arrays.fill(dst, 0L); return true; }
        if (light == LightArrays.FULL) { Arrays.fill(dst, -1L); return true; }
        LightPrediction.extractLayer(light, y, dst);
        return true;
    }

    private static void writeHeightmaps(int[][] heightmaps, ByteWriter stream, ByteWriter meta, int[] prevChunkHm0) {
        int[] first = null;
        for (int[] values : heightmaps) {
            if (values == null) continue;
            if (first == null) {
                stream.writeSignedVarInt(values[0] - prevChunkHm0[0]);
                for (int i = 1; i < HEIGHTMAP_SIZE; i++) {
                    int x = i & 15, z = i >>> 4;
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
                    if (values[i] != first[i] && ++diffCount > 48) break;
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

    private static void writeCompactCoords(ByteWriter w, int[] xs, int[] zs) {
        int count = xs.length;
        int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE;
        int minZ = Integer.MAX_VALUE, maxZ = Integer.MIN_VALUE;
        for (int i = 0; i < count; i++) {
            if (xs[i] < minX) minX = xs[i];
            if (xs[i] > maxX) maxX = xs[i];
            if (zs[i] < minZ) minZ = zs[i];
            if (zs[i] > maxZ) maxZ = zs[i];
        }
        int spanX = count == 0 ? 0 : maxX - minX;
        int spanZ = count == 0 ? 0 : maxZ - minZ;
        if (count > 0 && spanX < 4 && spanZ < 4 && isMaskOrder(xs, zs, minX, minZ, 4)) {
            int mask16 = 0;
            for (int i = 0; i < count; i++) mask16 |= 1 << ((xs[i] - minX) | ((zs[i] - minZ) << 2));
            w.writeByte(0);
            w.writeSignedVarInt(minX);
            w.writeSignedVarInt(minZ);
            w.writeShort(mask16);
        } else if (count > 0 && spanX < 8 && spanZ < 8 && isMaskOrder(xs, zs, minX, minZ, 8)) {
            long mask64 = 0L;
            for (int i = 0; i < count; i++) mask64 |= 1L << ((xs[i] - minX) | ((zs[i] - minZ) << 3));
            w.writeByte(1);
            w.writeSignedVarInt(minX);
            w.writeSignedVarInt(minZ);
            w.writeLong(mask64);
        } else if (count > 0 && spanX < 16 && spanZ < 16) {
            w.writeByte(3);
            w.writeVarInt(count);
            w.writeSignedVarInt(minX);
            w.writeSignedVarInt(minZ);
            for (int i = 0; i < count; i++) w.writeByte((xs[i] - minX) | ((zs[i] - minZ) << 4));
        } else {
            w.writeByte(2);
            w.writeVarInt(count);
            w.writeSignedVarInt(count == 0 ? 0 : minX);
            w.writeSignedVarInt(count == 0 ? 0 : minZ);
            for (int i = 0; i < count; i++) {
                w.writeVarInt(xs[i] - minX);
                w.writeVarInt(zs[i] - minZ);
            }
        }
    }

    private static boolean isMaskOrder(int[] xs, int[] zs, int minX, int minZ, int side) {
        int shift = side == 4 ? 2 : 3;
        int prevBit = -1;
        for (int i = 0; i < xs.length; i++) {
            int bit = (xs[i] - minX) | ((zs[i] - minZ) << shift);
            if (bit <= prevBit) return false;
            prevBit = bit;
        }
        return true;
    }

    private static void writeNbtTables(ByteWriter w, NbtTables nbt) {
        List<String> strings = nbt.strings;
        w.writeVarInt(strings.size());
        for (String s : strings) w.writeString(s);
        List<NbtShape> shapes = nbt.shapes;
        w.writeVarInt(shapes.size());
        for (NbtShape shape : shapes) {
            w.writeVarInt(shape.types().length);
            w.writeBytes(shape.types());
            for (String name : shape.names()) w.writeVarInt(nbt.string(name));
        }
    }

    private static long mortonKey(int x, int z) {
        long ux = (long) x + (1L << 30);
        long uz = (long) z + (1L << 30);
        return spreadBits(ux) | (spreadBits(uz) << 1);
    }

    private static long spreadBits(long v) {
        v &= 0xFFFFFFFFL;
        v = (v | (v << 16)) & 0x0000FFFF0000FFFFL;
        v = (v | (v << 8)) & 0x00FF00FF00FF00FFL;
        v = (v | (v << 4)) & 0x0F0F0F0F0F0F0F0FL;
        v = (v | (v << 2)) & 0x3333333333333333L;
        v = (v | (v << 1)) & 0x5555555555555555L;
        return v;
    }

    // ---- Pure-Java String Palette Table ----

    private static final class StringTable {
        private final String defaultValue;
        private final Map<String, Integer> freq = new HashMap<>();
        private final Map<String, Integer> ids = new HashMap<>();
        private final List<String> values = new ArrayList<>();

        StringTable(String defaultValue) {
            this.defaultValue = defaultValue;
        }

        void observe(String s) {
            if (!s.equals(defaultValue)) freq.merge(s, 1, Integer::sum);
        }

        void finalizeIds() {
            ids.put(defaultValue, 0);
            values.add(defaultValue);
            List<Map.Entry<String, Integer>> sorted = new ArrayList<>(freq.entrySet());
            sorted.sort(Comparator.<Map.Entry<String, Integer>>comparingInt(e -> -e.getValue())
                    .thenComparing(Map.Entry::getKey));
            for (Map.Entry<String, Integer> e : sorted) {
                ids.put(e.getKey(), values.size());
                values.add(e.getKey());
            }
            if (values.size() > (1 << 16)) throw new IllegalStateException("Palette exceeds 65536 entries");
        }

        int id(String s) {
            Integer id = ids.get(s);
            if (id == null) throw new IllegalStateException("Unknown palette entry " + s);
            return id;
        }

        void write(ByteWriter w) {
            TreeMap<String, Integer> sorted = new TreeMap<>(ids);
            w.writeVarInt(values.size());
            w.writeVarInt(sorted.size());
            for (String name : sorted.keySet()) w.writeString(name);
            for (int id : sorted.values()) w.writeShort(id);
        }
    }

    // ---- Pure-Java Binary NBT Bridge (no NMS / Adventure dependency) ----

    private record RawTag(byte type, Object value) {
    }

    private record RawCompound(String[] names, byte[] types, Object[] values) {
    }

    private record RawList(int elementType, List<RawTag> elements) {
    }

    private static RawCompound readPolarNbt(PolarBuf r) throws IOException {
        byte tagType = r.readByte();
        if (tagType != 10) throw new CorruptWorldException("Expected compound NBT tag, got " + tagType);
        return readRawCompound(r, 0, new int[]{0});
    }

    private static RawCompound readRawCompound(PolarBuf r, int depth, int[] tagCount) throws IOException {
        if (depth > MAX_NBT_DEPTH) throw new CorruptWorldException("NBT nested too deep");
        TreeMap<String, RawTag> sorted = new TreeMap<>();
        while (true) {
            byte type = r.readByte();
            if (type == 0) break;
            if (++tagCount[0] > MAX_NBT_TAGS) throw new CorruptWorldException("NBT has too many tags");
            String name = r.readModifiedUtf();
            Object val = readRawTagValue(r, type, depth + 1, tagCount);
            sorted.put(name, new RawTag(type, val));
        }
        int n = sorted.size();
        String[] names = new String[n];
        byte[] types = new byte[n];
        Object[] values = new Object[n];
        int i = 0;
        for (Map.Entry<String, RawTag> e : sorted.entrySet()) {
            names[i] = e.getKey();
            types[i] = e.getValue().type;
            values[i] = e.getValue().value;
            i++;
        }
        return new RawCompound(names, types, values);
    }

    private static Object readRawTagValue(PolarBuf r, byte type, int depth, int[] tagCount) throws IOException {
        return switch (type) {
            case 1 -> r.readByte();
            case 2 -> r.readShort();
            case 3 -> r.readInt();
            case 4 -> r.readLong();
            case 5 -> Float.intBitsToFloat(r.readInt());
            case 6 -> Double.longBitsToDouble(r.readLong());
            case 7 -> {
                int len = r.readInt();
                if (len < 0) throw new CorruptWorldException("Invalid byte array NBT length");
                yield r.readBytes(len);
            }
            case 8 -> r.readModifiedUtf();
            case 9 -> {
                if (depth > MAX_NBT_DEPTH) throw new CorruptWorldException("NBT list nested too deep");
                byte elemType = r.readByte();
                int len = r.readInt();
                if (len < 0) throw new CorruptWorldException("Invalid list NBT length");
                List<RawTag> list = new ArrayList<>(Math.min(len, 64));
                for (int i = 0; i < len; i++) {
                    if (++tagCount[0] > MAX_NBT_TAGS) throw new CorruptWorldException("NBT has too many tags");
                    list.add(new RawTag(elemType, readRawTagValue(r, elemType, depth + 1, tagCount)));
                }
                yield new RawList(elemType & 0xFF, list);
            }
            case 10 -> readRawCompound(r, depth, tagCount);
            case 11 -> {
                int len = r.readInt();
                if (len < 0) throw new CorruptWorldException("Invalid int array NBT length");
                int[] ints = new int[len];
                for (int i = 0; i < len; i++) ints[i] = r.readInt();
                yield ints;
            }
            case 12 -> {
                int len = r.readInt();
                if (len < 0) throw new CorruptWorldException("Invalid long array NBT length");
                long[] longs = new long[len];
                for (int i = 0; i < len; i++) longs[i] = r.readLong();
                yield longs;
            }
            default -> throw new CorruptWorldException("Unknown NBT tag type " + type);
        };
    }

    private static void writeRawCompound(RawCompound c, NbtTables tables, ByteWriter[] streams) {
        streams[NBT_SHAPES.ordinal()].writeVarInt(tables.shape(new NbtShape(c.types, c.names)));
        for (int i = 0; i < c.types.length; i++) {
            writeRawValue(c.types[i], c.values[i], tables, streams);
        }
    }

    private static void writeRawValue(byte type, Object val, NbtTables tables, ByteWriter[] streams) {
        switch (type) {
            case 1 -> streams[NBT_BYTES.ordinal()].writeByte((Byte) val);
            case 2 -> streams[NBT_SHORTS.ordinal()].writeShort((Short) val);
            case 3 -> streams[NBT_INTS.ordinal()].writeSignedVarInt((Integer) val);
            case 4 -> streams[NBT_LONGS.ordinal()].writeLong((Long) val);
            case 5 -> streams[NBT_FLOATS.ordinal()].writeInt(Float.floatToRawIntBits((Float) val));
            case 6 -> streams[NBT_DOUBLES.ordinal()].writeLong(Double.doubleToRawLongBits((Double) val));
            case 7 -> {
                byte[] b = (byte[]) val;
                streams[NBT_LENGTHS.ordinal()].writeVarInt(b.length);
                streams[NBT_ARRAYS.ordinal()].writeBytes(b);
            }
            case 8 -> streams[NBT_STRINGS.ordinal()].writeVarInt(tables.string((String) val));
            case 9 -> {
                RawList list = (RawList) val;
                int elemType = list.elements.isEmpty() ? 0 : list.elementType;
                streams[NBT_LENGTHS.ordinal()].writeByte(elemType);
                streams[NBT_LENGTHS.ordinal()].writeVarInt(list.elements.size());
                for (RawTag elem : list.elements) {
                    if (elemType == MIXED_LIST) streams[NBT_LENGTHS.ordinal()].writeByte(elem.type);
                    writeRawValue(elem.type, elem.value, tables, streams);
                }
            }
            case 10 -> writeRawCompound((RawCompound) val, tables, streams);
            case 11 -> {
                int[] ints = (int[]) val;
                streams[NBT_LENGTHS.ordinal()].writeVarInt(ints.length);
                for (int v : ints) streams[NBT_ARRAYS.ordinal()].writeInt(v);
            }
            case 12 -> {
                long[] longs = (long[]) val;
                streams[NBT_LENGTHS.ordinal()].writeVarInt(longs.length);
                for (long v : longs) streams[NBT_ARRAYS.ordinal()].writeLong(v);
            }
            default -> throw new CorruptWorldException("Unknown NBT tag type " + type);
        }
    }

    // ---- Bounds-checked Big-Endian Polar MemorySegment Reader ----

    private static final class PolarBuf {
        private final MemorySegment seg;
        private final long limit;
        long pos;

        PolarBuf(MemorySegment seg) {
            this.seg = seg;
            this.limit = seg.byteSize();
        }

        private void require(long n) {
            if (n < 0 || n > limit - pos) throw new CorruptWorldException("Unexpected end of Polar data");
        }

        byte readByte() {
            require(1);
            return seg.get(ValueLayout.JAVA_BYTE, pos++);
        }

        short readShort() {
            require(2);
            short v = seg.get(SHORT_BE, pos);
            pos += 2;
            return v;
        }

        int readInt() {
            require(4);
            int v = seg.get(INT_BE, pos);
            pos += 4;
            return v;
        }

        long readLong() {
            require(8);
            long v = seg.get(LONG_BE, pos);
            pos += 8;
            return v;
        }

        int readVarInt() {
            int result = 0;
            for (int shift = 0; shift < 35; shift += 7) {
                byte b = readByte();
                result |= (b & 0x7F) << shift;
                if ((b & 0x80) == 0) return result;
            }
            throw new CorruptWorldException("Polar varint too long");
        }

        byte[] readBytes(int len) {
            require(len);
            byte[] out = new byte[len];
            if (len > 0) MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, pos, out, 0, len);
            pos += len;
            return out;
        }

        byte[] readByteArray() {
            int len = readVarInt();
            if (len < 0) throw new CorruptWorldException("Invalid Polar byte array length");
            return readBytes(len);
        }

        String readString() {
            return new String(readByteArray(), StandardCharsets.UTF_8);
        }

        String[] readStringArray() {
            int count = readVarInt();
            if (count < 0 || count > limit - pos) throw new CorruptWorldException("Invalid Polar string array count");
            String[] out = new String[count];
            for (int i = 0; i < count; i++) out[i] = readString();
            return out;
        }

        long[] readLongArray() {
            int count = readVarInt();
            if (count < 0 || (long) count * 8L > limit - pos) throw new CorruptWorldException("Invalid Polar long array count");
            long[] out = new long[count];
            if (count > 0) MemorySegment.copy(seg, LONG_BE, pos, out, 0, count);
            pos += (long) count * 8L;
            return out;
        }

        String readModifiedUtf() throws IOException {
            int utfLen = Short.toUnsignedInt(readShort());
            byte[] bytes = readBytes(utfLen);
            byte[] withLen = new byte[utfLen + 2];
            withLen[0] = (byte) (utfLen >>> 8);
            withLen[1] = (byte) utfLen;
            System.arraycopy(bytes, 0, withLen, 2, utfLen);
            return new DataInputStream(new ByteArrayInputStream(withLen)).readUTF();
        }
    }
}
