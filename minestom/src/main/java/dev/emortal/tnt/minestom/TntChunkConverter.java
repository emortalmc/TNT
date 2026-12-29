package dev.emortal.tnt.minestom;

import dev.emortal.tnt.core.format.PackedIndices;
import dev.emortal.tnt.core.format.TntConstants;
import dev.emortal.tnt.core.util.LightArrays;
import dev.emortal.tnt.core.util.PaletteUtil;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import net.minestom.server.MinecraftServer;
import net.minestom.server.coordinate.CoordConversion;
import net.minestom.server.instance.Chunk;
import net.minestom.server.instance.Section;
import net.minestom.server.instance.block.Block;
import net.minestom.server.instance.block.BlockEntityType;
import net.minestom.server.instance.block.BlockHandler;
import net.minestom.server.instance.block.BlockManager;
import net.minestom.server.instance.palette.Palette;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Converts between live Minestom {@link Chunk}s and immutable {@link TntChunk}s. */
final class TntChunkConverter {
    private static final int AIR_STATE_ID = Block.AIR.stateId();
    private static final ThreadLocal<int[]> SAVE_INDEX_SCRATCH = ThreadLocal.withInitial(() -> new int[TntConstants.SECTION_BLOCKS]);

    private static int[] saveScratch() {
        return Thread.currentThread().isVirtual() ? new int[TntConstants.SECTION_BLOCKS] : SAVE_INDEX_SCRATCH.get();
    }

    private TntChunkConverter() {
    }

    /**
     * Applies a decoded {@link TntChunk} directly into a newly created Minestom {@link Chunk}.
     *
     * @param copyArrays true if {@code tntChunk} may be reused (e.g., eager/cloned world), false if exclusively owned
     */
    static void applyToChunk(TntChunk tntChunk, Chunk chunk, int tntMinSection,
                             boolean loadLighting, boolean loadHeightmaps, boolean copyArrays,
                             TntWorldAccess worldAccess) {
        chunk.lockWriteLock();
        try {
            int chunkMin = chunk.getMinSection();
            int chunkMax = chunk.getMaxSection(); // exclusive in Minestom
            TntSection[] sections = tntChunk.sections();
            byte[][] blockLight = tntChunk.blockLight();
            byte[][] skyLight = tntChunk.skyLight();

            for (int s = 0; s < sections.length; s++) {
                int worldSecY = tntMinSection + s;
                if (worldSecY < chunkMin || worldSecY >= chunkMax) continue;
                Section target = chunk.getSection(worldSecY);
                sections[s].applyTo(target, copyArrays);

                if (loadLighting) {
                    if (blockLight != null) {
                        byte[] bl = blockLight[s + 1];
                        if (bl != null) {
                            boolean mustCopy = copyArrays || bl == LightArrays.FULL;
                            PaletteOps.setBlockLight(target, bl, mustCopy);
                        }
                    }
                    if (skyLight != null) {
                        byte[] sl = skyLight[s + 1];
                        if (sl != null) {
                            boolean mustCopy = copyArrays || sl == LightArrays.FULL;
                            PaletteOps.setSkyLight(target, sl, mustCopy);
                        }
                    }
                }
            }

            List<TntBlockEntity> blockEntities = tntChunk.blockEntities();
            if (!blockEntities.isEmpty()) {
                BlockManager blockManager = MinecraftServer.process() != null ? MinecraftServer.getBlockManager() : null;
                int minY = chunkMin * 16;
                int maxY = chunkMax * 16;
                for (TntBlockEntity be : blockEntities) {
                    int y = be.y();
                    if (y < minY || y >= maxY) continue;
                    Block block = chunk.getBlock(be.x(), y, be.z(), Block.Getter.Condition.TYPE);
                    if (blockManager != null && !be.id().isEmpty()) {
                        block = block.withHandler(blockManager.getHandlerOrDummy(be.id()));
                    }
                    if (be.data() != null) {
                        block = block.withNbt(be.data());
                    }
                    chunk.setBlock(be.x(), y, be.z(), block);
                }
            }

            if (loadHeightmaps && tntChunk.heightmaps() != null) {
                long[][] hm = tntChunk.heightmaps();
                boolean loadedMb = false;
                boolean loadedWs = false;
                if (hm.length > 0 && hm[0] != null) {
                    chunk.motionBlockingHeightmap().loadFrom(hm[0]);
                    loadedMb = true;
                }
                if (hm.length > 4 && hm[4] != null) {
                    chunk.worldSurfaceHeightmap().loadFrom(hm[4]);
                    loadedWs = true;
                }
                if (loadedMb && loadedWs) {
                    PaletteOps.setNeedsCompleteHeightmapRefresh(chunk, false);
                }
            }

            if (tntChunk.userData().length > 0) {
                worldAccess.loadChunkData(chunk, tntChunk.userData());
            }
        } finally {
            chunk.unlockWriteLock();
        }
    }

