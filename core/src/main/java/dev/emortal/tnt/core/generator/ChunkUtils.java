package dev.emortal.tnt.core.generator;

import ca.spottedleaf.concurrentutil.lock.ReentrantAreaLock;
import ca.spottedleaf.concurrentutil.util.ConcurrentUtil;
import ca.spottedleaf.moonrise.common.PlatformHooks;
import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import ca.spottedleaf.moonrise.common.util.WorldUtil;
import ca.spottedleaf.moonrise.patches.chunk_system.level.entity.ChunkEntitySlices;
import ca.spottedleaf.moonrise.patches.chunk_system.level.poi.PoiChunk;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkHolderManager;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkTaskScheduler;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.NewChunkHolder;
import ca.spottedleaf.moonrise.patches.starlight.light.StarLightEngine;
import ca.spottedleaf.moonrise.patches.starlight.light.StarLightInterface;
import dev.emortal.tnt.core.util.HeightmapUtil;
import dev.emortal.tnt.core.world.NoUnloadLevelChunk;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ThreadedLevelLightEngine;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.jetbrains.annotations.Nullable;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.util.function.Supplier;

public class ChunkUtils {
    static final Supplier<FullChunkStatus> ENTITY_TICKING_SUPPLIER = () -> FullChunkStatus.ENTITY_TICKING;

    private static final MethodHandle GET_OR_CREATE_CHUNK_HOLDER_HANDLE;
    private static final MethodHandle REMOVE_CHUNK_HOLDER_HANDLE;
    private static final VarHandle CURRENT_CHUNK_HANDLE;
    private static final VarHandle CURRENT_GEN_STATUS_HANDLE;
    private static final VarHandle CHUNK_COMPLETIONS_HANDLE;
    private static final VarHandle LAST_CHUNK_COMPLETION_HANDLE;
    private static final VarHandle ENTITY_CHUNK_HANDLE;
    private static final VarHandle POI_CHUNK_HANDLE;
    private static final VarHandle GENERATION_TASK_HANDLE;
    private static final VarHandle REQUESTED_GEN_STATUS_HANDLE;
    private static final VarHandle CHUNK_COMPLETION_ARRAY_HANDLE = ConcurrentUtil.getArrayHandle(NewChunkHolder.ChunkCompletion[].class);
    private static final ChunkStatus[] ALL_STATUSES = ChunkStatus.getStatusList().toArray(new ChunkStatus[0]);
    private static final int FULL_STATUS_INDEX = ChunkStatus.FULL.getIndex();
    private static final boolean SEQUENTIAL_STATUS_INDICES = checkSequentialStatuses();

    private static boolean checkSequentialStatuses() {
        for (int i = 0; i < ALL_STATUSES.length; i++) {
            if (ALL_STATUSES[i].getIndex() != i) return false;
        }
        return FULL_STATUS_INDEX >= 0 && FULL_STATUS_INDEX < ALL_STATUSES.length;
    }

    /** Pre-builds all {@link NewChunkHolder.ChunkCompletion} entries off-thread so main-thread insertion allocates nothing */
    static NewChunkHolder.ChunkCompletion[] buildCompletions(NoUnloadLevelChunk chunk) {
        NewChunkHolder.ChunkCompletion[] completions = new NewChunkHolder.ChunkCompletion[ALL_STATUSES.length];
        if (SEQUENTIAL_STATUS_INDICES) {
            for (int i = 0; i < ALL_STATUSES.length; i++) {
                completions[i] = new NewChunkHolder.ChunkCompletion(chunk, ALL_STATUSES[i]);
            }
        } else {
            for (ChunkStatus status : ALL_STATUSES) {
                completions[status.getIndex()] = new NewChunkHolder.ChunkCompletion(chunk, status);
            }
        }
        return completions;
    }

