package dev.emortal.tnt.core.world;

import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkHolderManager;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.NewChunkHolder;
import dev.emortal.tnt.core.config.Config;
import dev.emortal.tnt.core.format.TntReader;
import dev.emortal.tnt.core.format.TntWriter;
import dev.emortal.tnt.core.generator.TntGenerator;
import dev.emortal.tnt.core.source.RegionalTntSource;
import dev.emortal.tnt.core.source.TntSource;
import dev.emortal.tnt.core.util.CoordConversion;
import dev.emortal.tnt.core.util.FoliaUtil;
import dev.emortal.tnt.core.util.ShutdownExecutor;
import dev.emortal.tnt.core.util.TaskFutures;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;
import org.jetbrains.annotations.Nullable;
import org.joml.Vector2i;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.*;
import java.util.concurrent.CompletableFuture;

/** Saves a world while it is being used, with batched main-thread snapshots and incremental group/region reuse */
public final class WorldSaver {
    private static final int CONVERSIONS_IN_FLIGHT = 64;
    private static final int BATCH_CHUNKS_PER_TURN = 64;
    private static final long MAX_SNAPSHOT_TURN_NANOS = 4_000_000;
    private static final int[][] SELF_AND_NEIGHBORS = {{0, 0}, {1, 0}, {-1, 0}, {0, 1}, {0, -1}};

    private WorldSaver() {
    }

    /**
     * @param loadChunks whether to load the chunks of the selector that aren't loaded yet, otherwise they are left out
     * @return completed exceptionally if the world could not be saved
     */
    public static CompletableFuture<Void> save(TntSource source, World world, TntWorldAccess worldAccess, Config config, BlockSelector selector, boolean loadChunks, byte[] userData) {
        return CompletableFuture.runAsync(() -> {
            dev.emortal.tnt.core.source.FileTntSource.setThreadFsync(config.fsync());
            try {
                saveNow(source, world, worldAccess, config, selector, loadChunks, userData);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            } finally {
                dev.emortal.tnt.core.source.FileTntSource.clearThreadFsync();
            }
        }, TaskFutures.VIRTUAL_THREAD_EXECUTOR);
    }