    /**
     * Snapshots a live Minestom {@link Chunk} into a {@link TntChunk} ready for parallel encoding.
     * Uses direct {@link Palette} array cloning (zero 4096-iteration lambda loops) and O(blockEntities) entry extraction.
     */
    static TntChunk snapshotFromChunk(Chunk chunk, boolean saveLighting, boolean saveHeightmaps,
                                      TntWorldAccess worldAccess, @Nullable TntChunk previous) {
        chunk.lockReadLock();
        try {
            List<Section> sections = chunk.getSections();
            int sectionCount = sections.size();
            TntSection[] outSections = new TntSection[sectionCount];
            byte[][] blockLight = saveLighting ? new byte[sectionCount + 2][] : null;
            byte[][] skyLight = saveLighting ? new byte[sectionCount + 2][] : null;

            if (saveLighting) {
                blockLight[0] = LightArrays.DARK;
                blockLight[sectionCount + 1] = LightArrays.DARK;
                skyLight[0] = LightArrays.DARK;
            }

            for (int s = 0; s < sectionCount; s++) {
                Section sec = sections.get(s);
                outSections[s] = snapshotSection(sec);
                if (saveLighting) {
                    blockLight[s + 1] = LightArrays.classifyAndCopy(sec.blockLight().array());
                    skyLight[s + 1] = LightArrays.classifyAndCopy(sec.skyLight().array());
                }
            }

            if (saveLighting) {
                skyLight[sectionCount + 1] = (sectionCount > 0 && skyLight[sectionCount] == LightArrays.FULL)
                        ? LightArrays.FULL : LightArrays.DARK;
            }

            List<TntBlockEntity> blockEntities = extractBlockEntities(chunk);

            long[][] heightmaps = null;
            if (saveHeightmaps) {
                heightmaps = new long[TntConstants.HEIGHTMAP_TYPES][];
                heightmaps[0] = chunk.motionBlockingHeightmap().getNBT();
                heightmaps[4] = chunk.worldSurfaceHeightmap().getNBT();
            }

            byte[] userData = worldAccess.saveChunkData(chunk);
            if (userData == null) userData = TntWorldAccess.EMPTY;

            // Preserve Paper-originated metadata (entities, ticks, persistentData, structures) on round-trips if present
            return new TntChunk(
                    chunk.getChunkX(), chunk.getChunkZ(),
                    outSections, blockLight, skyLight, heightmaps,
                    blockEntities,
                    previous != null ? previous.entities() : List.of(),
                    previous != null ? previous.blockTicks() : List.of(),
                    previous != null ? previous.fluidTicks() : List.of(),
                    previous != null ? previous.persistentData() : null,
                    userData,
                    previous != null ? previous.structures() : null);
        } finally {
            chunk.unlockReadLock();
        }
    }

