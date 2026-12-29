package dev.emortal.tnt.core.generator;

import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkHolderManager;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.NewChunkHolder;
import dev.emortal.tnt.core.config.Config;
import dev.emortal.tnt.core.format.TntReader;
import dev.emortal.tnt.core.source.RegionalTntSource;
import dev.emortal.tnt.core.source.TntSource;
import dev.emortal.tnt.core.util.*;
import dev.emortal.tnt.core.world.*;
import io.papermc.paper.FeatureHooks;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.ticks.SavedTick;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.generator.CraftChunkData;
import org.bukkit.entity.Player;
import org.bukkit.generator.WorldInfo;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.function.Consumer;

/**
 * Creates the chunks of a world while its source is being read. Supports single-file ({@link TntSource}) and
 * multi-file regional ({@link RegionalTntSource}) worlds in both eager and lazy on-demand modes, with proactive
 * non-fork tile prefetching and optional clean-chunk unloading to keep RAM flat during long exploration.
 */
public class TntStreamLoader extends TntGenerator {
    private static final int MAX_OPEN_REGIONS = 64;
    private static final long EVICT_INTERVAL_TICKS = 200L; // 10 seconds
    private static final int MAX_EVICT_PER_SWEEP = 128;

    private final TntDataConverter dataConverter;
    private @Nullable Decoding decoding;
    private volatile @Nullable LazyBackend lazy;
    private volatile @Nullable ScheduledTask evictTask;

    /** @param source null for an empty world */
    public TntStreamLoader(Config config, @Nullable TntSource source, TntWorldAccess worldAccess) {
        this(config, source, worldAccess, TntDataConverter.DEFAULT);
    }

    public TntStreamLoader(Config config, @Nullable TntSource source, TntWorldAccess worldAccess, TntDataConverter dataConverter) {
        super(config, source, worldAccess);
        this.dataConverter = dataConverter;
    }

    @Override
    public void prefetchAround(int chunkX, int chunkZ) {
        LazyBackend backend = this.lazy;
        if (backend == null || backend.isClosed()) return;
        int radius = FeatureHooks.getViewDistance(backend.level()) + 3;
        backend.prefetchAround(chunkX, chunkZ, radius);
    }

    /**
     * Proactively decodes and inserts all unmaterialized lazy groups within {@code radius} chunks of
     * {@code (chunkX, chunkZ)} directly at {@code ChunkStatus.FULL}, bypassing ProtoChunk and Starlight.
     */
    public CompletableFuture<Integer> prefetchAroundAsync(int chunkX, int chunkZ, int radius) {
        LazyBackend backend = this.lazy;
        if (backend == null || backend.isClosed()) return CompletableFuture.completedFuture(0);
        return backend.prefetchAround(chunkX, chunkZ, radius);
    }

    @Override
    protected boolean shouldVanillaGenerate(int chunkX, int chunkZ) {
        if (!getConfig().survival()) return false;
        LazyBackend backend = this.lazy;
        if (backend != null && !backend.isClosed()) {
            return !backend.hasSavedChunk(chunkX, chunkZ);
        }
        return true;
    }

    @Override
    public int evictCleanChunksNow() {
        LazyBackend backend = this.lazy;
        if (backend == null || backend.isClosed()) return 0;
        return backend.evictCleanChunks(Integer.MAX_VALUE, false);
    }

    @Override
    public CompletableFuture<Integer> flushDirtyAndEvictAsync() {
        LazyBackend backend = this.lazy;
        if (backend == null || backend.isClosed()) return CompletableFuture.completedFuture(0);
        return backend.flushDirtyAndEvict(Integer.MAX_VALUE);
    }

    @Override
    public void onRegionSaved(int regionX, int regionZ) {
        LazyBackend backend = this.lazy;
        if (backend != null) backend.onRegionSaved(regionX, regionZ);
    }

    @Override
    public void onSingleFileSaved() {
        LazyBackend backend = this.lazy;
        if (backend != null) backend.onSingleFileSaved();
    }

    @Override
    public @Nullable TntReader lazyReader() {
        LazyBackend backend = this.lazy;
        return backend == null ? null : backend.singleReader();
    }

    @Override
    public void close() {
        ScheduledTask task = this.evictTask;
        this.evictTask = null;
        if (task != null) task.cancel();
        LazyBackend backend = this.lazy;
        this.lazy = null;
        if (backend != null) backend.close();
    }

    @Override
    public void prepare() throws IOException {
        TntSource source = getSource();
        if (source == null) return;
        if (source instanceof RegionalTntSource regional) {
            RegionalTntSource.Metadata meta = regional.readMetadata();
            if (meta != null) {
                setUserData(meta.userData());
                if (meta.seed() != 0L) setSeed(meta.seed());
            }
            if (getConfig().survival()) {
                setSurvivalDataStore(SurvivalDataStore.deserialize(regional.readSidecarData()));
            }
            return;
        }
        decoding = new Decoding(source, getConfig().lazyLoad());
        if (getConfig().survival()) {
            // Ensure persisted seed and survival sidecar data are ready before WorldCreator builds the level
            TntReader reader = TaskFutures.join(decoding.readerFuture);
            if (reader.seed() != 0L) setSeed(reader.seed());
            setSurvivalDataStore(SurvivalDataStore.deserialize(reader.sidecarData()));
        }
    }