    /**
     * Flushes a specific set of dirty regions in a regional world asynchronously without touching other regions.
     * Used by lazy-mode dirty-chunk flush-on-unload to keep RAM bounded even with heavy edits between autosaves.
     */
    public static CompletableFuture<Void> flushRegions(RegionalTntSource regional, Set<Long> targetRegions, World world,
                                                       TntWorldAccess worldAccess, Config config, byte[] userData) {
        if (targetRegions.isEmpty()) return CompletableFuture.completedFuture(null);
        return CompletableFuture.runAsync(() -> {
            try {
                ServerLevel level = ((CraftWorld) world).getHandle();
                ChunkHolderManager manager = level.moonrise$getChunkTaskScheduler().chunkHolderManager;
                TntGenerator generator = TntGenerator.fromWorld(world);
                ChunkConverter.Options options = ChunkConverter.Options.of(config);
                int minSection = CoordConversion.sectionIndex(world.getMinHeight());
                int maxSection = CoordConversion.sectionIndex(world.getMaxHeight() - 1);
                int shift = regional.regionShift();
                long seed = world.getSeed();

                RegionalTntSource.Metadata existingMeta = regional.readMetadata();
                if (existingMeta == null || !Arrays.equals(existingMeta.userData(), userData)
                        || existingMeta.minSection() != minSection || existingMeta.maxSection() != maxSection
                        || existingMeta.seed() != seed) {
                    regional.writeMetadata(new RegionalTntSource.Metadata(shift, minSection, maxSection, seed, userData));
                }
                if (config.survival()) {
                    byte[] sidecar = captureSurvivalSidecar(world, level, worldAccess, generator, true);
                    if (sidecar.length > 0) regional.writeSidecarData(sidecar);
                }

                Map<Long, List<Vector2i>> regionChunks = new HashMap<>(targetRegions.size() * 2);
                for (NewChunkHolder holder : manager.getChunkHolders()) {
                    ChunkAccess chunk = holder.getCurrentChunk();
                    if (chunk == null) continue;
                    long rKey = CoordConversion.chunkIndex(holder.chunkX >> shift, holder.chunkZ >> shift);
                    if (!targetRegions.contains(rKey)) continue;
                    regionChunks.computeIfAbsent(rKey, _ -> new ArrayList<>()).add(new Vector2i(holder.chunkX, holder.chunkZ));
                }

                boolean sameSource = generator != null && regional.equals(generator.getSource());
                List<CompletableFuture<Void>> tasks = new ArrayList<>(targetRegions.size());
                for (long rKey : targetRegions) {
                    List<Vector2i> loaded = regionChunks.get(rKey);
                    if (loaded == null || loaded.isEmpty()) continue;
                    int rx = CoordConversion.chunkX(rKey);
                    int rz = CoordConversion.chunkZ(rKey);
                    tasks.add(CompletableFuture.runAsync(() -> {
                        dev.emortal.tnt.core.source.FileTntSource.setThreadFsync(config.fsync());
                        try {
                            saveOneRegion(regional, rx, rz, loaded, world, level, manager, worldAccess,
                                    config, BlockSelector.ALL, options, false, minSection, maxSection, sameSource, seed);
                            if (sameSource) generator.onRegionSaved(rx, rz);
                        } catch (IOException e) {
                            throw new UncheckedIOException(e);
                        } finally {
                            dev.emortal.tnt.core.source.FileTntSource.clearThreadFsync();
                        }
                    }, TaskFutures.VIRTUAL_THREAD_EXECUTOR));
                }
                TaskFutures.join(CompletableFuture.allOf(tasks.toArray(new CompletableFuture[0])));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }, TaskFutures.VIRTUAL_THREAD_EXECUTOR);
    }

    private static byte[] captureSurvivalSidecar(World world, ServerLevel level, TntWorldAccess worldAccess,
                                                 @Nullable TntGenerator generator, boolean compressOuter) {
        return TaskFutures.runForSave(worldAccess.getPlugin(), world, 0, 0, () -> {
            SurvivalDataStore store = generator == null ? null : generator.getSurvivalDataStore();
            if (store == null) {
                store = new SurvivalDataStore();
                if (generator != null) generator.setSurvivalDataStore(store);
            }
            return store.captureFromLevel(level, compressOuter);
        }).join();
    }

    private static void markChunkSaved(ChunkAccess chunk, ChunkHolderManager manager) {
        if (chunk instanceof NoUnloadLevelChunk tntChunk) {
            tntChunk.setTntDirty(false);
            tntChunk.persistentDataContainer.dirty(false);
            tntChunk.setLoadedEntityHash(entitySlicesHash(manager.getChunkHolder(tntChunk.locX, tntChunk.locZ)));
            tntChunk.setLoadedTicksHash(ChunkConverter.scheduledTicksHash(tntChunk));
        } else {
            chunk.tryMarkSaved();
            chunk.persistentDataContainer.dirty(false);
        }
    }

    private static boolean isChunkDirty(NewChunkHolder holder, ChunkAccess chunk) {
        if (chunk instanceof NoUnloadLevelChunk tntChunk) {
            return tntChunk.isTntDirty()
                    || ChunkConverter.scheduledTicksHash(chunk) != tntChunk.loadedTicksHash()
                    || entitySlicesHash(holder) != tntChunk.loadedEntityHash();
        }
        return chunk.isUnsaved() || chunk.persistentDataContainer.dirty();
    }

    private static void saveNow(TntSource source, World world, TntWorldAccess worldAccess, Config config, BlockSelector selector, boolean loadChunks, byte[] userData) throws IOException {
        ServerLevel level = ((CraftWorld) world).getHandle();
        ChunkHolderManager manager = level.moonrise$getChunkTaskScheduler().chunkHolderManager;
        TntGenerator generator = TntGenerator.fromWorld(world);
        ChunkConverter.Options options = ChunkConverter.Options.of(config);
        int minSection = CoordConversion.sectionIndex(world.getMinHeight());
        int maxSection = CoordConversion.sectionIndex(world.getMaxHeight() - 1);
        long seed = world.getSeed();
        boolean isRegional = source instanceof RegionalTntSource;
        byte[] sidecarData = config.survival() ? captureSurvivalSidecar(world, level, worldAccess, generator, isRegional) : new byte[0];

        // Multi-file regional world save: only open and rewrite regions containing dirty or newly created chunks!
        if (source instanceof RegionalTntSource regional) {
            saveRegional(regional, world, level, manager, worldAccess, config, selector, options, loadChunks, minSection, maxSection, seed, userData, sidecarData, generator);
            return;
        }

        // Try incremental save when saving back to an existing compatible TNT file (or lazy-loaded world)
        TntReader baseReader = null;
        boolean closeBaseReader = false;
        if (selector == BlockSelector.ALL && !loadChunks) {
            TntReader lazy = generator == null ? null : generator.lazyReader();
            if (lazy != null && isCompatibleForIncremental(lazy, config, minSection, maxSection)) {
                baseReader = lazy;
            } else if (source.size() > 0 && generator != null && source.equals(generator.getSource())) {
                try {
                    TntReader opened = TntReader.open(source, TntDataConverter.DEFAULT, true);
                    if (isCompatibleForIncremental(opened, config, minSection, maxSection)) {
                        baseReader = opened;
                        closeBaseReader = true;
                    } else {
                        opened.close();
                    }
                } catch (Exception _) {
                    // Existing file unreadable or incompatible, fall back to a full save
                }
            }
        }

        try {
            if (baseReader != null) {
                saveIncremental(source, null, world, level, manager, worldAccess, config, options, minSection, maxSection, seed, userData, sidecarData, baseReader);
                if (generator != null && source.equals(generator.getSource())) generator.onSingleFileSaved();
                return;
            }
            saveFull(source, world, level, manager, worldAccess, config, selector, options, loadChunks, minSection, maxSection, seed, userData, sidecarData);
            if (generator != null && source.equals(generator.getSource())) generator.onSingleFileSaved();
        } finally {
            if (closeBaseReader && baseReader != null) baseReader.close();
        }
    }

    /**
     * Saves a multi-file regional world by grouping loaded chunks by region {@code (cx >> shift, cz >> shift)}.
     * Regions that already exist on disk and have zero dirty chunks are skipped completely without even opening them;
     * dirty regions are incrementally updated in parallel (re-encoding only modified groups inside each touched region).
     */
    private static void saveRegional(RegionalTntSource regional, World world, ServerLevel level, ChunkHolderManager manager,
                                     TntWorldAccess worldAccess, Config config, BlockSelector selector, ChunkConverter.Options options,
                                     boolean loadChunks, int minSection, int maxSection, long seed, byte[] userData, byte[] sidecarData,
                                     @Nullable TntGenerator generator) throws IOException {
        int shift = regional.regionShift();
        // Write or update world.tntmeta if missing or metadata changed
        RegionalTntSource.Metadata existingMeta = regional.readMetadata();
        if (existingMeta == null || !Arrays.equals(existingMeta.userData(), userData)
                || existingMeta.minSection() != minSection || existingMeta.maxSection() != maxSection
                || existingMeta.seed() != seed) {
            regional.writeMetadata(new RegionalTntSource.Metadata(shift, minSection, maxSection, seed, userData));
        }
        if (config.survival() && sidecarData.length > 0) {
            regional.writeSidecarData(sidecarData);
        }

        // Group currently loaded (and selector-requested) chunks by region key
        Map<Long, List<Vector2i>> regionChunks = new HashMap<>();
        Set<Long> dirtyRegions = new HashSet<>();

        if (loadChunks) {
            selector.forEachChunk(pos -> {
                long rKey = CoordConversion.chunkIndex(pos.x >> shift, pos.y >> shift);
                regionChunks.computeIfAbsent(rKey, _ -> new ArrayList<>()).add(new Vector2i(pos));
                dirtyRegions.add(rKey);
            });
        }

        boolean sameSource = generator != null && regional.equals(generator.getSource());
        for (NewChunkHolder holder : manager.getChunkHolders()) {
            ChunkAccess chunk = holder.getCurrentChunk();
            if (chunk == null || !selector.testChunk(holder.chunkX, holder.chunkZ)) continue;
            int rx = holder.chunkX >> shift;
            int rz = holder.chunkZ >> shift;
            long rKey = CoordConversion.chunkIndex(rx, rz);
            regionChunks.computeIfAbsent(rKey, _ -> new ArrayList<>()).add(new Vector2i(holder.chunkX, holder.chunkZ));
            if (dirtyRegions.contains(rKey)) continue;
            if (!sameSource || !regional.regionExists(rx, rz)) {
                dirtyRegions.add(rKey);
            } else if (isChunkDirty(holder, chunk)) {
                dirtyRegions.add(rKey);
            }
        }

        if (dirtyRegions.isEmpty()) return;

        // Save each dirty region (parallel across multiple dirty regions)
        List<CompletableFuture<Void>> tasks = new ArrayList<>(dirtyRegions.size());
        for (long rKey : dirtyRegions) {
            int rx = CoordConversion.chunkX(rKey);
            int rz = CoordConversion.chunkZ(rKey);
            List<Vector2i> loadedInRegion = regionChunks.getOrDefault(rKey, List.of());
            tasks.add(CompletableFuture.runAsync(() -> {
                dev.emortal.tnt.core.source.FileTntSource.setThreadFsync(config.fsync());
                try {
                    saveOneRegion(regional, rx, rz, loadedInRegion, world, level, manager, worldAccess,
                            config, selector, options, loadChunks, minSection, maxSection, sameSource, seed);
                    if (sameSource) generator.onRegionSaved(rx, rz);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                } finally {
                    dev.emortal.tnt.core.source.FileTntSource.clearThreadFsync();
                }
            }, TaskFutures.VIRTUAL_THREAD_EXECUTOR));
        }
        TaskFutures.join(CompletableFuture.allOf(tasks.toArray(new CompletableFuture[0])));
    }

    @SuppressWarnings("unchecked")
    private static void saveOneRegion(RegionalTntSource regional, int rx, int rz, List<Vector2i> loadedInRegion,
                                      World world, ServerLevel level, ChunkHolderManager manager, TntWorldAccess worldAccess,
                                      Config config, BlockSelector selector, ChunkConverter.Options options,
                                      boolean loadChunks, int minSection, int maxSection, boolean sameSource, long seed) throws IOException {
        TntSource regionSource = regional.regionSource(rx, rz);
        if (sameSource && selector == BlockSelector.ALL && !loadChunks && regional.regionExists(rx, rz)) {
            try (TntReader baseReader = TntReader.open(regionSource, TntDataConverter.DEFAULT, true)) {
                if (isCompatibleForIncremental(baseReader, config, minSection, maxSection)) {
                    saveIncremental(regionSource, loadedInRegion, world, level, manager, worldAccess,
                            config, options, minSection, maxSection, seed, new byte[0], null, baseReader);
                    return;
                }
            } catch (Exception _) {
                // Corrupt or incompatible region file, rewrite region from loaded chunks
            }
        }

        // Full save of this single region
        List<LevelChunkSection> levelSections = new ArrayList<>();
        List<ChunkAccess> toClean = new ArrayList<>();
        Set<Long> seen = new HashSet<>(loadedInRegion.size() * 2 + 16);
        List<Vector2i> uniquePositions = new ArrayList<>(loadedInRegion.size());
        for (Vector2i p : loadedInRegion) {
            if (!seen.add(CoordConversion.chunkIndex(p.x, p.y))) continue;
            uniquePositions.add(p);
            NewChunkHolder holder = manager.getChunkHolder(p.x, p.y);
            ChunkAccess chunk = holder == null ? null : holder.getCurrentChunk();
            if (chunk == null) continue;
            toClean.add(chunk);
            Collections.addAll(levelSections, chunk.getSections());
        }
        int groupSize = config.resolveGroupSize();
        TntWriter writer = new TntWriter(minSection, maxSection, config.compression(), config.compressionLevel(),
                groupSize);
        writer.setSeed(seed);
        writer.addLevelPalettes(levelSections);
        sortPositions(uniquePositions);
        writePositions(writer, world, level, manager, worldAccess, selector, options, loadChunks, uniquePositions);
        writer.finish(regionSource, new byte[0]);
        for (ChunkAccess c : toClean) markChunkSaved(c, manager);
    }

    private static boolean isCompatibleForIncremental(TntReader reader, Config config, int minSection, int maxSection) {
        return reader.compression() == config.compression()
                && reader.isSectionYOrder()
                && reader.minSection() == minSection
                && reader.maxSection() == maxSection
                && reader.biomeEntries() == Sections.BIOME_ENTRIES
                && reader.dataVersion() == TntDataConverter.currentDataVersion();
    }

    /**
     * Copies untouched groups byte-for-byte directly from {@code baseReader} without snapshotting, encoding, or
     * re-compressing them, and only re-encodes groups containing modified or newly added chunks.
     * When {@code regionLoaded} is non-null, scans only loaded chunks within that region; otherwise scans all
     * loaded holders in {@code manager}.
     */
    private static void saveIncremental(TntSource source, @Nullable List<Vector2i> regionLoaded, World world,
                                        ServerLevel level, ChunkHolderManager manager, TntWorldAccess worldAccess,
                                        Config config, ChunkConverter.Options options, int minSection, int maxSection,
                                        long seed, byte[] userData, byte @Nullable [] sidecarData,
                                        TntReader baseReader) throws IOException {
        int groupCount = baseReader.groupCount();
        boolean[] groupDirty = new boolean[groupCount];
        List<Vector2i> dirtyPositions = new ArrayList<>();
        LongOpenHashSet seenDirty = new LongOpenHashSet();
        List<ChunkAccess> chunksToMarkClean = new ArrayList<>();

        if (regionLoaded != null) {
            for (Vector2i p : regionLoaded) {
                NewChunkHolder holder = manager.getChunkHolder(p.x, p.y);
                ChunkAccess chunk = holder == null ? null : holder.getCurrentChunk();
                if (chunk != null) markDirtyGroupOrNew(holder, chunk, baseReader, groupDirty, seenDirty, dirtyPositions);
            }
        } else {
            for (NewChunkHolder holder : manager.getChunkHolders()) {
                ChunkAccess chunk = holder.getCurrentChunk();
                if (chunk != null) markDirtyGroupOrNew(holder, chunk, baseReader, groupDirty, seenDirty, dirtyPositions);
            }
        }

        // Collect loaded chunks in dirty groups and track any groups with unloaded lazy siblings to preserve
        List<Integer> dirtyGroupsWithUnloadedSiblings = null;
        for (int g = 0; g < groupCount; g++) {
            if (!groupDirty[g]) continue;
            TntReader.Group grp = baseReader.group(g);
            boolean hasUnloaded = false;
            for (int i = 0; i < grp.chunks(); i++) {
                int cx = grp.chunkX(i);
                int cz = grp.chunkZ(i);
                NewChunkHolder h = manager.getChunkHolder(cx, cz);
                if (h != null && h.getCurrentChunk() != null) {
                    if (seenDirty.add(CoordConversion.chunkIndex(cx, cz))) {
                        dirtyPositions.add(new Vector2i(cx, cz));
                    }
                } else {
                    hasUnloaded = true;
                }
            }
            if (hasUnloaded) {
                if (dirtyGroupsWithUnloadedSiblings == null) dirtyGroupsWithUnloadedSiblings = new ArrayList<>();
                dirtyGroupsWithUnloadedSiblings.add(g);
            }
        }

        int groupSize = config.resolveGroupSize();
        TntWriter writer = new TntWriter(minSection, maxSection, config.compression(), config.compressionLevel(), groupSize);
        writer.seedForIncremental(baseReader);
        writer.setSeed(seed);
        if (sidecarData != null && config.survival()) writer.setSidecarData(sidecarData);

        for (int g = 0; g < groupCount; g++) {
            if (!groupDirty[g]) writer.addVerbatimGroupRef(baseReader, g);
        }

        if (dirtyGroupsWithUnloadedSiblings != null) {
            for (int g : dirtyGroupsWithUnloadedSiblings) {
                baseReader.decodeGroup(g, chunk -> {
                    NewChunkHolder h = manager.getChunkHolder(chunk.x(), chunk.z());
                    if (h == null || h.getCurrentChunk() == null) writer.add(chunk);
                }, true);
            }
        }

        if (!dirtyPositions.isEmpty()) {
            List<LevelChunkSection> dirtySections = new ArrayList<>(dirtyPositions.size() * (maxSection - minSection + 1));
            for (Vector2i p : dirtyPositions) {
                NewChunkHolder holder = manager.getChunkHolder(p.x, p.y);
                ChunkAccess chunk = holder == null ? null : holder.getCurrentChunk();
                if (chunk == null) continue;
                Collections.addAll(dirtySections, chunk.getSections());
                chunksToMarkClean.add(chunk);
            }
            writer.addLevelPalettes(dirtySections);
            sortPositions(dirtyPositions);
            writePositions(writer, world, level, manager, worldAccess, BlockSelector.ALL, options, false, dirtyPositions);
        }

        writer.finish(source, userData);
        for (ChunkAccess c : chunksToMarkClean) markChunkSaved(c, manager);
    }

    private static void markDirtyGroupOrNew(NewChunkHolder holder, ChunkAccess chunk, TntReader baseReader,
                                            boolean[] groupDirty, LongOpenHashSet seenDirty, List<Vector2i> dirtyPositions) {
        int gIdx = baseReader.groupIndexOf(holder.chunkX, holder.chunkZ);
        if (gIdx < 0) {
            if (seenDirty.add(CoordConversion.chunkIndex(holder.chunkX, holder.chunkZ))) {
                dirtyPositions.add(new Vector2i(holder.chunkX, holder.chunkZ));
            }
            return;
        }
        if (!groupDirty[gIdx] && isChunkDirty(holder, chunk)) {
            groupDirty[gIdx] = true;
        }
    }

    /** Fast deterministic hash of persistent non-player entities in a chunk for incremental save change detection */
    public static int entitySlicesHash(@Nullable NewChunkHolder holder) {
        if (holder == null) return 0;
        var slices = holder.getEntityChunk();
        if (slices == null || slices.isEmpty()) return 0;
        int h = 0;
        for (net.minecraft.world.entity.Entity e : slices.getAllEntities()) {
            if (e instanceof net.minecraft.world.entity.player.Player) continue;
            int eh = e.getId() * 31
                    + (int) Math.floor(e.getX() * 16.0) * 131
                    + (int) Math.floor(e.getY() * 16.0) * 17
                    + (int) Math.floor(e.getZ() * 16.0) * 73;
            h ^= eh;
            h += 0x9E3779B9;
        }
        return h;
    }

    @SuppressWarnings("unchecked")
    private static void saveFull(TntSource source, World world, ServerLevel level, ChunkHolderManager manager,
                                 TntWorldAccess worldAccess, Config config, BlockSelector selector, ChunkConverter.Options options,
                                 boolean loadChunks, int minSection, int maxSection, long seed, byte[] userData, byte[] sidecarData) throws IOException {
        Set<Vector2i> unsorted = new HashSet<>();
        if (loadChunks) selector.forEachChunk(pos -> unsorted.add(new Vector2i(pos)));

        List<LevelChunkSection> levelSections = new ArrayList<>();
        List<ChunkAccess> toClean = new ArrayList<>();

        for (NewChunkHolder holder : manager.getChunkHolders()) {
            ChunkAccess chunk = holder.getCurrentChunk();
            if (chunk == null || !selector.testChunk(holder.chunkX, holder.chunkZ)) continue;
            unsorted.add(new Vector2i(holder.chunkX, holder.chunkZ));
            toClean.add(chunk);
            Collections.addAll(levelSections, chunk.getSections());
        }

        int groupSize = config.resolveGroupSize();
        TntWriter writer = new TntWriter(minSection, maxSection, config.compression(), config.compressionLevel(),
                groupSize);
        writer.setReleaseLightBuffers(true);
        writer.setSeed(seed);
        if (config.survival()) writer.setSidecarData(sidecarData);

        writer.addLevelPalettes(levelSections);

        List<Vector2i> positions = new ArrayList<>(unsorted);
        sortPositions(positions);
        writePositions(writer, world, level, manager, worldAccess, selector, options, loadChunks, positions);
        writer.finish(source, userData);
        for (ChunkAccess c : toClean) markChunkSaved(c, manager);
    }

    private static void sortPositions(List<Vector2i> positions) {
        positions.sort(Comparator.comparingLong(p -> TntWriter.mortonOrderKey(p.x, p.y)));
    }

    private static void writePositions(TntWriter writer, World world, ServerLevel level, ChunkHolderManager manager,
                                       TntWorldAccess worldAccess, BlockSelector selector, ChunkConverter.Options options,
                                       boolean loadChunks, List<Vector2i> positions) {
        boolean snapshotTicking = options.ticks() && !FoliaUtil.isFolia() && !ShutdownExecutor.isRunning();
        Map<Long, ChunkConverter.Snapshot> snapshots = snapshotTicking
                ? snapshotTickingChunks(worldAccess, level, positions, selector, options)
                : new HashMap<>();

        // Fast batched main-thread snapshot path on Paper when chunks are already loaded
        if (!FoliaUtil.isFolia() && !loadChunks) {
            int total = positions.size();
            int cursor = 0;
            ArrayDeque<CompletableFuture<List<@Nullable TntChunk>>> inFlightBatches = new ArrayDeque<>();
            while (cursor < total || !inFlightBatches.isEmpty()) {
                while (inFlightBatches.size() < 4 && cursor < total) {
                    int start = cursor;
                    int end = Math.min(total, start + BATCH_CHUNKS_PER_TURN);
                    cursor = end;
                    List<Vector2i> batch = positions.subList(start, end);
                    List<ChunkConverter.Snapshot> preSnapshotted = new ArrayList<>(batch.size());
                    boolean needMain = false;
                    for (Vector2i p : batch) {
                        ChunkConverter.Snapshot s = snapshots.remove(CoordConversion.chunkIndex(p.x, p.y));
                        preSnapshotted.add(s);
                        if (s == null) needMain = true;
                    }
                    CompletableFuture<List<ChunkConverter.@Nullable Snapshot>> snapFuture = needMain
                            ? snapshotBatchBounded(worldAccess, world, level, manager, selector, options, snapshotTicking, batch, preSnapshotted)
                            : CompletableFuture.completedFuture(preSnapshotted);
                    inFlightBatches.add(snapFuture.thenApplyAsync(batchSnaps -> {
                        List<@Nullable TntChunk> converted = new ArrayList<>(batchSnaps.size());
                        for (ChunkConverter.Snapshot snap : batchSnaps) {
                            converted.add(ChunkConverter.finishSnapshot(snap));
                        }
                        return converted;
                    }, TaskFutures.CODEC_EXECUTOR));
                }
                List<@Nullable TntChunk> done = TaskFutures.join(inFlightBatches.poll());
                for (TntChunk c : done) {
                    if (c != null) writer.add(c);
                }
            }
            return;
        }

        // Legacy / Folia / loadChunks per-chunk path
        Iterator<Vector2i> remaining = positions.iterator();
        ArrayDeque<CompletableFuture<@Nullable TntChunk>> inFlight = new ArrayDeque<>();
        while (true) {
            while (inFlight.size() < CONVERSIONS_IN_FLIGHT && remaining.hasNext()) {
                Vector2i pos = remaining.next();
                ChunkConverter.Snapshot snapshot = snapshots.remove(CoordConversion.chunkIndex(pos.x, pos.y));
                boolean ticks = options.ticks() && (!snapshotTicking || loadChunks || snapshot != null);
                inFlight.add(ChunkConverter.convert(world, pos.x, pos.y, worldAccess, selector, options.withTicks(ticks), loadChunks, snapshot));
            }
            CompletableFuture<@Nullable TntChunk> next = inFlight.poll();
            if (next == null) break;
            TntChunk chunk = next.join();
            if (chunk != null) writer.add(chunk);
        }
    }

    /**
     * Snapshots a batch of chunks on the main thread while honoring {@link #MAX_SNAPSHOT_TURN_NANOS} so dense
     * chest/entity chunks never cause a single-tick stall.
     */
    private static CompletableFuture<List<ChunkConverter.@Nullable Snapshot>> snapshotBatchBounded(
            TntWorldAccess worldAccess, World world, ServerLevel level, ChunkHolderManager manager,
            BlockSelector selector, ChunkConverter.Options options, boolean snapshotTicking,
            List<Vector2i> batch, List<ChunkConverter.@Nullable Snapshot> preSnapshotted) {
        CompletableFuture<List<ChunkConverter.@Nullable Snapshot>> future = new CompletableFuture<>();
        List<ChunkConverter.@Nullable Snapshot> out = new ArrayList<>(batch.size());
        int[] index = {0};
        Runnable[] step = new Runnable[1];
        step[0] = () -> {
            long deadline = System.nanoTime() + MAX_SNAPSHOT_TURN_NANOS;
            boolean ticks = options.ticks() && !snapshotTicking;
            ChunkConverter.Options snapOpts = options.withTicks(ticks);
            while (index[0] < batch.size()) {
                int i = index[0]++;
                ChunkConverter.Snapshot existing = preSnapshotted.get(i);
                if (existing != null) {
                    out.add(existing);
                    continue;
                }
                Vector2i p = batch.get(i);
                NewChunkHolder holder = manager.getChunkHolder(p.x, p.y);
                ChunkAccess chunk = holder == null ? null : holder.getCurrentChunk();
                if (chunk == null) {
                    out.add(null);
                    continue;
                }
                out.add(ChunkConverter.snapshot(holder, chunk, level, worldAccess, selector, snapOpts));
                if (index[0] < batch.size() && (i & 7) == 7 && System.nanoTime() >= deadline) {
                    TaskFutures.runForSave(worldAccess.getPlugin(), world, 0, 0, () -> {
                        step[0].run();
                        return null;
                    }).exceptionally(e -> {
                        future.completeExceptionally(e);
                        return null;
                    });
                    return;
                }
            }
            future.complete(out);
        };
        TaskFutures.runForSave(worldAccess.getPlugin(), world, 0, 0, () -> {
            step[0].run();
            return null;
        }).exceptionally(e -> {
            future.completeExceptionally(e);
            return null;
        });
        return future;
    }

    private static Map<Long, ChunkConverter.Snapshot> snapshotTickingChunks(TntWorldAccess worldAccess, ServerLevel level, List<Vector2i> positions, BlockSelector selector, ChunkConverter.Options options) {
        return TaskFutures.runForSave(worldAccess.getPlugin(), level.getWorld(), 0, 0, () -> {
            ChunkHolderManager manager = level.moonrise$getChunkTaskScheduler().chunkHolderManager;
            Map<Long, ChunkConverter.Snapshot> snapshots = new HashMap<>();
            for (Vector2i pos : positions) {
                NewChunkHolder holder = manager.getChunkHolder(pos.x, pos.y);
                ChunkAccess chunk = holder == null ? null : holder.getCurrentChunk();
                if (chunk == null || !ChunkConverter.changesWithTicks(chunk)) continue;

                for (int[] offset : SELF_AND_NEIGHBORS) {
                    int x = pos.x + offset[0];
                    int z = pos.y + offset[1];
                    snapshots.computeIfAbsent(CoordConversion.chunkIndex(x, z), _ -> {
                        NewChunkHolder neighbor = manager.getChunkHolder(x, z);
                        if (neighbor == null || neighbor.getCurrentChunk() == null) return null;
                        return ChunkConverter.snapshot(neighbor, neighbor.getCurrentChunk(), level, worldAccess, selector, options);
                    });
                }
            }
            return snapshots;
        }).join();
    }
}
