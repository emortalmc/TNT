package dev.emortal.tnt.core.world;

import ca.spottedleaf.concurrentutil.util.Priority;
import ca.spottedleaf.moonrise.patches.chunk_system.level.entity.ChunkEntitySlices;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.NewChunkHolder;
import dev.emortal.tnt.core.NmsCompats;
import dev.emortal.tnt.core.config.Config;
import dev.emortal.tnt.core.userdata.EntityUtil;
import dev.emortal.tnt.core.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.piston.PistonMovingBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/** Creates {@link TntChunk}s from the chunks of a loaded world */
public final class ChunkConverter {
    private static final Logger LOGGER = LoggerFactory.getLogger(ChunkConverter.class);
    private static final @Nullable MethodHandle FOLIA_REDSTONE_GAME_TIME = findFoliaRedstoneGameTime();

    private ChunkConverter() {
    }

    /** What to save in addition to blocks, biomes, block entities and entities */
    public record Options(boolean light, boolean ticks, boolean heightmaps, boolean structures) {
        public static final Options ALL = new Options(true, true, true, true);

        public Options(boolean light, boolean ticks, boolean heightmaps) {
            this(light, ticks, heightmaps, true);
        }

        public static Options of(Config config) {
            return new Options(config.saveLight(), config.saveTicks(), true, true);
        }

        Options withTicks(boolean ticks) {
            return new Options(light, ticks, heightmaps, structures);
        }
    }

    record RawBlockEntity(BlockState state, BlockEntityData data) {
    }

    /** A copy of everything in a chunk that can only be read on its tick thread */
    record Snapshot(int chunkX, int chunkZ, ChunkAccess chunkRef, TntSection[] sections, ChunkAccess.@Nullable PackedTicks ticks,
                    long @Nullable [][] heightmaps, @Nullable List<RawBlockEntity> rawBlockEntities,
                    List<TntEntity> entities, @Nullable CompoundTag persistentData, byte[] userData, boolean includeLight,
                    StructureUtil.@Nullable RawSnapshot rawStructures) {
    }

    private static @Nullable MethodHandle findFoliaRedstoneGameTime() {
        if (!FoliaUtil.isFolia()) return null;
        try {
            return MethodHandles.publicLookup().findVirtual(Level.class, "getRedstoneGameTime", MethodType.methodType(long.class));
        } catch (NoSuchMethodException | IllegalAccessException e) {
            return null;
        }
    }

    private static long tickGameTime(ServerLevel level) {
        if (FOLIA_REDSTONE_GAME_TIME != null) {
            try {
                return (long) FOLIA_REDSTONE_GAME_TIME.invokeExact((Level) level);
            } catch (Throwable ignored) {
                // e.g. during shutdown when no regionized world data is bound to the current thread
            }
        }
        return level.getGameTime();
    }

    private static boolean hasTicks(ChunkAccess chunk) {
        return chunk.getBlockTicks().count() > 0 || chunk.getFluidTicks().count() > 0;
    }

    public static boolean changesWithTicks(ChunkAccess chunk) {
        if (hasTicks(chunk)) return true;
        if (!(chunk instanceof LevelChunk levelChunk)) return false;
        if (levelChunk.getBlockEntities().isEmpty() || !mayHaveMovingPiston(chunk)) return false;
        for (BlockEntity blockEntity : levelChunk.getBlockEntities().values()) {
            if (blockEntity instanceof PistonMovingBlockEntity) return true;
        }
        return false;
    }

    /** Fast snapshot hash of scheduled ticks and active moving pistons for clean-chunk & incremental-save checks */
    public static int scheduledTicksHash(ChunkAccess chunk) {
        int b = chunk.getBlockTicks().count();
        int f = chunk.getFluidTicks().count();
        int p = 0;
        if (chunk instanceof LevelChunk lc && !lc.getBlockEntities().isEmpty() && mayHaveMovingPiston(chunk)) {
            for (BlockEntity be : lc.getBlockEntities().values()) {
                if (be instanceof PistonMovingBlockEntity) {
                    p = 1;
                    break;
                }
            }
        }
        return (b * 1009) ^ (f * 37) ^ p;
    }