    static {
        try {
            GET_OR_CREATE_CHUNK_HOLDER_HANDLE = MethodHandles
                    .privateLookupIn(ChunkHolderManager.class, MethodHandles.lookup())
                    .findVirtual(ChunkHolderManager.class, "getOrCreateChunkHolder", MethodType.methodType(NewChunkHolder.class, int.class, int.class));
            REMOVE_CHUNK_HOLDER_HANDLE = MethodHandles
                    .privateLookupIn(ChunkHolderManager.class, MethodHandles.lookup())
                    .findVirtual(ChunkHolderManager.class, "removeChunkHolder", MethodType.methodType(void.class, NewChunkHolder.class));

            CURRENT_CHUNK_HANDLE = MethodHandles
                    .privateLookupIn(NewChunkHolder.class, MethodHandles.lookup())
                    .findVarHandle(NewChunkHolder.class, "currentChunk", ChunkAccess.class);
            CURRENT_GEN_STATUS_HANDLE = MethodHandles
                    .privateLookupIn(NewChunkHolder.class, MethodHandles.lookup())
                    .findVarHandle(NewChunkHolder.class, "currentGenStatus", ChunkStatus.class);
            CHUNK_COMPLETIONS_HANDLE = MethodHandles
                    .privateLookupIn(NewChunkHolder.class, MethodHandles.lookup())
                    .findVarHandle(NewChunkHolder.class, "chunkCompletions", NewChunkHolder.ChunkCompletion[].class);
            LAST_CHUNK_COMPLETION_HANDLE = MethodHandles
                    .privateLookupIn(NewChunkHolder.class, MethodHandles.lookup())
                    .findVarHandle(NewChunkHolder.class, "lastChunkCompletion", NewChunkHolder.ChunkCompletion.class);
            ENTITY_CHUNK_HANDLE = MethodHandles
                    .privateLookupIn(NewChunkHolder.class, MethodHandles.lookup())
                    .findVarHandle(NewChunkHolder.class, "entityChunk", ChunkEntitySlices.class);
            POI_CHUNK_HANDLE = MethodHandles
                    .privateLookupIn(NewChunkHolder.class, MethodHandles.lookup())
                    .findVarHandle(NewChunkHolder.class, "poiChunk", PoiChunk.class);
            GENERATION_TASK_HANDLE = MethodHandles
                    .privateLookupIn(NewChunkHolder.class, MethodHandles.lookup())
                    .findVarHandle(NewChunkHolder.class, "generationTask", ca.spottedleaf.moonrise.patches.chunk_system.scheduling.task.ChunkProgressionTask.class);
            REQUESTED_GEN_STATUS_HANDLE = MethodHandles
                    .privateLookupIn(NewChunkHolder.class, MethodHandles.lookup())
                    .findVarHandle(NewChunkHolder.class, "requestedGenStatus", ChunkStatus.class);
        } catch (NoSuchFieldException | IllegalAccessException | NoSuchMethodException e) {
            throw new RuntimeException(e);
        }
    }

    /** Ensure static MethodHandles/VarHandles are initialized (used by prewarmOnStartup) */
    public static void prewarm() {
    }

    /** Holder and entity slices prepared off-thread so main-thread insertion avoids locking and allocations */
    record PreparedHolder(NewChunkHolder holder, boolean attachedPoiChunk, @Nullable ChunkEntitySlices prebuiltSlices) {
    }

    /**
     * Creates the holder of a chunk off-thread, attaches the pre-built {@link PoiChunk} under the same locks, and
     * pre-allocates {@link ChunkEntitySlices} so the main thread does neither. Only for Paper.
     */
    static PreparedHolder prepareHolder(ServerLevel level, int chunkX, int chunkZ, PoiChunk poiChunk) {
        ChunkTaskScheduler scheduler = level.moonrise$getChunkTaskScheduler();
        ReentrantAreaLock.Node ticketLock = scheduler.chunkHolderManager.ticketLockArea.lock(chunkX, chunkZ);
        ReentrantAreaLock.Node schedulingLock = scheduler.schedulingLockArea.lock(chunkX, chunkZ);
        NewChunkHolder holder;
        boolean attachedPoi = false;
        try {
            holder = (NewChunkHolder) GET_OR_CREATE_CHUNK_HOLDER_HANDLE.invokeExact(scheduler.chunkHolderManager, chunkX, chunkZ);
            if (holder.getPoiChunk() == null) {
                POI_CHUNK_HANDLE.set(holder, poiChunk);
                attachedPoi = true;
            }
        } catch (Throwable e) {
            throw new RuntimeException(e);
        } finally {
            scheduler.schedulingLockArea.unlock(schedulingLock);
            scheduler.chunkHolderManager.ticketLockArea.unlock(ticketLock);
        }
        ChunkEntitySlices slices = null;
        if (holder.getEntityChunk() == null) {
            slices = new ChunkEntitySlices(
                    holder.world, holder.chunkX, holder.chunkZ, holder.getChunkStatus(),
                    holder.holderData, WorldUtil.getMinSection(holder.world), WorldUtil.getMaxSection(holder.world)
            );
            slices.setTransient(false);
        }
        return new PreparedHolder(holder, attachedPoi, slices);
    }