    @Override
    public CompletableFuture<Void> load(World world) {
        ServerLevel level = ((CraftWorld) world).getHandle();
        boolean survival = getConfig().survival();
        if (survival) {
            SurvivalDataStore store = getSurvivalDataStore();
            if (store == null) {
                store = new SurvivalDataStore();
                setSurvivalDataStore(store);
            }
            store.unpackToLevel(level);
        }
        ChunkInserter inserter = new ChunkInserter(level, getWorldAccess());
        TntSource source = getSource();

        if (source instanceof RegionalTntSource regional) {
            return loadRegional(regional, level, inserter);
        }

        Decoding decoding = this.decoding;
        this.decoding = null;
        if (decoding == null) {
            return inserter.finishAfter(CompletableFuture.completedFuture(null), !survival);
        }

        if (getConfig().lazyLoad()) {
            return decoding.readerFuture.thenCompose(reader -> {
                if (reader.seed() != 0L && getSeed() == 0L) setSeed(reader.seed());
                SingleFileLazyState state = new SingleFileLazyState(source, reader, dataConverter, level, getConfig(), getWorldAccess());
                this.lazy = state;
                startEvictionIfEnabled(state);
                int radius = FeatureHooks.getViewDistance(level) + 2;
                int spawnCx = getConfig().spawn().getBlockX() >> 4;
                int spawnCz = getConfig().spawn().getBlockZ() >> 4;
                Set<Integer> spawnGroups = new HashSet<>();
                for (int x = spawnCx - radius; x <= spawnCx + radius; x++) {
                    for (int z = spawnCz - radius; z <= spawnCz + radius; z++) {
                        int g = reader.groupIndexOf(x, z);
                        if (g >= 0) spawnGroups.add(g);
                    }
                }
                List<CompletableFuture<Void>> spawnTasks = new ArrayList<>(spawnGroups.size());
                for (int gIdx : spawnGroups) {
                    state.groupStates.set(gIdx, LazyBackend.STATE_MATERIALIZED);
                    spawnTasks.add(CompletableFuture.runAsync(() ->
                            reader.decodeGroup(gIdx, chunk -> {
                                state.markMaterialized(CoordConversion.chunkIndex(chunk.x(), chunk.z()));
                                inserter.add(PreparedChunk.create(level, chunk, getConfig(), getWorldAccess(), false));
                            }, false), TaskFutures.CODEC_EXECUTOR));
                }
                return inserter.finishAfter(CompletableFuture.allOf(spawnTasks.toArray(new CompletableFuture[0])), !survival);
            });
        }

        CompletableFuture<Void> prepared = decoding.sendTo(chunk ->
                inserter.add(PreparedChunk.create(level, chunk, getConfig(), getWorldAccess(), false)));
        return inserter.finishAfter(prepared, !survival);
    }

