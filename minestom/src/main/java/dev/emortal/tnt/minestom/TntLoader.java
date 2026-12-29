package dev.emortal.tnt.minestom;

import dev.emortal.tnt.core.format.CompressionType;
import dev.emortal.tnt.core.format.TntConstants;
import dev.emortal.tnt.core.source.BytesTntSource;
import dev.emortal.tnt.core.source.DirectoryTntSource;
import dev.emortal.tnt.core.source.FileTntSource;
import dev.emortal.tnt.core.source.RegionalTntSource;
import dev.emortal.tnt.core.source.TntSource;
import dev.emortal.tnt.core.util.CodecExecutors;
import dev.emortal.tnt.core.util.CoordConversion;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minestom.server.instance.Chunk;
import net.minestom.server.instance.ChunkLoader;
import net.minestom.server.instance.Instance;
import net.minestom.server.instance.InstanceContainer;
import net.minestom.server.world.DimensionType;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Minestom {@link ChunkLoader} for TNT v2 worlds.
 * <p>
 * Supports four operating modes using the exact same TNT v2 format compatible with Paper:
 * <ul>
 *     <li><b>Eager single-file</b> ({@link #TntLoader(Path)} / {@link #eager(Path)}): decodes the entire world in
 *     parallel upfront and keeps it in RAM for zero runtime load latency.</li>
 *     <li><b>Lazy single-file</b> ({@link #lazy(Path)}): opens in ~1 ms with POSIX {@code mmap} and decodes 4x4
 *     Morton chunk groups on demand with a bounded cache and singleflight deduplication.</li>
 *     <li><b>Regional multi-file</b> ({@link #regional(Path, int)}): shards large/survival worlds across
 *     {@code r.<rx>.<rz>.tnt} region files so autosaves only rewrite touched regions.</li>
 *     <li><b>In-memory / Arena cloning</b> ({@link #TntLoader(TntWorld)}): shares one decoded {@link TntWorld}
 *     template across arbitrarily many {@link InstanceContainer} copies.</li>
 * </ul>
 */
public final class TntLoader implements ChunkLoader, AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(TntLoader.class);
    private static final int DEFAULT_LAZY_CACHE_MAX = 1024;
    private static final int MAX_OPEN_REGIONS = 64;
    /** Bounds concurrent lazy group decodes across virtual threads so burst loads never spike native/heap memory */
    private static final Semaphore LAZY_DECODE_PERMITS = new Semaphore(Math.max(4, CodecExecutors.CODEC_THREADS * 2));

    private final @Nullable TntSource singleSource;
    private final @Nullable RegionalTntSource regionalSource;
    private final boolean lazy;

    private volatile TntWorldAccess worldAccess = TntWorldAccess.DEFAULT;
    private volatile TntDataConverter dataConverter = TntDataConverter.DEFAULT;
    private volatile CompressionType compression = TntConstants.DEFAULT_COMPRESSION;
    private volatile int compressionLevel = TntConstants.DEFAULT_COMPRESSION_LEVEL;
    private volatile int groupSize;
    private volatile boolean parallel = true;
    private volatile boolean loadLighting = true;
    private volatile boolean saveLighting = true;
    private volatile boolean loadHeightmaps = true;
    private volatile boolean saveHeightmaps = true;
    private volatile boolean fsync = false;

    // Eager / in-memory state
    private volatile @Nullable TntWorld eagerWorld;
    private final boolean sharedTemplate;

    // Lazy single-file state
    private volatile @Nullable MinestomTntReader lazyReader;
    private final ConcurrentHashMap<Long, TntChunk> lazyCache = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<Long> lazyCacheOrder = new ConcurrentLinkedQueue<>();
    private final ConcurrentHashMap<Integer, CompletableFuture<Void>> lazyInFlight = new ConcurrentHashMap<>();
    private final ReentrantReadWriteLock saveLock = new ReentrantReadWriteLock();
    private volatile byte[] worldUserData = TntWorldAccess.EMPTY;
    private volatile long worldSeed = 0L;
    private volatile byte[] worldSidecarData = TntWorldAccess.EMPTY;
    private volatile int worldMinSection = -4;
    private volatile int worldMaxSection = 19;

    // Regional state (LRU map of open region readers)
    private final Map<Long, MinestomTntReader> regionReaders = new LinkedHashMap<>(16, 0.75f, true);
    private final ConcurrentHashMap<Long, TntChunk> regionChunkCache = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<Long> regionCacheOrder = new ConcurrentLinkedQueue<>();
    private final ConcurrentHashMap<Long, CompletableFuture<Void>> regionGroupInFlight = new ConcurrentHashMap<>();

    // Dirty tracking for incremental saves in eager mode
    private final LongOpenHashSet dirtyChunks = new LongOpenHashSet();
    private final Object dirtyLock = new Object();

    // ---- Constructors & Factories ----

    /** Opens a TNT world from a path (automatically detects single {@code .tnt} file vs regional directory) */
    public static TntLoader of(Path path) throws IOException {
        if (DirectoryTntSource.isRegionalWorld(path)) {
            return regional(DirectoryTntSource.openExisting(path));
        }
        return eager(path);
    }

    /** Creates an eager single-file loader (decodes the whole world upfront in parallel) */
    public static TntLoader eager(Path path) throws IOException {
        return new TntLoader(new FileTntSource(path), false);
    }

    /** Creates a lazy single-file loader (opens instantly with POSIX mmap, decodes groups on demand) */
    public static TntLoader lazy(Path path) throws IOException {
        return new TntLoader(new FileTntSource(path), true);
    }

    /** Creates a lazy single-file loader over any {@link TntSource} */
    public static TntLoader lazy(TntSource source) throws IOException {
        return new TntLoader(source, true);
    }

    /** Creates a regional multi-file loader (e.g. {@code regionShift = 5} for 32x32 chunk regions) */
    public static TntLoader regional(Path directory, int regionShift) throws IOException {
        return regional(new DirectoryTntSource(directory, regionShift));
    }

    /** Creates a regional multi-file loader over a {@link RegionalTntSource} */
    public static TntLoader regional(RegionalTntSource source) throws IOException {
        return new TntLoader(source);
    }

    public TntLoader(Path path) throws IOException {
        this(new FileTntSource(path), false);
    }

    public TntLoader(byte[] bytes) throws IOException {
        this(new BytesTntSource(bytes), false);
    }

    public TntLoader(TntSource source) throws IOException {
        this(source, false);
    }

    public TntLoader(TntSource source, boolean lazy) throws IOException {
        this.singleSource = source;
        this.regionalSource = null;
        this.lazy = lazy;
        this.sharedTemplate = false;
        this.groupSize = lazy ? TntConstants.LAZY_GROUP_CHUNKS : TntConstants.GROUP_CHUNKS;

        if (sourceExists(source)) {
            if (lazy) {
                MinestomTntReader r = MinestomTntReader.open(source, dataConverter, worldAccess, true);
                this.lazyReader = r;
                this.worldMinSection = r.minSection();
                this.worldMaxSection = r.maxSection();
                this.worldUserData = r.userData();
                this.worldSeed = r.seed();
                this.worldSidecarData = r.sidecarData();
            } else {
                TntWorld w = MinestomTntReader.read(source, dataConverter, worldAccess);
                this.eagerWorld = w;
                this.worldMinSection = w.minSection();
                this.worldMaxSection = w.maxSection();
                this.worldUserData = w.userData();
                this.worldSeed = w.seed();
                this.worldSidecarData = w.sidecarData();
            }
        }
    }

    /** Creates an in-memory / cloned arena loader sharing an already-decoded {@link TntWorld} template */
    public TntLoader(TntWorld world) {
        this(world, null);
    }

    /** Creates a loader backed by an already-decoded {@link TntWorld} with an optional save target */
    public TntLoader(TntWorld world, @Nullable TntSource saveTarget) {
        this.singleSource = saveTarget;
        this.regionalSource = null;
        this.lazy = false;
        this.sharedTemplate = (saveTarget == null);
        this.groupSize = TntConstants.GROUP_CHUNKS;
        this.eagerWorld = world;
        this.worldMinSection = world.minSection();
        this.worldMaxSection = world.maxSection();
        this.worldUserData = world.userData();
        this.worldSeed = world.seed();
        this.worldSidecarData = world.sidecarData();
    }

    private TntLoader(RegionalTntSource regionalSource) throws IOException {
        this.singleSource = null;
        this.regionalSource = regionalSource;
        this.lazy = true;
        this.sharedTemplate = false;
        this.groupSize = TntConstants.LAZY_GROUP_CHUNKS;
        if (regionalSource.exists()) {
            RegionalTntSource.Metadata meta = regionalSource.readMetadata();
            if (meta != null) {
                this.worldMinSection = meta.minSection();
                this.worldMaxSection = meta.maxSection();
                this.worldSeed = meta.seed();
                this.worldUserData = meta.userData();
            }
            this.worldSidecarData = regionalSource.readSidecarData();
        }
    }

    private static boolean sourceExists(TntSource source) {
        if (source instanceof FileTntSource f) return Files.isRegularFile(f.path()) && f.size() > 0;
        if (source instanceof BytesTntSource b) return b.bytes().length > 0;
        return source.size() > 0;
    }

    // ---- Fluent configuration ----

    public TntLoader setWorldAccess(TntWorldAccess worldAccess) {
        this.worldAccess = Objects.requireNonNull(worldAccess);
        return this;
    }

    public TntLoader setDataConverter(TntDataConverter dataConverter) {
        this.dataConverter = Objects.requireNonNull(dataConverter);
        return this;
    }

    public TntLoader setCompression(CompressionType compression) {
        this.compression = Objects.requireNonNull(compression);
        return this;
    }

    public TntLoader setCompressionLevel(int level) {
        this.compressionLevel = level;
        return this;
    }

    public TntLoader setGroupSize(int groupSize) {
        this.groupSize = Math.max(1, groupSize);
        return this;
    }

    public TntLoader setParallel(boolean parallel) {
        this.parallel = parallel;
        return this;
    }

    public TntLoader setLoadLighting(boolean loadLighting) {
        this.loadLighting = loadLighting;
        return this;
    }

    public TntLoader setSaveLighting(boolean saveLighting) {
        this.saveLighting = saveLighting;
        return this;
    }

    public TntLoader setLoadHeightmaps(boolean loadHeightmaps) {
        this.loadHeightmaps = loadHeightmaps;
        return this;
    }

    public TntLoader setSaveHeightmaps(boolean saveHeightmaps) {
        this.saveHeightmaps = saveHeightmaps;
        return this;
    }

    public TntLoader setFsync(boolean fsync) {
        this.fsync = fsync;
        return this;
    }

    public @Nullable TntWorld world() {
        return eagerWorld;
    }

    public boolean isLazy() {
        return lazy;
    }

    public boolean isRegional() {
        return regionalSource != null;
    }

    // ---- Fast bulk loading (direct parallel decode -> InstanceContainer) ----

    /**
     * Streams and decodes a TNT source directly into an {@link InstanceContainer} in parallel across codec threads,
     * eliminating intermediate {@link TntWorld} maps and array copies (similar to {@code PolarLoader.streamLoad}).
     */
    public static CompletableFuture<Integer> streamLoad(InstanceContainer instance, Path path) {
        return streamLoad(instance, new FileTntSource(path), TntDataConverter.DEFAULT, TntWorldAccess.DEFAULT, true, true);
    }

    public static CompletableFuture<Integer> streamLoad(InstanceContainer instance, TntSource source,
                                                        TntDataConverter converter, TntWorldAccess worldAccess,
                                                        boolean loadLighting, boolean loadHeightmaps) {
        return CompletableFuture.supplyAsync(() -> {
            try (MinestomTntReader reader = MinestomTntReader.open(source, converter, worldAccess, false)) {
                if (reader.userData().length > 0) {
                    worldAccess.loadWorldData(instance, reader.userData());
                }
                int minSec = reader.minSection();
                boolean canDirectCache = PaletteOps.canDirectCacheChunk();
                AtomicInteger loaded = new AtomicInteger();
                CodecExecutors.join(reader.decode(tntChunk -> {
                    Chunk chunk = instance.getChunkSupplier().createChunk(instance, tntChunk.x(), tntChunk.z());
                    // copyArrays = false: this decoded TntChunk is exclusively owned by this Chunk
                    TntChunkConverter.applyToChunk(tntChunk, chunk, minSec, loadLighting, loadHeightmaps, false, worldAccess);
                    if (canDirectCache) {
                        PaletteOps.cacheChunk(instance, chunk);
                    }
                    loaded.incrementAndGet();
                }));
                return loaded.get();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }, CodecExecutors.VIRTUAL_THREAD_EXECUTOR);
    }

    /**
     * Loads every chunk of this eager/template loader into {@code instance} in parallel (great for arena cloning!).
     */
    public CompletableFuture<Integer> loadAll(InstanceContainer instance) {
        TntWorld w = this.eagerWorld;
        if (w == null) {
            if (singleSource != null) {
                return streamLoad(instance, singleSource, dataConverter, worldAccess, loadLighting, loadHeightmaps);
            }
            return CompletableFuture.completedFuture(0);
        }
        return CompletableFuture.supplyAsync(() -> {
            if (w.userData().length > 0) {
                worldAccess.loadWorldData(instance, w.userData());
            }
            List<TntChunk> all = new ArrayList<>(w.chunks());
            if (all.isEmpty()) return 0;
            int minSec = w.minSection();
            boolean copyArrays = true;
            boolean canDirectCache = PaletteOps.canDirectCacheChunk();
            int workers = Math.min(all.size(), CodecExecutors.CODEC_THREADS);
            AtomicInteger cursor = new AtomicInteger();
            CompletableFuture<?>[] tasks = new CompletableFuture[workers];
            for (int t = 0; t < workers; t++) {
                tasks[t] = CompletableFuture.runAsync(() -> {
                    for (int idx; (idx = cursor.getAndIncrement()) < all.size(); ) {
                        TntChunk tc = all.get(idx);
                        Chunk chunk = instance.getChunkSupplier().createChunk(instance, tc.x(), tc.z());
                        TntChunkConverter.applyToChunk(tc, chunk, minSec, loadLighting, loadHeightmaps, copyArrays, worldAccess);
                        if (canDirectCache) PaletteOps.cacheChunk(instance, chunk);
                    }
                }, CodecExecutors.CODEC_EXECUTOR);
            }
            CodecExecutors.join(CompletableFuture.allOf(tasks));
            return all.size();
        }, CodecExecutors.VIRTUAL_THREAD_EXECUTOR);
    }

    // ---- Minestom ChunkLoader implementation ----

    @Override
    public boolean supportsParallelLoading() {
        return parallel;
    }

    @Override
    public boolean supportsParallelSaving() {
        return parallel;
    }

    @Override
    public void loadInstance(Instance instance) {
        byte[] ud = this.worldUserData;
        if (ud.length > 0) {
            worldAccess.loadWorldData(instance, ud);
        }
    }

    @Override
    public @Nullable Chunk loadChunk(Instance instance, int chunkX, int chunkZ) {
        TntChunk tntChunk;
        int minSec;
        boolean copyArrays;

        if (regionalSource != null) {
            tntChunk = loadChunkRegional(chunkX, chunkZ);
            minSec = this.worldMinSection;
            copyArrays = false;
        } else if (lazy) {
            tntChunk = loadChunkLazy(chunkX, chunkZ);
            minSec = this.worldMinSection;
            copyArrays = false;
        } else {
            TntWorld w = this.eagerWorld;
            if (w == null) return null;
            tntChunk = w.chunkAt(chunkX, chunkZ);
            minSec = w.minSection();
            copyArrays = true; // Eager world may be cloned/reloaded or saved later
        }

        if (tntChunk == null) return null;
        Chunk chunk = instance.getChunkSupplier().createChunk(instance, chunkX, chunkZ);
        TntChunkConverter.applyToChunk(tntChunk, chunk, minSec, loadLighting, loadHeightmaps, copyArrays, worldAccess);
        return chunk;
    }

    private @Nullable TntChunk loadChunkLazy(int chunkX, int chunkZ) {
        long key = CoordConversion.chunkIndex(chunkX, chunkZ);
        TntChunk cached = lazyCache.remove(key);
        if (cached != null) return cached;

        saveLock.readLock().lock();
        try {
            MinestomTntReader r = this.lazyReader;
            if (r == null) return null;
            int groupIdx = r.groupIndexOf(chunkX, chunkZ);
            if (groupIdx < 0) return null;

            // Singleflight decode so concurrent loads in the same 4x4 group decode once
            CompletableFuture<Void> existing = lazyInFlight.get(groupIdx);
            if (existing != null) {
                CodecExecutors.join(existing);
                TntChunk hit = lazyCache.remove(key);
                if (hit != null) return hit;
            }

            CompletableFuture<Void> promise = new CompletableFuture<>();
            CompletableFuture<Void> prev = lazyInFlight.putIfAbsent(groupIdx, promise);
            if (prev != null) {
                CodecExecutors.join(prev);
                TntChunk hit = lazyCache.remove(key);
                if (hit != null) return hit;
            } else {
                try {
                    TntChunk lateHit = lazyCache.remove(key);
                    if (lateHit != null) {
                        promise.complete(null);
                        return lateHit;
                    }
                    TntChunk[] target = new TntChunk[1];
                    LAZY_DECODE_PERMITS.acquireUninterruptibly();
                    try {
                        r.decodeGroup(groupIdx, tc -> {
                            if (tc.x() == chunkX && tc.z() == chunkZ) {
                                target[0] = tc;
                            } else {
                                cachePutBounded(lazyCache, lazyCacheOrder, CoordConversion.chunkIndex(tc.x(), tc.z()), tc);
                            }
                        });
                    } finally {
                        LAZY_DECODE_PERMITS.release();
                    }
                    promise.complete(null);
                    return target[0];
                } catch (Throwable e) {
                    promise.completeExceptionally(e);
                    throw e;
                } finally {
                    lazyInFlight.remove(groupIdx, promise);
                }
            }
            // Rare fallback if cache evicted between wait and read
            TntChunk[] direct = new TntChunk[1];
            r.decodeGroup(groupIdx, tc -> {
                if (tc.x() == chunkX && tc.z() == chunkZ) direct[0] = tc;
            });
            return direct[0];
        } finally {
            saveLock.readLock().unlock();
        }
    }

    private @Nullable TntChunk loadChunkRegional(int chunkX, int chunkZ) {
        long key = CoordConversion.chunkIndex(chunkX, chunkZ);
        TntChunk cached = regionChunkCache.remove(key);
        if (cached != null) return cached;

        int shift = regionalSource.regionShift();
        int rx = chunkX >> shift;
        int rz = chunkZ >> shift;
        long rKey = CoordConversion.chunkIndex(rx, rz);

        saveLock.readLock().lock();
        try {
            MinestomTntReader r = getOrOpenRegionReader(rx, rz, rKey);
            if (r == null) return null;
            int groupIdx = r.groupIndexOf(chunkX, chunkZ);
            if (groupIdx < 0) return null;

            long gKey = (rKey * 31L) ^ groupIdx;
            CompletableFuture<Void> promise = new CompletableFuture<>();
            CompletableFuture<Void> prev = regionGroupInFlight.putIfAbsent(gKey, promise);
            if (prev != null) {
                CodecExecutors.join(prev);
                TntChunk hit = regionChunkCache.remove(key);
                if (hit != null) return hit;
                TntChunk[] direct = new TntChunk[1];
                r.decodeGroup(groupIdx, tc -> {
                    if (tc.x() == chunkX && tc.z() == chunkZ) direct[0] = tc;
                });
                return direct[0];
            }
            try {
                TntChunk lateHit = regionChunkCache.remove(key);
                if (lateHit != null) {
                    promise.complete(null);
                    return lateHit;
                }
                TntChunk[] target = new TntChunk[1];
                LAZY_DECODE_PERMITS.acquireUninterruptibly();
                try {
                    r.decodeGroup(groupIdx, tc -> {
                        if (tc.x() == chunkX && tc.z() == chunkZ) {
                            target[0] = tc;
                        } else {
                            cachePutBounded(regionChunkCache, regionCacheOrder, CoordConversion.chunkIndex(tc.x(), tc.z()), tc);
                        }
                    });
                } finally {
                    LAZY_DECODE_PERMITS.release();
                }
                promise.complete(null);
                return target[0];
            } catch (Throwable e) {
                promise.completeExceptionally(e);
                throw e;
            } finally {
                regionGroupInFlight.remove(gKey, promise);
            }
        } finally {
            saveLock.readLock().unlock();
        }
    }

    private @Nullable MinestomTntReader getOrOpenRegionReader(int rx, int rz, long rKey) {
        synchronized (regionReaders) {
            MinestomTntReader existing = regionReaders.get(rKey);
            if (existing != null) return existing;
            if (!regionalSource.regionExists(rx, rz)) return null;
            try {
                MinestomTntReader opened = MinestomTntReader.open(regionalSource.regionSource(rx, rz), dataConverter, worldAccess, true);
                if (regionReaders.size() >= MAX_OPEN_REGIONS) {
                    Iterator<Map.Entry<Long, MinestomTntReader>> it = regionReaders.entrySet().iterator();
                    if (it.hasNext()) {
                        Map.Entry<Long, MinestomTntReader> eldest = it.next();
                        it.remove();
                        eldest.getValue().close();
                    }
                }
                regionReaders.put(rKey, opened);
                return opened;
            } catch (IOException e) {
                LOGGER.error("Failed to open region ({}, {})", rx, rz, e);
                return null;
            }
        }
    }

    @Override
    public void saveInstance(Instance instance) {
        DimensionType dim = instance.getCachedDimensionType();
        this.worldMinSection = dim.minY() / 16;
        this.worldMaxSection = dim.maxY() / 16 - 1;
        byte[] ud = worldAccess.saveWorldData(instance);
        this.worldUserData = ud == null ? TntWorldAccess.EMPTY : ud;
        TntWorld w = this.eagerWorld;
        if (w != null) {
            w.userData(this.worldUserData);
        }
        if (regionalSource != null) {
            FileTntSource.setThreadFsync(fsync);
            try {
                regionalSource.writeMetadata(new RegionalTntSource.Metadata(
                        regionalSource.regionShift(), worldMinSection, worldMaxSection, worldSeed, worldUserData));
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to save regional world metadata", e);
            } finally {
                FileTntSource.clearThreadFsync();
            }
        }
    }

    @Override
    public void saveChunk(Chunk chunk) {
        saveChunks(List.of(chunk));
    }

    @Override
    public void saveChunks(Collection<Chunk> chunks) {
        if (chunks.isEmpty()) return;
        FileTntSource.setThreadFsync(fsync);
        try {
            if (regionalSource != null) {
                saveChunksRegional(chunks);
            } else {
                saveChunksSingleFile(chunks);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to save TNT chunks", e);
        } finally {
            FileTntSource.clearThreadFsync();
        }
    }

    private void saveChunksSingleFile(Collection<Chunk> chunks) throws IOException {
        Chunk first = chunks.iterator().next();
        DimensionType dim = first.getInstance().getCachedDimensionType();
        int minSec = dim.minY() / 16;
        int maxSec = dim.maxY() / 16 - 1;
        this.worldMinSection = minSec;
        this.worldMaxSection = maxSec;

        // Snapshot all supplied chunks in parallel (or sequentially for tiny batches)
        List<Chunk> chunkList = chunks instanceof List<Chunk> l ? l : new ArrayList<>(chunks);
        TntWorld existingWorld = this.eagerWorld;
        List<TntChunk> snapshots = snapshotParallel(chunkList, existingWorld);

        if (singleSource == null) {
            // In-memory only: update eagerWorld
            TntWorld w = ensureEagerWorld(minSec, maxSec);
            w.updateChunks(snapshots);
            return;
        }

        saveLock.writeLock().lock();
        try {
            if (lazy) {
                MinestomTntReader base = this.lazyReader;
                if (base != null && base.minSection() == minSec && base.maxSection() == maxSec) {
                    writeIncrementalSingle(singleSource, base, snapshots, minSec, maxSec, worldUserData);
                    base.close();
                } else {
                    if (base != null) base.close();
                    writeFullSingle(singleSource, snapshots, minSec, maxSec, worldUserData);
                }
                this.lazyCache.clear();
                this.lazyCacheOrder.clear();
                this.lazyReader = MinestomTntReader.open(singleSource, dataConverter, worldAccess, true);
            } else {
                TntWorld w = ensureEagerWorld(minSec, maxSec);
                w.updateChunks(snapshots);
                // If an existing file on disk matches and only a small subset of chunks are being saved, use incremental!
                if (sourceExists(singleSource) && snapshots.size() < w.chunkCount() / 2) {
                    try (MinestomTntReader base = MinestomTntReader.open(singleSource, dataConverter, worldAccess, true)) {
                        if (base.minSection() == minSec && base.maxSection() == maxSec) {
                            writeIncrementalSingle(singleSource, base, snapshots, minSec, maxSec, w.userData());
                            return;
                        }
                    }
                }
                writeFullSingle(singleSource, new ArrayList<>(w.chunks()), minSec, maxSec, w.userData());
            }
        } finally {
            saveLock.writeLock().unlock();
        }
    }

    private void saveChunksRegional(Collection<Chunk> chunks) throws IOException {
        Chunk first = chunks.iterator().next();
        DimensionType dim = first.getInstance().getCachedDimensionType();
        int minSec = dim.minY() / 16;
        int maxSec = dim.maxY() / 16 - 1;
        this.worldMinSection = minSec;
        this.worldMaxSection = maxSec;

        int shift = regionalSource.regionShift();
        List<Chunk> chunkList = chunks instanceof List<Chunk> l ? l : new ArrayList<>(chunks);
        List<TntChunk> snapshots = snapshotParallel(chunkList, null);

        Long2ObjectMap<List<TntChunk>> byRegion = new Long2ObjectOpenHashMap<>();
        for (TntChunk tc : snapshots) {
            long rKey = CoordConversion.chunkIndex(tc.x() >> shift, tc.z() >> shift);
            byRegion.computeIfAbsent(rKey, _ -> new ArrayList<>()).add(tc);
        }

        saveLock.writeLock().lock();
        try {
            regionalSource.writeMetadata(new RegionalTntSource.Metadata(
                    shift, minSec, maxSec, worldSeed, worldUserData));

            for (Long2ObjectMap.Entry<List<TntChunk>> entry : byRegion.long2ObjectEntrySet()) {
                long rKey = entry.getLongKey();
                int rx = CoordConversion.chunkX(rKey);
                int rz = CoordConversion.chunkZ(rKey);
                TntSource regSrc = regionalSource.regionSource(rx, rz);
                List<TntChunk> touched = entry.getValue();

                MinestomTntReader existing;
                synchronized (regionReaders) {
                    existing = regionReaders.remove(rKey);
                }
                if (existing == null && regionalSource.regionExists(rx, rz)) {
                    existing = MinestomTntReader.open(regSrc, dataConverter, worldAccess, true);
                }
                if (existing != null && existing.minSection() == minSec && existing.maxSection() == maxSec) {
                    try {
                        writeIncrementalSingle(regSrc, existing, touched, minSec, maxSec, TntWorldAccess.EMPTY);
                    } finally {
                        existing.close();
                    }
                } else {
                    if (existing != null) existing.close();
                    writeFullSingle(regSrc, touched, minSec, maxSec, TntWorldAccess.EMPTY);
                }
            }
            regionChunkCache.clear();
            regionCacheOrder.clear();
        } finally {
            saveLock.writeLock().unlock();
        }
    }

    private void writeFullSingle(TntSource target, List<TntChunk> chunks, int minSec, int maxSec, byte[] userData) throws IOException {
        MinestomTntWriter writer = new MinestomTntWriter(minSec, maxSec, compression, compressionLevel, groupSize, worldAccess);
        writer.setSeed(worldSeed);
        writer.setSidecarData(worldSidecarData);
        writer.setReleaseLightBuffers(saveLighting && lazy);
        MinestomTntWriter.sortChunks(chunks);
        writer.addPalettes(chunks);
        for (TntChunk tc : chunks) writer.add(tc);
        writer.finish(target, userData);
    }

    private void writeIncrementalSingle(TntSource target, MinestomTntReader base, List<TntChunk> dirtySnapshots,
                                        int minSec, int maxSec, byte[] userData) throws IOException {
        Long2ObjectMap<TntChunk> dirtyMap = new Long2ObjectOpenHashMap<>(dirtySnapshots.size() * 2);
        IntOpenHashSet touchedGroups = new IntOpenHashSet();
        for (TntChunk tc : dirtySnapshots) {
            dirtyMap.put(CoordConversion.chunkIndex(tc.x(), tc.z()), tc);
            int gIdx = base.groupIndexOf(tc.x(), tc.z());
            if (gIdx >= 0) touchedGroups.add(gIdx);
        }

        MinestomTntWriter writer = new MinestomTntWriter(minSec, maxSec, compression, compressionLevel, groupSize, worldAccess);
        writer.seedForIncremental(base);
        writer.setSeed(worldSeed);
        writer.setSidecarData(worldSidecarData);
        writer.setReleaseLightBuffers(saveLighting && lazy);

        // Pass through all untouched groups verbatim (zero decompression, zero recompression, FileChannel.transferTo!)
        int groupCount = base.groupCount();
        List<TntChunk> chunksToEncode = new ArrayList<>(dirtySnapshots.size() + touchedGroups.size() * 16);
        for (int g = 0; g < groupCount; g++) {
            if (!touchedGroups.contains(g)) {
                writer.addVerbatimGroupRef(base, g);
            } else {
                base.decodeGroup(g, oldChunk -> {
                    long ck = CoordConversion.chunkIndex(oldChunk.x(), oldChunk.z());
                    TntChunk replacement = dirtyMap.remove(ck);
                    chunksToEncode.add(replacement != null ? replacement : oldChunk);
                });
            }
        }
        // Append any brand-new chunks that weren't in any existing group
        chunksToEncode.addAll(dirtyMap.values());

        if (!chunksToEncode.isEmpty()) {
            MinestomTntWriter.sortChunks(chunksToEncode);
            writer.addPalettes(chunksToEncode);
            for (TntChunk tc : chunksToEncode) writer.add(tc);
        }
        writer.finish(target, userData);
    }

    private List<TntChunk> snapshotParallel(List<Chunk> chunks, @Nullable TntWorld existingWorld) {
        int n = chunks.size();
        if (n <= 8 || !parallel) {
            List<TntChunk> out = new ArrayList<>(n);
            for (Chunk c : chunks) {
                TntChunk prev = existingWorld != null ? existingWorld.chunkAt(c.getChunkX(), c.getChunkZ()) : null;
                out.add(TntChunkConverter.snapshotFromChunk(c, saveLighting, saveHeightmaps, worldAccess, prev));
            }
            return out;
        }
        TntChunk[] out = new TntChunk[n];
        int workers = Math.min(n, CodecExecutors.CODEC_THREADS);
        AtomicInteger cursor = new AtomicInteger();
        CompletableFuture<?>[] tasks = new CompletableFuture[workers];
        for (int w = 0; w < workers; w++) {
            tasks[w] = CompletableFuture.runAsync(() -> {
                for (int idx; (idx = cursor.getAndIncrement()) < n; ) {
                    Chunk c = chunks.get(idx);
                    TntChunk prev = existingWorld != null ? existingWorld.chunkAt(c.getChunkX(), c.getChunkZ()) : null;
                    out[idx] = TntChunkConverter.snapshotFromChunk(c, saveLighting, saveHeightmaps, worldAccess, prev);
                }
            }, CodecExecutors.CODEC_EXECUTOR);
        }
        CodecExecutors.join(CompletableFuture.allOf(tasks));
        return new ArrayList<>(Arrays.asList(out));
    }

    private TntWorld ensureEagerWorld(int minSec, int maxSec) {
        TntWorld w = this.eagerWorld;
        if (w == null) {
            w = new TntWorld(minSec, maxSec, TntDataConverter.currentDataVersion(),
                    worldSeed, worldUserData, worldSidecarData, List.of());
            this.eagerWorld = w;
        }
        return w;
    }

    @Override
    public void close() {
        saveLock.writeLock().lock();
        try {
            MinestomTntReader r = this.lazyReader;
            if (r != null) {
                this.lazyReader = null;
                r.close();
            }
            synchronized (regionReaders) {
                for (MinestomTntReader rr : regionReaders.values()) {
                    rr.close();
                }
                regionReaders.clear();
            }
            lazyCache.clear();
            lazyCacheOrder.clear();
            regionChunkCache.clear();
            regionCacheOrder.clear();
        } finally {
            saveLock.writeLock().unlock();
        }
    }

    private static void cachePutBounded(ConcurrentHashMap<Long, TntChunk> cache,
                                        ConcurrentLinkedQueue<Long> order, long key, TntChunk value) {
        if (cache.put(key, value) == null) {
            order.offer(key);
        }
        while (cache.size() > DEFAULT_LAZY_CACHE_MAX) {
            Long oldest = order.poll();
            if (oldest == null) break;
            cache.remove(oldest);
        }
    }
}