    /**
     * Makes a chunk part of the level, has to run on the thread that owns it. The tick containers are not registered
     * yet, so nothing in the chunk ticks before {@link NoUnloadLevelChunk#registerTickContainerInLevel}
     */
    public static void insertChunk(ServerLevel serverLevel, NoUnloadLevelChunk newLevelChunk, PoiChunk poiChunk) {
        insertChunk(serverLevel, newLevelChunk, poiChunk, null, null);
    }

    static void insertChunk(ServerLevel serverLevel, NoUnloadLevelChunk newLevelChunk, PoiChunk poiChunk,
                            @Nullable PreparedHolder prepared, NewChunkHolder.ChunkCompletion @Nullable [] prebuiltCompletions) {
        NewChunkHolder newChunkHolder;
        boolean attachedPoiChunk = false;
        boolean fast = prepared != null;
        if (fast) {
            if (!newLevelChunk.isLightCorrect()) newLevelChunk.setLightCorrect(true);
            newChunkHolder = prepared.holder();
            attachedPoiChunk = prepared.attachedPoiChunk();
        } else {
            newLevelChunk.setLightCorrect(true);
            newLevelChunk.tryMarkSaved();
            newLevelChunk.needsDecoration = false;
            newLevelChunk.mustNotSave = true;
            newLevelChunk.setFullStatus(ENTITY_TICKING_SUPPLIER);

            int chunkX = newLevelChunk.locX;
            int chunkZ = newLevelChunk.locZ;
            ChunkTaskScheduler chunkTaskScheduler = serverLevel.moonrise$getChunkTaskScheduler();
            ChunkHolderManager chunkHolderManager = chunkTaskScheduler.chunkHolderManager;

            ReentrantAreaLock.Node lock = chunkHolderManager.ticketLockArea.lock(chunkX, chunkZ);
            ReentrantAreaLock.Node lock1 = chunkTaskScheduler.schedulingLockArea.lock(chunkX, chunkZ);
            try {
                newChunkHolder = (NewChunkHolder) GET_OR_CREATE_CHUNK_HOLDER_HANDLE.invokeExact(chunkHolderManager, chunkX, chunkZ);
                if (newChunkHolder.getPoiChunk() == null) {
                    POI_CHUNK_HANDLE.set(newChunkHolder, poiChunk);
                    attachedPoiChunk = true;
                }
            } catch (Throwable e) {
                throw new RuntimeException(e);
            } finally {
                chunkTaskScheduler.schedulingLockArea.unlock(lock1);
                chunkHolderManager.ticketLockArea.unlock(lock);
            }
            HeightmapUtil.ensurePrimed(newLevelChunk);
        }

        CURRENT_CHUNK_HANDLE.set(newChunkHolder, newLevelChunk);
        CURRENT_GEN_STATUS_HANDLE.set(newChunkHolder, ChunkStatus.FULL);
        newLevelChunk.moonrise$setChunkHolder(newChunkHolder);

        NewChunkHolder.ChunkCompletion[] chunkCompletions = (NewChunkHolder.ChunkCompletion[]) CHUNK_COMPLETIONS_HANDLE.get(newChunkHolder);
        if (fast && prebuiltCompletions != null && prebuiltCompletions.length == chunkCompletions.length) {
            // Zero main-thread allocations; single volatile store below publishes all copied array slots
            System.arraycopy(prebuiltCompletions, 0, chunkCompletions, 0, prebuiltCompletions.length);
            LAST_CHUNK_COMPLETION_HANDLE.setVolatile(newChunkHolder, prebuiltCompletions[FULL_STATUS_INDEX]);
        } else {
            NewChunkHolder.ChunkCompletion fullCompletion = null;
            for (ChunkStatus status : ALL_STATUSES) {
                NewChunkHolder.ChunkCompletion completion = new NewChunkHolder.ChunkCompletion(newLevelChunk, status);
                if (fast) {
                    CHUNK_COMPLETION_ARRAY_HANDLE.set(chunkCompletions, status.getIndex(), completion);
                } else {
                    CHUNK_COMPLETION_ARRAY_HANDLE.setRelease(chunkCompletions, status.getIndex(), completion);
                }
                if (status == ChunkStatus.FULL) {
                    fullCompletion = completion;
                }
            }
            if (fullCompletion != null) {
                // Single volatile store publishes all plain array writes above
                LAST_CHUNK_COMPLETION_HANDLE.setVolatile(newChunkHolder, fullCompletion);
            }
        }

        if (!fast) newLevelChunk.runPostLoad();
        newLevelChunk.setLoaded(true);
        if (!newLevelChunk.getBlockEntities().isEmpty()) {
            newLevelChunk.registerAllBlockEntitiesAfterLevelLoad();
        }
        if (attachedPoiChunk && !poiChunk.isLoaded()) {
            poiChunk.load();
        }

        // Something may have loaded the chunk before the world was complete
        if (newChunkHolder.getEntityChunk() == null) {
            ChunkEntitySlices slices = fast && prepared.prebuiltSlices() != null ? prepared.prebuiltSlices() : createEntitySlices(newChunkHolder);
            ENTITY_CHUNK_HANDLE.set(newChunkHolder, slices);
            newChunkHolder.world.moonrise$getEntityLookup().entitySectionLoad(newChunkHolder.chunkX, newChunkHolder.chunkZ, slices);
        }
    }