    private CompletableFuture<Void> loadRegional(RegionalTntSource regional, ServerLevel level, ChunkInserter inserter) {
        boolean survival = getConfig().survival();
        if (getConfig().lazyLoad()) {
            RegionalLazyState state = new RegionalLazyState(regional, dataConverter, level, getConfig(), getWorldAccess());
            this.lazy = state;
            startEvictionIfEnabled(state);

            int radius = FeatureHooks.getViewDistance(level) + 2;
            int spawnCx = getConfig().spawn().getBlockX() >> 4;
            int spawnCz = getConfig().spawn().getBlockZ() >> 4;
            int shift = regional.regionShift();
            int minRx = (spawnCx - radius) >> shift;
            int maxRx = (spawnCx + radius) >> shift;
            int minRz = (spawnCz - radius) >> shift;
            int maxRz = (spawnCz + radius) >> shift;

            List<CompletableFuture<Void>> tasks = new ArrayList<>();
            for (int rx = minRx; rx <= maxRx; rx++) {
                for (int rz = minRz; rz <= maxRz; rz++) {
                    if (!regional.regionExists(rx, rz)) continue;
                    final int frx = rx, frz = rz;
                    tasks.add(CompletableFuture.runAsync(() -> {
                        RegionEntry entry = state.getOrOpenRegion(frx, frz);
                        if (entry == null) return;
                        Set<Integer> groups = new HashSet<>();
                        int rMinX = Math.max(spawnCx - radius, frx << shift);
                        int rMaxX = Math.min(spawnCx + radius, ((frx + 1) << shift) - 1);
                        int rMinZ = Math.max(spawnCz - radius, frz << shift);
                        int rMaxZ = Math.min(spawnCz + radius, ((frz + 1) << shift) - 1);
                        for (int x = rMinX; x <= rMaxX; x++) {
                            for (int z = rMinZ; z <= rMaxZ; z++) {
                                int g = entry.reader.groupIndexOf(x, z);
                                if (g >= 0) groups.add(g);
                            }
                        }
                        for (int gIdx : groups) {
                            entry.groupStates.set(gIdx, LazyBackend.STATE_MATERIALIZED);
                            entry.reader.decodeGroup(gIdx, chunk -> {
                                state.markMaterialized(CoordConversion.chunkIndex(chunk.x(), chunk.z()));
                                inserter.add(PreparedChunk.create(level, chunk, getConfig(), getWorldAccess(), false));
                            }, false);
                        }
                    }, TaskFutures.CODEC_EXECUTOR));
                }
            }
            return inserter.finishAfter(CompletableFuture.allOf(tasks.toArray(new CompletableFuture[0])), !survival);
        }

        // Eager regional load: stream all existing region files in parallel
        CompletableFuture<Void> allRegions = CompletableFuture.runAsync(() -> {
            List<Long> regions;
            try {
                regions = regional.listRegions();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            List<CompletableFuture<Void>> tasks = new ArrayList<>(regions.size());
            for (long rKey : regions) {
                int rx = CoordConversion.chunkX(rKey);
                int rz = CoordConversion.chunkZ(rKey);
                tasks.add(CompletableFuture.runAsync(() -> {
                    try (TntReader reader = TntReader.open(regional.regionSource(rx, rz), dataConverter, false)) {
                        TaskFutures.join(reader.decode(chunk ->
                                inserter.add(PreparedChunk.create(level, chunk, getConfig(), getWorldAccess(), false)), false));
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                }, TaskFutures.CODEC_EXECUTOR));
            }
            TaskFutures.join(CompletableFuture.allOf(tasks.toArray(new CompletableFuture[0])));
        }, TaskFutures.CODEC_EXECUTOR);
        return inserter.finishAfter(allRegions, !survival);
    }

    private void startEvictionIfEnabled(LazyBackend backend) {
        if (!getConfig().lazyLoad() || FoliaUtil.isFolia()) return;
        this.evictTask = Bukkit.getGlobalRegionScheduler().runAtFixedRate(
                getWorldAccess().getPlugin(),
                _ -> {
                    if (!backend.isClosed()) backend.evictCleanChunks(MAX_EVICT_PER_SWEEP, true);
                },
                EVICT_INTERVAL_TICKS, EVICT_INTERVAL_TICKS
        );
    }

    /**
     * Off-thread Moonrise fallback hook for unprefetched lazy chunks (e.g. direct plugin {@code getChunkAt} calls).
     */
    @Override
    public void generateNoise(WorldInfo worldInfo, Random random, int chunkX, int chunkZ, ChunkData chunkData) {
        LazyBackend backend = this.lazy;
        if (backend == null || !(chunkData instanceof CraftChunkData craftData)) return;
        ChunkAccess access = craftData.getHandle();
        if (access == null) return;
        TntChunk chunk = backend.takeChunk(chunkX, chunkZ);
        if (chunk == null) return;
        backend.populateProtoChunk(access, chunk);
    }

    /** Shared base for single-file and regional lazy loading, proactive prefetching, and clean-chunk eviction */
    private abstract static class LazyBackend {
        protected static final long MAX_LAZY_INSERT_TURN_NANOS = 4_000_000;
        protected static final int LOCK_STRIPES = 64;
        protected static final int MAX_DECODED_CACHE = 256;
        static final int STATE_UNLOADED = 0;
        static final int STATE_PREFETCHING = 1;
        static final int STATE_MATERIALIZED = 2;

        final ServerLevel level;
        final Config config;
        final TntWorldAccess worldAccess;
        final Object[] lockStripes = new Object[LOCK_STRIPES];
        final ConcurrentHashMap<Long, TntChunk> decodedCache = new ConcurrentHashMap<>();
        private final Object materializedLock = new Object();
        private final it.unimi.dsi.fastutil.longs.LongOpenHashSet materializedPrimitive = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
        protected final Queue<PreparedChunk> readyToInsert = new ConcurrentLinkedQueue<>();
        protected final Queue<CompletableFuture<Void>> insertWaiters = new ConcurrentLinkedQueue<>();
        protected final AtomicBoolean insertScheduled = new AtomicBoolean();
        protected final AtomicBoolean dirtyFlushInFlight = new AtomicBoolean();
        protected final AtomicInteger totalDirectInserts = new AtomicInteger();
        volatile boolean closed;

        LazyBackend(ServerLevel level, Config config, TntWorldAccess worldAccess) {
            this.level = level;
            this.config = config;
            this.worldAccess = worldAccess;
            for (int i = 0; i < LOCK_STRIPES; i++) lockStripes[i] = new Object();
        }

        ServerLevel level() {
            return level;
        }

        boolean isClosed() {
            return closed;
        }

        @Nullable TntReader singleReader() {
            return null;
        }

        void onRegionSaved(int rx, int rz) {
        }

        void onSingleFileSaved() {
        }

        abstract boolean hasSavedChunk(int chunkX, int chunkZ);

        abstract CompletableFuture<Void> flushDirtyChunks(List<Long> dirtyChunkKeys, boolean forceSingleFile);

        abstract CompletableFuture<Integer> prefetchAround(int centerX, int centerZ, int radius);

        abstract @Nullable TntChunk takeChunk(int chunkX, int chunkZ);

        abstract void markChunkEvicted(int chunkX, int chunkZ);

        abstract void close();

        protected CompletableFuture<Void> enqueuePrepared(List<PreparedChunk> prepared) {
            if (closed || prepared.isEmpty()) return CompletableFuture.completedFuture(null);
            if (FoliaUtil.isFolia()) {
                List<CompletableFuture<Void>> regTasks = new ArrayList<>(prepared.size());
                for (PreparedChunk pc : prepared) {
                    regTasks.add(TaskFutures.runRegion(worldAccess.getPlugin(), level.getWorld(), pc.chunk().locX, pc.chunk().locZ, () -> {
                        if (!closed && insertPrefetched(pc)) totalDirectInserts.incrementAndGet();
                        return null;
                    }));
                }
                return CompletableFuture.allOf(regTasks.toArray(new CompletableFuture[0]));
            }
            CompletableFuture<Void> done = new CompletableFuture<>();
            for (PreparedChunk pc : prepared) readyToInsert.add(pc);
            insertWaiters.add(done);
            scheduleLazyInsert();
            return done;
        }

        private void scheduleLazyInsert() {
            if (insertScheduled.compareAndSet(false, true)) {
                TaskFutures.executeOnMain(worldAccess.getPlugin(), this::drainLazyInserts);
            }
        }

        private void drainLazyInserts() {
            if (closed) {
                insertScheduled.set(false);
                CompletableFuture<Void> w;
                while ((w = insertWaiters.poll()) != null) w.complete(null);
                return;
            }
            long deadline = System.nanoTime() + MAX_LAZY_INSERT_TURN_NANOS;
            PreparedChunk pc;
            while ((pc = readyToInsert.poll()) != null) {
                if (insertPrefetched(pc)) totalDirectInserts.incrementAndGet();
                if (System.nanoTime() >= deadline) break;
            }
            insertScheduled.set(false);
            if (!readyToInsert.isEmpty()) {
                scheduleLazyInsert();
            } else {
                CompletableFuture<Void> w;
                while ((w = insertWaiters.poll()) != null) w.complete(null);
            }
        }

        boolean isMaterialized(long key) {
            synchronized (materializedLock) {
                return materializedPrimitive.contains(key);
            }
        }

        void markMaterialized(long key) {
            synchronized (materializedLock) {
                materializedPrimitive.add(key);
            }
        }

        void unmarkMaterialized(long key) {
            synchronized (materializedLock) {
                materializedPrimitive.remove(key);
            }
        }

        void putDecodedCache(long key, TntChunk chunk) {
            if (decodedCache.size() >= MAX_DECODED_CACHE) {
                // Bounded cap prevents unvisited border chunks from accumulating indefinitely
                Iterator<Long> it = decodedCache.keySet().iterator();
                for (int i = 0; i < 32 && it.hasNext(); i++) {
                    it.next();
                    it.remove();
                }
            }
            decodedCache.put(key, chunk);
        }

        private boolean insertPrefetched(PreparedChunk pc) {
            long key = CoordConversion.chunkIndex(pc.chunk().locX, pc.chunk().locZ);
            decodedCache.remove(key);
            if (isMaterialized(key)) return false;
            boolean ok = ChunkInserter.tryInsertImmediately(level, worldAccess, pc);
            if (ok) {
                markMaterialized(key);
                decodedCache.remove(key);
            }
            return ok;
        }

        /**
         * Losslessly unloads clean out-of-range chunks immediately, and optionally schedules a background flush for
         * dirty out-of-range chunks so they are saved atomically and evicted on completion. Must run on main thread.
         */
        int evictCleanChunks(int maxToEvict, boolean scheduleDirtyFlush) {
            if (closed) return 0;
            EvictScan scan = scanEvictableChunks(maxToEvict);
            int unloaded = evictList(scan.clean());
            if (scheduleDirtyFlush && !scan.dirty().isEmpty() && dirtyFlushInFlight.compareAndSet(false, true)) {
                flushDirtyChunks(scan.dirty(), false).whenComplete((_, _) -> {
                    dirtyFlushInFlight.set(false);
                    if (!closed) {
                        TaskFutures.executeOnMain(worldAccess.getPlugin(), () -> evictCleanChunks(maxToEvict, false));
                    }
                });
            }
            return unloaded;
        }

        /** Flushes all out-of-range dirty chunks to disk first, then evicts all out-of-range clean chunks */
        CompletableFuture<Integer> flushDirtyAndEvict(int maxToEvict) {
            if (closed) return CompletableFuture.completedFuture(0);
            CompletableFuture<EvictScan> scanFuture = new CompletableFuture<>();
            TaskFutures.executeOnMain(worldAccess.getPlugin(), () -> {
                try {
                    scanFuture.complete(scanEvictableChunks(maxToEvict));
                } catch (Throwable t) {
                    scanFuture.completeExceptionally(t);
                }
            });
            return scanFuture.thenCompose(scan -> {
                int immediate = evictList(scan.clean());
                if (scan.dirty().isEmpty()) return CompletableFuture.completedFuture(immediate);
                return flushDirtyChunks(scan.dirty(), true).thenCompose(_ -> {
                    CompletableFuture<Integer> afterFuture = new CompletableFuture<>();
                    TaskFutures.executeOnMain(worldAccess.getPlugin(), () -> {
                        try {
                            afterFuture.complete(immediate + evictCleanChunks(maxToEvict, false));
                        } catch (Throwable t) {
                            afterFuture.completeExceptionally(t);
                        }
                    });
                    return afterFuture;
                });
            });
        }

        private record EvictScan(List<Long> clean, List<Long> dirty) {
        }

        private EvictScan scanEvictableChunks(int maxToEvict) {
            World bukkitWorld = level.getWorld();
            int keepRadius = FeatureHooks.getViewDistance(level) + 4;
            List<Player> players = bukkitWorld.getPlayers();
            int[] keepXs;
            int[] keepZs;
            if (!players.isEmpty()) {
                keepXs = new int[players.size()];
                keepZs = new int[players.size()];
                for (int i = 0; i < players.size(); i++) {
                    Location loc = players.get(i).getLocation();
                    keepXs[i] = loc.getBlockX() >> 4;
                    keepZs[i] = loc.getBlockZ() >> 4;
                }
            } else {
                keepXs = new int[]{config.spawn().getBlockX() >> 4};
                keepZs = new int[]{config.spawn().getBlockZ() >> 4};
            }

            ChunkHolderManager manager = level.moonrise$getChunkTaskScheduler().chunkHolderManager;
            List<Long> clean = new ArrayList<>();
            List<Long> dirty = new ArrayList<>();
            for (NewChunkHolder holder : manager.getChunkHolders()) {
                if (holder.isSafeToUnload() != null) continue;
                ChunkAccess access = holder.getCurrentChunk();
                if (!(access instanceof LevelChunk levelChunk)) continue;
                int cx = holder.chunkX;
                int cz = holder.chunkZ;
                boolean nearPlayer = false;
                for (int i = 0; i < keepXs.length; i++) {
                    if (Math.abs(cx - keepXs[i]) <= keepRadius && Math.abs(cz - keepZs[i]) <= keepRadius) {
                        nearPlayer = true;
                        break;
                    }
                }
                if (nearPlayer) continue;
                long key = CoordConversion.chunkIndex(cx, cz);
                if (levelChunk instanceof NoUnloadLevelChunk tntChunk) {
                    boolean chunkDirty = tntChunk.isTntDirty()
                            || ChunkConverter.scheduledTicksHash(tntChunk) != tntChunk.loadedTicksHash()
                            || WorldSaver.entitySlicesHash(holder) != tntChunk.loadedEntityHash();
                    if (chunkDirty) {
                        dirty.add(key);
                    } else if (clean.size() < maxToEvict) {
                        clean.add(key);
                    }
                } else if (config.survival()) {
                    // Newly generated vanilla survival chunk: clean only once flushed to TNT
                    boolean chunkDirty = levelChunk.isUnsaved()
                            || levelChunk.persistentDataContainer.dirty()
                            || !hasSavedChunk(cx, cz);
                    if (chunkDirty) {
                        dirty.add(key);
                    } else if (clean.size() < maxToEvict) {
                        clean.add(key);
                    }
                }
            }
            return new EvictScan(clean, dirty);
        }

        private int evictList(List<Long> keys) {
            int unloaded = 0;
            for (long key : keys) {
                int cx = CoordConversion.chunkX(key);
                int cz = CoordConversion.chunkZ(key);
                if (ChunkUtils.tryEvictCleanChunk(level, cx, cz)) {
                    unmarkMaterialized(key);
                    decodedCache.remove(key);
                    markChunkEvicted(cx, cz);
                    unloaded++;
                }
            }
            return unloaded;
        }

        void populateProtoChunk(ChunkAccess access, TntChunk chunk) {
            boolean tickingBlocks = config.gamerules().get("random_tick_speed") instanceof Number speed && speed.intValue() > 0;
            LevelChunkSection[] targetSections = access.getSections();
            TntSection[] srcSections = chunk.sections();
            ChunkPos pos = access.getPos();
            int len = Math.min(targetSections.length, srcSections.length);
            boolean[] emptySections = new boolean[targetSections.length];
            for (int i = 0; i < len; i++) {
                targetSections[i] = srcSections[i].createLevelSection(level, pos, level.getMinSectionY() + i, tickingBlocks, false);
                emptySections[i] = targetSections[i].hasOnlyAir();
            }

            if (chunk.blockLight() != null && chunk.skyLight() != null) {
                access.starlight$setBlockEmptinessMap(emptySections);
                access.starlight$setSkyEmptinessMap(emptySections.clone());
                LightUtil.applyToNibbles(access.starlight$getBlockNibbles(), chunk.blockLight(), false);
                LightUtil.applyToNibbles(access.starlight$getSkyNibbles(), chunk.skyLight(), false);
                access.setLightCorrect(true);
            }

            HeightmapUtil.apply(access, chunk.heightmaps(), chunk.unpackedHeightmaps());
            if (chunk.structures() != null) {
                StructureUtil.apply(level, access, chunk.structures());
            }

            for (BlockEntityData data : chunk.blockEntities()) {
                BlockPos blockPos = new BlockPos(chunk.x() * 16 + data.x(), data.y(), chunk.z() * 16 + data.z());
                BlockEntity be = BlockEntities.create(data, blockPos, access.getBlockState(blockPos));
                if (be != null) access.setBlockEntity(be);
            }
            if (chunk.defaultBePositions() != null) {
                int baseX = chunk.x() << 4;
                int baseZ = chunk.z() << 4;
                int minY = level.getMinSectionY() << 4;
                for (int encoded : chunk.defaultBePositions()) {
                    int relY = encoded >>> 8;
                    int s = relY >>> 4;
                    if (s < 0 || s >= targetSections.length) continue;
                    int lx = encoded & 15;
                    int lz = (encoded >>> 4) & 15;
                    int ly = relY & 15;
                    BlockState state = targetSections[s].getBlockState(lx, ly, lz);
                    if (!state.hasBlockEntity()) continue;
                    BlockPos bp = new BlockPos(baseX + lx, minY + relY, baseZ + lz);
                    if (access.getBlockEntity(bp) != null) continue;
                    BlockEntity be = BlockEntities.createDefault(bp, state);
                    if (be != null) access.setBlockEntity(be);
                }
            }

            if (access instanceof ProtoChunk proto) {
                for (TntEntity entity : chunk.entities()) {
                    CompoundTag data = entity.data();
                    Location loc = entity.getLocation(level.getWorld(), chunk.x(), chunk.z());
                    TntEntity.prepareData(loc, data);
                    proto.addEntity(data);
                }
                if (chunk.ticks() != null) {
                    for (SavedTick<Block> tick : chunk.ticks().blocks()) {
                        proto.getBlockTicks().schedule(level.createTick(tick.pos(), tick.type(), tick.delay(), tick.priority()));
                    }
                    for (SavedTick<Fluid> tick : chunk.ticks().fluids()) {
                        proto.getFluidTicks().schedule(level.createTick(tick.pos(), tick.type(), tick.delay(), tick.priority()));
                    }
                }
            }
            if (chunk.persistentData() != null) {
                access.persistentDataContainer.putAll(chunk.persistentData());
            }
        }
    }

    /** Single-file lazy backend */
    private static final class SingleFileLazyState extends LazyBackend {
        final TntSource source;
        final TntDataConverter converter;
        volatile TntReader reader;
        volatile AtomicIntegerArray groupStates;

        SingleFileLazyState(TntSource source, TntReader reader, TntDataConverter converter,
                            ServerLevel level, Config config, TntWorldAccess worldAccess) {
            super(level, config, worldAccess);
            this.source = source;
            this.converter = converter;
            this.reader = reader;
            this.groupStates = new AtomicIntegerArray(reader.groupCount());
        }

        @Override
        boolean hasSavedChunk(int chunkX, int chunkZ) {
            return !closed && reader.groupIndexOf(chunkX, chunkZ) >= 0;
        }

        @Override
        CompletableFuture<Void> flushDirtyChunks(List<Long> dirtyChunkKeys, boolean forceSingleFile) {
            if (closed || (!forceSingleFile && dirtyChunkKeys.size() < 128)) {
                return CompletableFuture.completedFuture(null);
            }
            TntGenerator gen = TntGenerator.fromWorld(level.getWorld());
            byte[] ud = gen == null ? new byte[0] : gen.getUserData();
            return WorldSaver.save(source, level.getWorld(), worldAccess, config, BlockSelector.ALL, false, ud);
        }

        @Override
        @Nullable TntReader singleReader() {
            return reader;
        }

        @Override
        void onSingleFileSaved() {
            // Re-open reader to the newly atomically-saved file so future lazy reads see updated groups
            try {
                TntReader fresh = TntReader.open(source, converter, true);
                TntReader old = this.reader;
                this.reader = fresh;
                this.groupStates = new AtomicIntegerArray(fresh.groupCount());
                old.close();
            } catch (IOException ignored) {
            }
        }

        @Override
        CompletableFuture<Integer> prefetchAround(int centerX, int centerZ, int radius) {
            if (closed) return CompletableFuture.completedFuture(0);
            TntReader curReader = this.reader;
            AtomicIntegerArray states = this.groupStates;
            List<Integer> toDecode = null;
            for (int x = centerX - radius; x <= centerX + radius; x++) {
                for (int z = centerZ - radius; z <= centerZ + radius; z++) {
                    int gIdx = curReader.groupIndexOf(x, z);
                    if (gIdx < 0) continue;
                    if (states.get(gIdx) != STATE_UNLOADED) continue;
                    if (!states.compareAndSet(gIdx, STATE_UNLOADED, STATE_PREFETCHING)) continue;
                    if (toDecode == null) toDecode = new ArrayList<>();
                    toDecode.add(gIdx);
                }
            }
            if (toDecode == null) return CompletableFuture.completedFuture(0);

            int beforeCount = totalDirectInserts.get();
            List<CompletableFuture<Void>> futures = new ArrayList<>(toDecode.size());
            for (int gIdx : toDecode) {
                futures.add(CompletableFuture.supplyAsync(() -> {
                    if (closed) return List.<PreparedChunk>of();
                    List<PreparedChunk> prepared = new ArrayList<>();
                    synchronized (lockStripes[gIdx & (LOCK_STRIPES - 1)]) {
                        if (closed || states.get(gIdx) == STATE_MATERIALIZED) return prepared;
                        List<TntChunk> decoded = new ArrayList<>();
                        curReader.decodeGroup(gIdx, chunk -> {
                            long ck = CoordConversion.chunkIndex(chunk.x(), chunk.z());
                            if (!isMaterialized(ck)) {
                                decoded.add(chunk);
                            }
                        }, false);
                        states.set(gIdx, STATE_MATERIALIZED);
                        for (TntChunk chunk : decoded) {
                            prepared.add(PreparedChunk.create(level, chunk, config, worldAccess, false));
                        }
                    }
                    return prepared;
                }, TaskFutures.CODEC_EXECUTOR).thenCompose(this::enqueuePrepared));
            }
            return CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]))
                    .thenApply(_ -> totalDirectInserts.get() - beforeCount);
        }

