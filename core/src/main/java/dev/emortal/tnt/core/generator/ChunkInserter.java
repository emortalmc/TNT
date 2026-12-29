package dev.emortal.tnt.core.generator;

import dev.emortal.tnt.core.NmsCompats;
import dev.emortal.tnt.core.event.TntEntitySpawnEvent;
import dev.emortal.tnt.core.util.FoliaUtil;
import dev.emortal.tnt.core.util.TaskFutures;
import dev.emortal.tnt.core.world.ChunkConverter;
import dev.emortal.tnt.core.world.NoUnloadLevelChunk;
import dev.emortal.tnt.core.world.TntWorldAccess;
import dev.emortal.tnt.core.world.WorldSaver;
import io.papermc.paper.FeatureHooks;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import org.bukkit.World;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Adds chunks to a level as soon as they are ready.
 * <p>
 * On Paper the main thread works through all chunks that are ready in short turns, so a big world neither waits for a
 * new tick for every step nor stops the server until it's loaded. On Folia every chunk is added by its own region.
 */
final class ChunkInserter {
    /** How long the main thread may be busy before it gets to do something else */
    private static final long MAX_TURN_NANOS = 8_000_000;

    private final Plugin plugin;
    private final ServerLevel level;
    private final TntWorldAccess worldAccess;
    private final CompletableFuture<Void> inserted = new CompletableFuture<>();

    private final int spawnRadius;
    private final int spawnSide;
    private final BitSet spawnPresent;

    // Paper
    private final Queue<PreparedChunk> ready = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean scheduled = new AtomicBoolean();
    private final List<NoUnloadLevelChunk> insertedChunks = new ArrayList<>(); // only used by the main thread
    private volatile boolean complete;

    // Folia
    private final Queue<NoUnloadLevelChunk> regionChunks = new ConcurrentLinkedQueue<>();
    private final Queue<CompletableFuture<Void>> regionTasks = new ConcurrentLinkedQueue<>();

    ChunkInserter(ServerLevel level, TntWorldAccess worldAccess) {
        this.plugin = worldAccess.getPlugin();
        this.level = level;
        this.worldAccess = worldAccess;
        this.spawnRadius = FeatureHooks.getViewDistance(level) + 2;
        this.spawnSide = this.spawnRadius * 2 + 1;
        this.spawnPresent = new BitSet(this.spawnSide * this.spawnSide);
    }

    /** Can be called from any thread */
    void add(PreparedChunk chunk) {
        int cx = chunk.chunk().locX;
        int cz = chunk.chunk().locZ;
        if (Math.abs(cx) <= spawnRadius && Math.abs(cz) <= spawnRadius) {
            int idx = (cx + spawnRadius) * spawnSide + (cz + spawnRadius);
            synchronized (spawnPresent) {
                spawnPresent.set(idx);
            }
        }
        if (FoliaUtil.isFolia()) {
            regionChunks.add(chunk.chunk());
            regionTasks.add(runRegion(chunk, () -> {
                if (!inserted.isDone()) insert(chunk);
            }));
        } else {
            PreparedChunk prepared = chunk.withHolder(ChunkUtils.prepareHolder(level, cx, cz, chunk.poiChunk()));
            ready.add(prepared);
            schedule();
        }
    }

    /**
     * Atomically inserts a proactively-loaded lazy chunk directly at {@code ChunkStatus.FULL} on the tick thread if
     * Moonrise has not already loaded or started generating it. Returns {@code true} if inserted.
     */
    static boolean tryInsertImmediately(ServerLevel level, TntWorldAccess worldAccess, PreparedChunk prepared) {
        NoUnloadLevelChunk chunk = prepared.chunk();
        if (!prepared.light()) ChunkUtils.lightChunk(level, chunk);
        if (!ChunkUtils.tryInsertLazyChunk(level, chunk, prepared.poiChunk(), prepared.completions())) return false;
        boolean hasEntities = !prepared.entities().isEmpty();
        if (hasEntities) addEntitiesStatic(level, prepared);
        if (prepared.ticks() != null) {
            prepared.scheduleTicks(level);
            chunk.setLoadedTicksHash(ChunkConverter.scheduledTicksHash(chunk));
        }
        chunk.registerTickContainerInLevel(level);
        if (hasEntities) {
            chunk.setLoadedEntityHash(WorldSaver.entitySlicesHash(level.moonrise$getChunkTaskScheduler().chunkHolderManager.getChunkHolder(chunk.locX, chunk.locZ)));
        }
        chunk.setTntDirty(false);
        worldAccess.loadChunkData(level.getWorld(), chunk, prepared.userData());
        return true;
    }

    /**
     * Adds what is missing around the world and completes the level
     *
     * @param added completes once all chunks of the world were added
     * @return completes after all chunks are part of the level, on the main thread if there is one
     */
    CompletableFuture<Void> finishAfter(CompletableFuture<Void> added) {
        return finishAfter(added, true);
    }

    CompletableFuture<Void> finishAfter(CompletableFuture<Void> added, boolean fillEmptySpawn) {
        CompletableFuture<Void> stage = fillEmptySpawn ? added.thenCompose(_ -> addEmptyChunks()) : added;
        return stage.handle((_, e) -> e == null ? finish() : fail(e))
                .thenCompose(future -> future);
    }