    /**
     * Atomically checks under Moonrise's ticket & scheduling locks that no chunk or generation task already exists at
     * {@code (chunkX, chunkZ)}, and if free, inserts {@code newLevelChunk} directly at {@link ChunkStatus#FULL}
     * (bypassing all 12 ProtoChunk stages and Starlight relighting). Returns {@code false} without side effects if
     * Moonrise has already loaded or scheduled this chunk. Must run on the chunk's tick thread.
     */
    static boolean tryInsertLazyChunk(ServerLevel serverLevel, NoUnloadLevelChunk newLevelChunk, PoiChunk poiChunk,
                                      NewChunkHolder.ChunkCompletion @Nullable [] prebuiltCompletions) {
        int chunkX = newLevelChunk.locX;
        int chunkZ = newLevelChunk.locZ;
        ChunkTaskScheduler scheduler = serverLevel.moonrise$getChunkTaskScheduler();
        ChunkHolderManager manager = scheduler.chunkHolderManager;

        NewChunkHolder holder;
        boolean attachedPoi = false;
        ReentrantAreaLock.Node lock = manager.ticketLockArea.lock(chunkX, chunkZ);
        ReentrantAreaLock.Node lock1 = scheduler.schedulingLockArea.lock(chunkX, chunkZ);
        try {
            NewChunkHolder existing = manager.getChunkHolder(chunkX, chunkZ);
            if (existing != null) {
                if (existing.getCurrentChunk() != null
                        || GENERATION_TASK_HANDLE.get(existing) != null
                        || REQUESTED_GEN_STATUS_HANDLE.get(existing) != null) {
                    return false;
                }
                holder = existing;
            } else {
                holder = (NewChunkHolder) GET_OR_CREATE_CHUNK_HOLDER_HANDLE.invokeExact(manager, chunkX, chunkZ);
            }
            if (holder.getPoiChunk() == null) {
                POI_CHUNK_HANDLE.set(holder, poiChunk);
                attachedPoi = true;
            }
        } catch (Throwable e) {
            throw new RuntimeException(e);
        } finally {
            scheduler.schedulingLockArea.unlock(lock1);
            manager.ticketLockArea.unlock(lock);
        }

        insertChunk(serverLevel, newLevelChunk, poiChunk, new PreparedHolder(holder, attachedPoi, null), prebuiltCompletions);
        return true;
    }