        @Override
        @Nullable TntChunk takeChunk(int chunkX, int chunkZ) {
            if (closed) return null;
            long key = CoordConversion.chunkIndex(chunkX, chunkZ);
            TntChunk cached = decodedCache.remove(key);
            if (cached != null) {
                markMaterialized(key);
                return cached;
            }
            TntReader curReader = this.reader;
            AtomicIntegerArray states = this.groupStates;
            int gIdx = curReader.groupIndexOf(chunkX, chunkZ);
            if (gIdx < 0) return null;
            synchronized (lockStripes[gIdx & (LOCK_STRIPES - 1)]) {
                if (closed) return null;
                cached = decodedCache.remove(key);
                if (cached != null) {
                    markMaterialized(key);
                    return cached;
                }
                if (states.get(gIdx) == STATE_MATERIALIZED) return null;
                TntChunk[] target = new TntChunk[1];
                curReader.decodeGroup(gIdx, c -> {
                    long ck = CoordConversion.chunkIndex(c.x(), c.z());
                    if (ck == key) target[0] = c;
                    else if (!isMaterialized(ck)) putDecodedCache(ck, c);
                }, false);
                states.set(gIdx, STATE_MATERIALIZED);
                if (target[0] != null) markMaterialized(key);
                return target[0];
            }
        }