    private static TntSection snapshotSection(Section sec) {
        Palette blockPal = sec.blockPalette();
        int singleBlock = -1;
        int[] blockPalette = null;
        long[] blockData = null;
        int blockBits = 0;
        int blockNonAir;

        int bBpe = blockPal.bitsPerEntry();
        if (bBpe == 0) {
            singleBlock = blockPal.singleValue();
            blockNonAir = singleBlock == AIR_STATE_ID ? 0 : TntConstants.SECTION_BLOCKS;
        } else {
            IntArrayList list = PaletteOps.indirectPaletteList(blockPal);
            if (list != null) {
                blockPalette = list.toIntArray();
                blockData = blockPal.indexedValues().clone();
                blockBits = bBpe;
                blockNonAir = blockPal.count();
            } else {
                // Direct 16-bit palette or custom Palette: compact into local palette + packed longs
                int[] scratch = saveScratch();
                long[] raw = blockPal.indexedValues();
                PaletteUtil.unpack(scratch, raw, bBpe);
                Int2IntOpenHashMap localMap = new Int2IntOpenHashMap(32);
                localMap.defaultReturnValue(-1);
                IntArrayList localPal = new IntArrayList(32);
                int nonAir = 0;
                boolean isDirect = bBpe > Palette.BLOCK_PALETTE_MAX_BITS;
                for (int i = 0; i < TntConstants.SECTION_BLOCKS; i++) {
                    int val = isDirect ? scratch[i] : blockPal.paletteIndexToValue(scratch[i]);
                    if (val != AIR_STATE_ID) nonAir++;
                    int idx = localMap.get(val);
                    if (idx < 0) {
                        idx = localPal.size();
                        localMap.put(val, idx);
                        localPal.add(val);
                    }
                    scratch[i] = idx;
                }
                if (localPal.size() == 1) {
                    singleBlock = localPal.getInt(0);
                    blockNonAir = nonAir;
                } else {
                    blockPalette = localPal.toIntArray();
                    blockBits = Math.max(Palette.BLOCK_PALETTE_MIN_BITS, PackedIndices.ceilLog2(blockPalette.length));
                    blockData = PaletteUtil.pack(scratch, blockBits);
                    blockNonAir = nonAir;
                }
            }
        }

        Palette biomePal = sec.biomePalette();
        int biomeDim = biomePal.dimension();
        int singleBiome = -1;
        int[] biomePalette = null;
        long[] biomeData = null;
        int biomeBits = 0;

        int bioBpe = biomePal.bitsPerEntry();
        if (bioBpe == 0) {
            singleBiome = biomePal.singleValue();
        } else {
            IntArrayList list = PaletteOps.indirectPaletteList(biomePal);
            if (list != null) {
                biomePalette = list.toIntArray();
                biomeData = biomePal.indexedValues().clone();
                biomeBits = bioBpe;
            } else {
                int entryCount = biomeDim * biomeDim * biomeDim;
                int[] scratch = saveScratch();
                PaletteUtil.unpack(scratch, biomePal.indexedValues(), bioBpe);
                Int2IntOpenHashMap localMap = new Int2IntOpenHashMap(16);
                localMap.defaultReturnValue(-1);
                IntArrayList localPal = new IntArrayList(16);
                boolean isDirect = bioBpe > Palette.BIOME_PALETTE_MAX_BITS;
                for (int i = 0; i < entryCount; i++) {
                    int val = isDirect ? scratch[i] : biomePal.paletteIndexToValue(scratch[i]);
                    int idx = localMap.get(val);
                    if (idx < 0) {
                        idx = localPal.size();
                        localMap.put(val, idx);
                        localPal.add(val);
                    }
                    scratch[i] = idx;
                }
                if (localPal.size() == 1) {
                    singleBiome = localPal.getInt(0);
                } else {
                    biomePalette = localPal.toIntArray();
                    biomeBits = Math.max(Palette.BIOME_PALETTE_MIN_BITS, PackedIndices.ceilLog2(biomePalette.length));
                    biomeData = PaletteUtil.pack(
                            entryCount == scratch.length ? scratch : java.util.Arrays.copyOf(scratch, entryCount),
                            biomeBits);
                }
            }
        }

        return new TntSection(singleBlock, blockPalette, blockData, blockBits, blockNonAir,
                singleBiome, biomePalette, biomeData, biomeBits, biomeDim);
    }

    private static List<TntBlockEntity> extractBlockEntities(Chunk chunk) {
        Int2ObjectOpenHashMap<Block> entries = PaletteOps.getBlockEntitiesMap(chunk);
        if (entries != null) {
            if (entries.isEmpty()) return List.of();
            List<TntBlockEntity> list = new ArrayList<>(entries.size());
            for (Int2ObjectMap.Entry<Block> entry : entries.int2ObjectEntrySet()) {
                Block block = entry.getValue();
                if (!block.hasNbt() && block.handler() == null) continue;
                int key = entry.getIntKey();
                int x = CoordConversion.chunkBlockIndexGetX(key);
                int y = CoordConversion.chunkBlockIndexGetY(key);
                int z = CoordConversion.chunkBlockIndexGetZ(key);
                String id = resolveBlockEntityId(block);
                list.add(new TntBlockEntity(x, y, z, id, block.nbt()));
            }
            if (list.size() > 1) {
                list.sort(Comparator.comparingInt(be -> (be.y() << 8) | (be.z() << 4) | be.x()));
            }
            return list;
        }
        // Fallback: scan non-air sections
        List<TntBlockEntity> list = new ArrayList<>();
        int minY = chunk.getMinSection() * 16;
        List<Section> sections = chunk.getSections();
        for (int s = 0; s < sections.size(); s++) {
            if (sections.get(s).blockPalette().isEmpty()) continue;
            int baseY = minY + (s << 4);
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        Block b = chunk.getBlock(x, baseY + y, z, Block.Getter.Condition.CACHED);
                        if (b != null && (b.hasNbt() || b.handler() != null)) {
                            list.add(new TntBlockEntity(x, baseY + y, z, resolveBlockEntityId(b), b.nbt()));
                        }
                    }
                }
            }
        }
        return list;
    }

    private static String resolveBlockEntityId(Block block) {
        BlockHandler handler = block.handler();
        if (handler != null) return handler.getKey().asString();
        BlockEntityType type = block.blockEntityType();
        if (type != null) return type.name();
        return block.name();
    }
}