    private CompletableFuture<Void> finish() {
        if (!FoliaUtil.isFolia()) {
            complete = true;
            schedule();
            return inserted;
        }
        return CompletableFuture.allOf(regionTasks.toArray(new CompletableFuture[0])).thenCompose(_ -> {
            List<CompletableFuture<Void>> tasks = new ArrayList<>();
            for (NoUnloadLevelChunk chunk : regionChunks) {
                tasks.add(TaskFutures.runRegion(plugin, level.getWorld(), chunk.locX, chunk.locZ, () -> {
                    chunk.registerTickContainerInLevel(level);
                    return null;
                }));
            }
            return CompletableFuture.allOf(tasks.toArray(new CompletableFuture[0]));
        });
    }

    /** Stops adding chunks. The returned future fails once nothing is being added anymore */
    private CompletableFuture<Void> fail(Throwable cause) {
        inserted.completeExceptionally(cause);
        return CompletableFuture.allOf(regionTasks.toArray(new CompletableFuture[0])).handle((_, _) -> inserted).thenCompose(future -> future);
    }

    private CompletableFuture<Void> runRegion(PreparedChunk chunk, Runnable task) {
        return TaskFutures.runRegion(plugin, level.getWorld(), chunk.chunk().locX, chunk.chunk().locZ, () -> {
            task.run();
            return null;
        });
    }

    private void schedule() {
        if (scheduled.compareAndSet(false, true)) TaskFutures.executeOnMain(plugin, this::runTurn);
    }

    private void runTurn() {
        if (inserted.isDone()) return;
        if (!plugin.isEnabled()) {
            inserted.completeExceptionally(new IllegalStateException(plugin.getName() + " is disabled"));
            return;
        }
        try {
            long end = System.nanoTime() + MAX_TURN_NANOS;
            int count = 0;
            PreparedChunk chunk;
            while ((chunk = ready.poll()) != null) {
                insert(chunk);
                insertedChunks.add(chunk.chunk());
                if ((++count & 15) == 0 && System.nanoTime() >= end) break;
            }
            // In this order, so chunks added in the meantime either are seen here or schedule another turn
            scheduled.set(false);
            boolean complete = this.complete;
            if (!ready.isEmpty()) {
                schedule();
            } else if (complete && ready.isEmpty()) {
                // Everything starts ticking at the same time, so redstone across chunks stays in sync
                for (NoUnloadLevelChunk loaded : insertedChunks) loaded.registerTickContainerInLevel(level);
                inserted.complete(null);
            }
        } catch (Throwable e) {
            inserted.completeExceptionally(e);
        }
    }

    private void insert(PreparedChunk prepared) {
        NoUnloadLevelChunk chunk = prepared.chunk();
        if (!prepared.light()) ChunkUtils.lightChunk(level, chunk);
        ChunkUtils.insertChunk(level, chunk, prepared.poiChunk(), prepared.preparedHolder(), prepared.completions());
        boolean hasEntities = !prepared.entities().isEmpty();
        if (hasEntities) {
            addEntitiesStatic(level, prepared);
            chunk.setLoadedEntityHash(WorldSaver.entitySlicesHash(prepared.preparedHolder() != null ? prepared.preparedHolder().holder()
                    : level.moonrise$getChunkTaskScheduler().chunkHolderManager.getChunkHolder(chunk.locX, chunk.locZ)));
        }
        if (prepared.ticks() != null) {
            prepared.scheduleTicks(level);
            chunk.setLoadedTicksHash(ChunkConverter.scheduledTicksHash(chunk));
        }
        if (hasEntities || !prepared.light() || !chunk.getBlockEntities().isEmpty()) {
            chunk.setTntDirty(false);
        }
        worldAccess.loadChunkData(level.getWorld(), chunk, prepared.userData());
    }

    private static void addEntitiesStatic(ServerLevel level, PreparedChunk prepared) {
        World world = level.getWorld();
        List<net.minecraft.world.entity.Entity> entities = new ArrayList<>(prepared.entities().size());
        boolean listening = TntEntitySpawnEvent.getHandlerList().getRegisteredListeners().length > 0;
        for (PreparedChunk.PreparedEntity preparedEntity : prepared.entities()) {
            net.minecraft.world.entity.@Nullable Entity entity = NmsCompats.entities().fromCompound(world, preparedEntity.data());
            if (entity == null) continue;
            if (listening) {
                var bukkitEntity = entity.getBukkitEntity();
                if (!new TntEntitySpawnEvent(preparedEntity.entity(), bukkitEntity, bukkitEntity.getLocation(), false).callEvent()) continue;
            }
            entities.add(entity);
        }
        if (!entities.isEmpty()) level.moonrise$getEntityLookup().addEntityChunkEntities(entities, prepared.chunk().getPos());
    }

    /** Fills the area around the center that has no chunks yet, so nothing is generated there */
    private CompletableFuture<Void> addEmptyChunks() {
        int radius = this.spawnRadius;
        Queue<ChunkPos> missing = new ConcurrentLinkedQueue<>();
        for (int x = -radius; x <= radius; x++) {
            for (int z = -radius; z <= radius; z++) {
                if (!spawnPresent.get((x + radius) * spawnSide + (z + radius))) {
                    missing.add(new ChunkPos(x, z));
                }
            }
        }
        CompletableFuture<?>[] tasks = new CompletableFuture[Math.min(TaskFutures.SMALL_TASK_THREADS, missing.size() / 16 + 1)];
        for (int i = 0; i < tasks.length; i++) {
            tasks[i] = CompletableFuture.runAsync(() -> {
                ChunkPos pos;
                while ((pos = missing.poll()) != null) add(PreparedChunk.createEmpty(level, pos));
            }, TaskFutures.CODEC_EXECUTOR);
        }
        return CompletableFuture.allOf(tasks);
    }
}