        @Override
        void markChunkEvicted(int chunkX, int chunkZ) {
            int gIdx = reader.groupIndexOf(chunkX, chunkZ);
            if (gIdx >= 0) groupStates.set(gIdx, STATE_UNLOADED);
        }

        @Override
        void close() {
            closed = true;
            decodedCache.clear();
            reader.close();
        }
    }

    /** Cached open region reader + compact group state table for a single r.<rx>.<rz>.tnt file */
    private static final class RegionEntry {
        final long regionKey;
        final TntReader reader;
        final AtomicIntegerArray groupStates;

        RegionEntry(long regionKey, TntReader reader) {
            this.regionKey = regionKey;
            this.reader = reader;
            this.groupStates = new AtomicIntegerArray(reader.groupCount());
        }
    }

    /** Multi-file regional lazy backend with bounded LRU reader cache (max 64 open FileChannels) */
    private static final class RegionalLazyState extends LazyBackend {
        final RegionalTntSource regional;
        final TntDataConverter converter;
        final int shift;
        /** LRU cache of open region files; synchronised on cacheLock so file descriptors stay bounded */
        private final Object cacheLock = new Object();
        private final LinkedHashMap<Long, RegionEntry> regionCache = new LinkedHashMap<>(64, 0.75f, true);
        /** Regions known not to exist on disk yet (invalidated on save) */
        private final Set<Long> missingRegions = ConcurrentHashMap.newKeySet();

        RegionalLazyState(RegionalTntSource regional, TntDataConverter converter,
                          ServerLevel level, Config config, TntWorldAccess worldAccess) {
            super(level, config, worldAccess);
            this.regional = regional;
            this.converter = converter;
            this.shift = regional.regionShift();
        }

        @Nullable RegionEntry getOrOpenRegion(int rx, int rz) {
            if (closed) return null;
            long rKey = CoordConversion.chunkIndex(rx, rz);
            if (missingRegions.contains(rKey)) return null;
            synchronized (cacheLock) {
                RegionEntry existing = regionCache.get(rKey);
                if (existing != null) return existing;
            }
            if (!regional.regionExists(rx, rz)) {
                missingRegions.add(rKey);
                return null;
            }
            TntReader opened;
            try {
                opened = TntReader.open(regional.regionSource(rx, rz), converter, true);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            RegionEntry created = new RegionEntry(rKey, opened);
            RegionEntry toClose = null;
            synchronized (cacheLock) {
                if (closed) {
                    toClose = created;
                } else {
                    RegionEntry raced = regionCache.get(rKey);
                    if (raced != null) {
                        toClose = created;
                        created = raced;
                    } else {
                        regionCache.put(rKey, created);
                        if (regionCache.size() > MAX_OPEN_REGIONS) {
                            Iterator<Map.Entry<Long, RegionEntry>> it = regionCache.entrySet().iterator();
                            if (it.hasNext()) {
                                toClose = it.next().getValue();
                                it.remove();
                            }
                        }
                    }
                }
            }
            if (toClose != null) toClose.reader.close();
            return closed ? null : created;
        }

        @Override
        boolean hasSavedChunk(int chunkX, int chunkZ) {
            if (closed) return false;
            RegionEntry entry = getOrOpenRegion(chunkX >> shift, chunkZ >> shift);
            return entry != null && entry.reader.groupIndexOf(chunkX, chunkZ) >= 0;
        }

        @Override
        CompletableFuture<Void> flushDirtyChunks(List<Long> dirtyChunkKeys, boolean forceSingleFile) {
            if (closed || dirtyChunkKeys.isEmpty()) return CompletableFuture.completedFuture(null);
            Set<Long> dirtyRegions = new HashSet<>();
            for (long key : dirtyChunkKeys) {
                int rx = CoordConversion.chunkX(key) >> shift;
                int rz = CoordConversion.chunkZ(key) >> shift;
                dirtyRegions.add(CoordConversion.chunkIndex(rx, rz));
            }
            if (!forceSingleFile) {
                // Skip auto-flushing a region while a player is actively inside that region
                for (Player player : level.getWorld().getPlayers()) {
                    Location loc = player.getLocation();
                    int prx = (loc.getBlockX() >> 4) >> shift;
                    int prz = (loc.getBlockZ() >> 4) >> shift;
                    dirtyRegions.remove(CoordConversion.chunkIndex(prx, prz));
                }
            }
            if (dirtyRegions.isEmpty()) return CompletableFuture.completedFuture(null);
            TntGenerator gen = TntGenerator.fromWorld(level.getWorld());
            byte[] ud = gen == null ? new byte[0] : gen.getUserData();
            return WorldSaver.flushRegions(regional, dirtyRegions, level.getWorld(), worldAccess, config, ud);
        }

        @Override
        void onRegionSaved(int rx, int rz) {
            long rKey = CoordConversion.chunkIndex(rx, rz);
            missingRegions.remove(rKey);
            RegionEntry removed;
            synchronized (cacheLock) {
                removed = regionCache.remove(rKey);
            }
            if (removed != null) removed.reader.close();
        }

        @Override
        CompletableFuture<Integer> prefetchAround(int centerX, int centerZ, int radius) {
            if (closed) return CompletableFuture.completedFuture(0);
            int minX = centerX - radius;
            int maxX = centerX + radius;
            int minZ = centerZ - radius;
            int maxZ = centerZ + radius;
            int minRx = minX >> shift;
            int maxRx = maxX >> shift;
            int minRz = minZ >> shift;
            int maxRz = maxZ >> shift;

            int beforeCount = totalDirectInserts.get();
            List<CompletableFuture<Void>> futures = null;

            for (int rx = minRx; rx <= maxRx; rx++) {
                for (int rz = minRz; rz <= maxRz; rz++) {
                    long rKey = CoordConversion.chunkIndex(rx, rz);
                    if (missingRegions.contains(rKey)) continue;
                    final int frx = rx, frz = rz;
                    final int rMinX = Math.max(minX, frx << shift);
                    final int rMaxX = Math.min(maxX, ((frx + 1) << shift) - 1);
                    final int rMinZ = Math.max(minZ, frz << shift);
                    final int rMaxZ = Math.min(maxZ, ((frz + 1) << shift) - 1);

                    // Fast check: if region is already cached, find unprefetched groups without spawning an async task
                    RegionEntry cached;
                    synchronized (cacheLock) {
                        cached = regionCache.get(rKey);
                    }
                    if (cached != null) {
                        List<Integer> groups = collectUnprefetchedGroups(cached, rMinX, rMaxX, rMinZ, rMaxZ);
                        if (groups == null) continue;
                        if (futures == null) futures = new ArrayList<>();
                        for (int gIdx : groups) {
                            futures.add(decodeAndEnqueueRegionGroup(cached, gIdx));
                        }
                    } else {
                        if (futures == null) futures = new ArrayList<>();
                        futures.add(CompletableFuture.supplyAsync(() -> {
                            RegionEntry entry = getOrOpenRegion(frx, frz);
                            if (entry == null) return List.<CompletableFuture<Void>>of();
                            List<Integer> groups = collectUnprefetchedGroups(entry, rMinX, rMaxX, rMinZ, rMaxZ);
                            if (groups == null) return List.<CompletableFuture<Void>>of();
                            List<CompletableFuture<Void>> sub = new ArrayList<>(groups.size());
                            for (int gIdx : groups) sub.add(decodeAndEnqueueRegionGroup(entry, gIdx));
                            return sub;
                        }, TaskFutures.CODEC_EXECUTOR).thenCompose(sub ->
                                sub.isEmpty() ? CompletableFuture.completedFuture(null) : CompletableFuture.allOf(sub.toArray(new CompletableFuture[0]))));
                    }
                }
            }
            if (futures == null) return CompletableFuture.completedFuture(0);
            return CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]))
                    .thenApply(_ -> totalDirectInserts.get() - beforeCount);
        }

        private @Nullable List<Integer> collectUnprefetchedGroups(RegionEntry entry, int rMinX, int rMaxX, int rMinZ, int rMaxZ) {
            List<Integer> groups = null;
            for (int x = rMinX; x <= rMaxX; x++) {
                for (int z = rMinZ; z <= rMaxZ; z++) {
                    int gIdx = entry.reader.groupIndexOf(x, z);
                    if (gIdx < 0) continue;
                    if (entry.groupStates.get(gIdx) != STATE_UNLOADED) continue;
                    if (!entry.groupStates.compareAndSet(gIdx, STATE_UNLOADED, STATE_PREFETCHING)) continue;
                    if (groups == null) groups = new ArrayList<>();
                    groups.add(gIdx);
                }
            }
            return groups;
        }

        private CompletableFuture<Void> decodeAndEnqueueRegionGroup(RegionEntry entry, int gIdx) {
            return CompletableFuture.supplyAsync(() -> {
                if (closed) return List.<PreparedChunk>of();
                List<PreparedChunk> prepared = new ArrayList<>();
                int stripe = ((int) entry.regionKey ^ gIdx) & (LOCK_STRIPES - 1);
                synchronized (lockStripes[stripe]) {
                    if (closed || entry.groupStates.get(gIdx) == STATE_MATERIALIZED) return prepared;
                    List<TntChunk> decoded = new ArrayList<>();
                    entry.reader.decodeGroup(gIdx, chunk -> {
                        long ck = CoordConversion.chunkIndex(chunk.x(), chunk.z());
                        if (!isMaterialized(ck)) {
                            decoded.add(chunk);
                        }
                    }, false);
                    entry.groupStates.set(gIdx, STATE_MATERIALIZED);
                    for (TntChunk chunk : decoded) {
                        prepared.add(PreparedChunk.create(level, chunk, config, worldAccess, false));
                    }
                }
                return prepared;
            }, TaskFutures.CODEC_EXECUTOR).thenCompose(this::enqueuePrepared);
        }

        @Override
        @Nullable TntChunk takeChunk(int chunkX, int chunkZ) {
            if (closed) return null;
            long key = CoordConversion.chunkIndex(chunkX, chunkZ);
            TntChunk cached = decodedCache.remove(key);
            if (cached != null) {
                markMaterialized(key);
                return cached;
            }
            RegionEntry entry = getOrOpenRegion(chunkX >> shift, chunkZ >> shift);
            if (entry == null) return null;
            int gIdx = entry.reader.groupIndexOf(chunkX, chunkZ);
            if (gIdx < 0) return null;
            int stripe = ((int) entry.regionKey ^ gIdx) & (LOCK_STRIPES - 1);
            synchronized (lockStripes[stripe]) {
                if (closed) return null;
                cached = decodedCache.remove(key);
                if (cached != null) {
                    markMaterialized(key);
                    return cached;
                }
                if (entry.groupStates.get(gIdx) == STATE_MATERIALIZED) return null;
                TntChunk[] target = new TntChunk[1];
                entry.reader.decodeGroup(gIdx, c -> {
                    long ck = CoordConversion.chunkIndex(c.x(), c.z());
                    if (ck == key) target[0] = c;
                    else if (!isMaterialized(ck)) putDecodedCache(ck, c);
                }, false);
                entry.groupStates.set(gIdx, STATE_MATERIALIZED);
                if (target[0] != null) markMaterialized(key);
                return target[0];
            }
        }

        @Override
        void markChunkEvicted(int chunkX, int chunkZ) {
            long rKey = CoordConversion.chunkIndex(chunkX >> shift, chunkZ >> shift);
            RegionEntry entry;
            synchronized (cacheLock) {
                entry = regionCache.get(rKey);
            }
            if (entry != null) {
                int gIdx = entry.reader.groupIndexOf(chunkX, chunkZ);
                if (gIdx >= 0) entry.groupStates.set(gIdx, STATE_UNLOADED);
            }
        }

        @Override
        void close() {
            closed = true;
            decodedCache.clear();
            List<RegionEntry> toClose;
            synchronized (cacheLock) {
                toClose = new ArrayList<>(regionCache.values());
                regionCache.clear();
            }
            for (RegionEntry e : toClose) e.reader.close();
        }
    }

    private final class Decoding {
        private final Queue<TntChunk> waiting = new ConcurrentLinkedQueue<>();
        private final AtomicInteger waitingCount = new AtomicInteger();
        final CompletableFuture<TntReader> readerFuture;
        private final @Nullable CompletableFuture<Void> decoded;
        private volatile @Nullable Consumer<TntChunk> target;

        Decoding(TntSource source, boolean lazyLoad) {
            this.readerFuture = CompletableFuture.supplyAsync(() -> {
                try {
                    TntReader reader = TntReader.open(source, dataConverter, lazyLoad);
                    setUserData(reader.userData());
                    return reader;
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }, TaskFutures.CODEC_EXECUTOR);

            if (lazyLoad) {
                this.decoded = null;
            } else {
                this.decoded = readerFuture.thenCompose(reader ->
                        reader.decode(chunk -> {
                            Consumer<TntChunk> t = this.target;
                            if (t != null && waitingCount.get() == 0) {
                                t.accept(chunk);
                                return;
                            }
                            waiting.add(chunk);
                            waitingCount.incrementAndGet();
                            drain();
                        }, false).whenComplete((_, _) -> reader.close()));
            }
        }

        CompletableFuture<Void> sendTo(Consumer<TntChunk> target) {
            this.target = target;
            int approxWaiting = waitingCount.get();
            CompletableFuture<?>[] tasks = new CompletableFuture[Math.min(TaskFutures.CODEC_THREADS, approxWaiting / 128 + 1) + 1];
            for (int i = 0; i < tasks.length - 1; i++) tasks[i] = CompletableFuture.runAsync(this::drain, TaskFutures.CODEC_EXECUTOR);
            tasks[tasks.length - 1] = Objects.requireNonNull(decoded);
            return CompletableFuture.allOf(tasks);
        }

        private void drain() {
            Consumer<TntChunk> target = this.target;
            if (target == null) return;
            TntChunk chunk;
            while ((chunk = waiting.poll()) != null) {
                waitingCount.decrementAndGet();
                target.accept(chunk);
            }
        }
    }
}