    /** Only looks at the palettes, which is a lot quicker than going through all block entities */
    private static boolean mayHaveMovingPiston(ChunkAccess chunk) {
        for (LevelChunkSection section : chunk.getSections()) {
            if (section.getStates().maybeHas(state -> state.getBlock() == Blocks.MOVING_PISTON)) return true;
        }
        return false;
    }

    /** @return null if there is nothing in the chunk to save */
    static @Nullable Snapshot snapshot(@Nullable NewChunkHolder holder, ChunkAccess chunk, ServerLevel level, TntWorldAccess worldAccess, BlockSelector selector, Options options) {
        List<Entity> bukkitEntities = findEntities(holder == null ? null : holder.getEntityChunk(), selector);
        byte[] userData = worldAccess.saveChunkData(chunk, bukkitEntities.isEmpty() ? EMPTY_ENTITIES : bukkitEntities.toArray(new Entity[0]));
        CompoundTag persistentData = chunk.persistentDataContainer.isEmpty() ? null : chunk.persistentDataContainer.toTagCompound();
        StructureUtil.RawSnapshot rawStructures = (options.structures() && !(selector instanceof BlockSelector.RegionBlockSelector))
                ? StructureUtil.capture(level, chunk) : null;
        // Lets most chunks around a world be skipped without copying them
        if (bukkitEntities.isEmpty() && userData.length == 0 && persistentData == null && rawStructures == null && !hasTicks(chunk) && hasDefaultSections(chunk)) return null;

        boolean lightCopy = selector == BlockSelector.ALL;
        TntSection[] sections = new TntSection[chunk.getSectionsCount()];
        for (int i = 0; i < sections.length; i++) {
            LevelChunkSection section = chunk.getSection(i);
            boolean onlyAir = section.hasOnlyAir();
            @SuppressWarnings("unchecked")
            PalettedContainer.Data<Holder<Biome>> biomes = ((PalettedContainer<Holder<Biome>>) section.getBiomes()).data;
            PalettedContainer.Data<BlockState> copiedBlocks = lightCopy ? Sections.lightweightSnapshot(section.getStates().data) : Sections.copy(section.getStates().data);
            PalettedContainer.Data<Holder<Biome>> copiedBiomes = lightCopy ? Sections.lightweightSnapshot(biomes) : Sections.copy(biomes);
            sections[i] = new TntSection(copiedBlocks, copiedBiomes, onlyAir, null)
                    .filter(selector, chunk.locX, chunk.locZ, chunk.getMinSectionY() + i);
        }

        ChunkAccess.PackedTicks ticks = options.ticks() ? chunk.getTicksForSerialization(tickGameTime(level)) : null;
        if (ticks != null && selector != BlockSelector.ALL) {
            ticks = new ChunkAccess.PackedTicks(
                    ticks.blocks().stream().filter(tick -> selector.test(tick.pos().getX(), tick.pos().getY(), tick.pos().getZ())).toList(),
                    ticks.fluids().stream().filter(tick -> selector.test(tick.pos().getX(), tick.pos().getY(), tick.pos().getZ())).toList());
        }
        // The heightmaps are for all blocks, so they are wrong if some are left out
        long[][] heightmaps = options.heightmaps() && selector == BlockSelector.ALL ? HeightmapUtil.snapshot(chunk) : null;

        List<RawBlockEntity> rawBlockEntities = null;
        Collection<BlockEntity> foundBe = findBlockEntities(chunk);
        if (!foundBe.isEmpty()) {
            rawBlockEntities = new ArrayList<>();
            for (BlockEntity blockEntity : foundBe) {
                BlockPos pos = blockEntity.getBlockPos();
                if (blockEntity.isRemoved() || !selector.test(pos.getX(), pos.getY(), pos.getZ())) continue;
                BlockEntityData raw = BlockEntities.saveRawForOffThreadFilter(blockEntity);
                if (raw != null) rawBlockEntities.add(new RawBlockEntity(blockEntity.getBlockState(), raw));
            }
        }

        List<TntEntity> entities = bukkitEntities.isEmpty() ? List.of() : new ArrayList<>(bukkitEntities.size());
        for (Entity entity : bukkitEntities) {
            try {
                TntEntity saved = EntityUtil.toTntEntity(entity, chunk.locX, chunk.locZ, NmsCompats.entities());
                if (saved != null) entities.add(saved);
            } catch (Exception e) {
                LOGGER.error("Failed to save entity {}", entity.getUniqueId(), e);
            }
        }
        return new Snapshot(chunk.locX, chunk.locZ, chunk, sections, ticks, heightmaps, rawBlockEntities, entities,
                persistentData, userData, options.light() && chunk.isLightCorrect(), rawStructures);
    }