    /**
     * Losslessly evicts a clean (unmodified) {@link NoUnloadLevelChunk} from Moonrise without scheduling any vanilla
     * region-file disk I/O, freeing the chunk, its {@link NewChunkHolder}, {@link ChunkEntitySlices}, and
     * {@link PoiChunk} so RAM stays flat during long survival exploration. Returns {@code false} if any ticket,
     * generation task, neighbour dependency, or player still references the chunk. Must run on the main thread.
     */
    static boolean tryEvictCleanChunk(ServerLevel serverLevel, int chunkX, int chunkZ) {
        ChunkTaskScheduler scheduler = serverLevel.moonrise$getChunkTaskScheduler();
        ChunkHolderManager manager = scheduler.chunkHolderManager;

        NewChunkHolder holder;
        LevelChunk chunk;
        ChunkEntitySlices slices;
        PoiChunk poi;

        ReentrantAreaLock.Node ticketLock = manager.ticketLockArea.lock(chunkX, chunkZ);
        ReentrantAreaLock.Node schedLock = scheduler.schedulingLockArea.lock(chunkX, chunkZ);
        try {
            holder = manager.getChunkHolder(chunkX, chunkZ);
            if (holder == null || holder.isSafeToUnload() != null) return false;
            ChunkAccess current = holder.getCurrentChunk();
            if (!(current instanceof LevelChunk levelChunk)) return false;

            chunk = levelChunk;
            chunk.mustNotSave = true;
            slices = holder.getEntityChunk();
            poi = holder.getPoiChunk();

            CURRENT_CHUNK_HANDLE.set(holder, null);
            CURRENT_GEN_STATUS_HANDLE.set(holder, null);
            NewChunkHolder.ChunkCompletion[] completions = (NewChunkHolder.ChunkCompletion[]) CHUNK_COMPLETIONS_HANDLE.get(holder);
            for (int i = 0; i < completions.length; i++) {
                CHUNK_COMPLETION_ARRAY_HANDLE.setRelease(completions, i, null);
            }
            LAST_CHUNK_COMPLETION_HANDLE.setVolatile(holder, null);
            ENTITY_CHUNK_HANDLE.set(holder, null);
            POI_CHUNK_HANDLE.set(holder, null);
        } finally {
            scheduler.schedulingLockArea.unlock(schedLock);
            manager.ticketLockArea.unlock(ticketLock);
        }

        Boolean prevBlock = manager.blockTicketUpdates();
        boolean entitiesPrevented = false;
        try {
            chunk.setLoaded(false);
            PlatformHooks.get().chunkUnloadFromWorld(chunk);
            serverLevel.unload(chunk);
            if (slices != null) {
                if (slices.unload()) {
                    entitiesPrevented = true;
                }
            }
            if (poi != null && poi.isLoaded()) {
                serverLevel.getPoiManager().moonrise$onUnload(CoordinateUtils.getChunkKey(chunkX, chunkZ));
            }
        } finally {
            manager.unblockTicketUpdates(prevBlock);
        }

        ticketLock = manager.ticketLockArea.lock(chunkX, chunkZ);
        schedLock = scheduler.schedulingLockArea.lock(chunkX, chunkZ);
        try {
            if (entitiesPrevented) {
                slices.setTransient(true);
                ENTITY_CHUNK_HANDLE.set(holder, slices);
            } else if (holder.isSafeToUnload() == null
                    && holder.getCurrentChunk() == null
                    && holder.getEntityChunk() == null
                    && holder.getPoiChunk() == null) {
                REMOVE_CHUNK_HOLDER_HANDLE.invokeExact(manager, holder);
            }
        } catch (Throwable e) {
            throw new RuntimeException(e);
        } finally {
            scheduler.schedulingLockArea.unlock(schedLock);
            manager.ticketLockArea.unlock(ticketLock);
        }
        return true;
    }

    public static void lightChunk(ServerLevel level, LevelChunk chunk) {
        ThreadedLevelLightEngine threadedEngine = (ThreadedLevelLightEngine) level.getLightEngine();
        StarLightInterface starlight = threadedEngine.starlight$getLightEngine();
        starlight.lightChunk(chunk, StarLightEngine.getEmptySectionsForChunk(chunk));
    }

    private static ChunkEntitySlices createEntitySlices(NewChunkHolder holder) {
        ChunkEntitySlices slices = new ChunkEntitySlices(
                holder.world, holder.chunkX, holder.chunkZ, holder.getChunkStatus(),
                holder.holderData, WorldUtil.getMinSection(holder.world), WorldUtil.getMaxSection(holder.world)
        );
        slices.setTransient(false);
        return slices;
    }
}