    private static final Entity[] EMPTY_ENTITIES = new Entity[0];

    /** Finishes conversion off the tick thread: filters default block entities & snapshots light */
    static @Nullable TntChunk finishSnapshot(@Nullable Snapshot parts) {
        if (parts == null) return null;
        List<BlockEntityData> blockEntities = List.of();
        if (parts.rawBlockEntities() != null && !parts.rawBlockEntities().isEmpty()) {
            List<BlockEntityData> filtered = new ArrayList<>(parts.rawBlockEntities().size());
            for (RawBlockEntity raw : parts.rawBlockEntities()) {
                BlockEntityData kept = BlockEntities.filterDefault(raw.state(), raw.data());
                if (kept != null) filtered.add(kept);
            }
            if (filtered.size() > 1) {
                filtered.sort(Comparator.comparingInt(BlockEntityData::y).thenComparingInt(BlockEntityData::z).thenComparingInt(BlockEntityData::x));
            }
            blockEntities = filtered;
        }
        ChunkAccess chunk = parts.chunkRef();
        boolean light = parts.includeLight();
        ChunkStructures structures = StructureUtil.finish(parts.rawStructures());
        TntChunk converted = new TntChunk(parts.chunkX(), parts.chunkZ(), parts.sections(),
                light ? LightUtil.snapshot(chunk.starlight$getBlockNibbles()) : null,
                light ? LightUtil.snapshot(chunk.starlight$getSkyNibbles()) : null,
                parts.heightmaps(), blockEntities, parts.entities(), parts.ticks(), parts.persistentData(), parts.userData(),
                null, null, null, structures);
        return converted.isDefault() ? null : converted;
    }

    private static Collection<BlockEntity> findBlockEntities(ChunkAccess chunk) {
        if (chunk instanceof NoUnloadLevelChunk levelChunk && !levelChunk.hasPendingBlockEntities()) return levelChunk.getBlockEntities().values();
        List<BlockEntity> blockEntities = new ArrayList<>();
        for (BlockPos pos : chunk.getBlockEntitiesPos()) {
            BlockEntity blockEntity = getBlockEntity(chunk, pos);
            if (blockEntity != null) blockEntities.add(blockEntity);
        }
        return blockEntities;
    }

    private static List<Entity> findEntities(@Nullable ChunkEntitySlices entitySlices, BlockSelector selector) {
        if (entitySlices == null || entitySlices.isEmpty()) return List.of();
        List<Entity> entities = new ArrayList<>();
        for (net.minecraft.world.entity.Entity entity : entitySlices.getAllEntities()) {
            if (!selector.test(entity.getBlockX(), entity.getBlockY(), entity.getBlockZ())) continue;
            Entity bukkitEntity = entity.getBukkitEntity();
            if (bukkitEntity.getType() != EntityType.PLAYER && bukkitEntity.isPersistent()) entities.add(bukkitEntity);
        }
        return entities;
    }

    @SuppressWarnings("unchecked")
    private static boolean hasDefaultSections(ChunkAccess chunk) {
        BlockState plainAir = Blocks.AIR.defaultBlockState();
        for (LevelChunkSection section : chunk.getSections()) {
            if (!section.hasOnlyAir()) return false;
            Palette<BlockState> blockPalette = section.getStates().data.palette();
            if (blockPalette.getSize() != 1 || blockPalette.valueFor(0) != plainAir) {
                if (blockPalette.maybeHas(state -> state.isAir() && state != plainAir)) return false;
            }
            Palette<Holder<Biome>> biomePalette = ((PalettedContainer<Holder<Biome>>) section.getBiomes()).data.palette();
            if (biomePalette.getSize() != 1 || !biomePalette.valueFor(0).is(Biomes.PLAINS)) return false;
        }
        return true;
    }

    /**
     * While the server is stopping this goes straight to the chunk's own block entities. The captured block entities
     * that {@link LevelChunk#getBlockEntity} looks at first live in region data on Folia, which the thread stopping
     * the server cannot reach, and nothing is capturing block entities by then anyway
     */
    private static @Nullable BlockEntity getBlockEntity(ChunkAccess chunk, BlockPos pos) {
        if (ShutdownExecutor.isRunning() && chunk instanceof LevelChunk levelChunk) return levelChunk.getBlockEntities().get(pos);
        return chunk.getBlockEntity(pos);
    }

    /**
     * Copies a chunk on its tick thread and does the rest on another one
     *
     * @param loadChunks whether to load the chunk if necessary
     * @return null if the chunk isn't loaded, or there is nothing in it to save
     */
    public static CompletableFuture<@Nullable TntChunk> convert(World world, int chunkX, int chunkZ, TntWorldAccess worldAccess, BlockSelector selector, Options options, boolean loadChunks) {
        return convert(world, chunkX, chunkZ, worldAccess, selector, options, loadChunks, null);
    }

    static CompletableFuture<@Nullable TntChunk> convert(World world, int chunkX, int chunkZ, TntWorldAccess worldAccess, BlockSelector selector, Options options, boolean loadChunks, @Nullable Snapshot snapshot) {
        ServerLevel level = ((CraftWorld) world).getHandle();
        var scheduler = level.moonrise$getChunkTaskScheduler();
        // Only full chunks have light
        ChunkStatus status = options.light() ? ChunkStatus.FULL : ChunkStatus.FEATURES;
        NewChunkHolder holder = scheduler.chunkHolderManager.getChunkHolder(chunkX, chunkZ);
        ChunkAccess currentChunk = holder != null ? holder.getCurrentChunk() : null;
        if (currentChunk != null && currentChunk.getPersistedStatus().isOrAfter(status)) {
            return convert(world, holder, currentChunk, worldAccess, selector, options, snapshot);
        }
        if (!loadChunks) return CompletableFuture.completedFuture(null);

        CompletableFuture<@Nullable TntChunk> future = new CompletableFuture<>();
        scheduler.scheduleChunkLoad(chunkX, chunkZ, status, true, Priority.LOW, chunk -> {
            if (chunk == null) {
                future.completeExceptionally(new IllegalStateException("Failed to load chunk " + chunkX + " " + chunkZ));
                return;
            }
            convert(world, scheduler.chunkHolderManager.getChunkHolder(chunkX, chunkZ), chunk, worldAccess, selector, options, snapshot)
                    .whenComplete((converted, e) -> {
                        if (e != null) future.completeExceptionally(e);
                        else future.complete(converted);
                    });
        });
        return future;
    }

    private static CompletableFuture<@Nullable TntChunk> convert(World world, @Nullable NewChunkHolder holder, ChunkAccess chunk, TntWorldAccess worldAccess, BlockSelector selector, Options options, @Nullable Snapshot existing) {
        ServerLevel level = ((CraftWorld) world).getHandle();
        CompletableFuture<@Nullable Snapshot> snapshot = existing != null ? CompletableFuture.completedFuture(existing)
                : TaskFutures.runForSave(worldAccess.getPlugin(), world, chunk.locX, chunk.locZ, () -> snapshot(holder, chunk, level, worldAccess, selector, options));
        return snapshot.thenApplyAsync(ChunkConverter::finishSnapshot, TaskFutures.VIRTUAL_THREAD_EXECUTOR);
    }
}
