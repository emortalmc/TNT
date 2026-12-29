package dev.emortal.tnt.core.generator;

import ca.spottedleaf.moonrise.patches.chunk_system.level.poi.PoiChunk;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.NewChunkHolder;
import ca.spottedleaf.moonrise.patches.starlight.light.SWMRNibbleArray;
import dev.emortal.tnt.core.config.Config;
import dev.emortal.tnt.core.format.CorruptWorldException;
import dev.emortal.tnt.core.util.*;
import dev.emortal.tnt.core.world.*;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.SavedTick;
import net.minecraft.world.ticks.TickContainerAccess;
import org.bukkit.Location;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * A chunk with everything done that doesn't have to happen on the tick thread
 *
 * @param light whether the chunk was saved with light, otherwise it still has to be lit
 */
record PreparedChunk(NoUnloadLevelChunk chunk, PoiChunk poiChunk, boolean light, List<PreparedEntity> entities,
                     ChunkAccess.@Nullable PackedTicks ticks, @Nullable Object userData,
                     ChunkUtils.@Nullable PreparedHolder preparedHolder,
                     NewChunkHolder.ChunkCompletion @Nullable [] completions) {

    record PreparedEntity(TntEntity entity, CompoundTag data) {
    }

    PreparedChunk withHolder(ChunkUtils.PreparedHolder holder) {
        return new PreparedChunk(chunk, poiChunk, light, entities, ticks, userData, holder, completions);
    }

    /** @param copy whether the chunk is used again afterwards, so nothing of it may be given to the level */
    static PreparedChunk create(ServerLevel level, TntChunk chunk, Config config, TntWorldAccess worldAccess, boolean copy) {
        ChunkPos pos = new ChunkPos(chunk.x(), chunk.z());
        boolean tickingBlocks = config.gamerules().get("random_tick_speed") instanceof Number speed && speed.intValue() > 0;
        LevelChunkSection[] sections = new LevelChunkSection[level.getSectionsCount()];
        if (chunk.sections().length != sections.length) {
            throw new IllegalArgumentException("Saved with a height of " + chunk.sections().length * 16 + " blocks, but the world has " + sections.length * 16);
        }
        boolean[] emptySections = new boolean[sections.length];
        boolean poi = false;
        boolean[] sectionsWithPoi = chunk.poiPositions() == null ? new boolean[sections.length] : null;
        boolean blockEntities = false;
        boolean missingTickingBlocks = false;
        boolean cow = config.copyOnWriteSections();
        boolean roLight = config.readOnlySharedLight();
        for (int i = 0; i < sections.length; i++) {
            TntSection section = chunk.sections()[i];
            sections[i] = section.createLevelSection(level, pos, level.getMinSectionY() + i, tickingBlocks, copy, cow);
            emptySections[i] = sections[i].hasOnlyAir();
            if (sectionsWithPoi != null) {
                sectionsWithPoi[i] = section.counts() == null || section.counts().poi();
                poi |= sectionsWithPoi[i];
            }
            blockEntities |= section.counts() == null || section.counts().blockEntities();
            missingTickingBlocks |= !tickingBlocks && section.counts() != null && section.counts().ticking() > 0;
        }
        boolean offThreadTicks = !FoliaUtil.isFolia();
        ChunkAccess.PackedTicks packedTicks = chunk.ticks();
        LevelChunkTicks<Block> blockTicks = new LevelChunkTicks<>();
        LevelChunkTicks<Fluid> fluidTicks = new LevelChunkTicks<>();
        if (offThreadTicks && packedTicks != null) {
            long gameTime = level.getGameTime();
            unpackTicksOffThread(packedTicks.blocks(), blockTicks, gameTime);
            unpackTicksOffThread(packedTicks.fluids(), fluidTicks, gameTime);
        }
        NoUnloadLevelChunk levelChunk = new NoUnloadLevelChunk(level, pos, UpgradeData.EMPTY, blockTicks, fluidTicks, 0L, sections, null, null);
        levelChunk.setMissingTickingBlocks(missingTickingBlocks);

        boolean light = chunk.blockLight() != null && chunk.skyLight() != null;
        if (light) {
            levelChunk.starlight$setBlockEmptinessMap(emptySections);
            levelChunk.starlight$setSkyEmptinessMap(emptySections.clone());
            setNibbles(levelChunk.starlight$getBlockNibbles(), chunk.blockLight(), copy, roLight);
            setNibbles(levelChunk.starlight$getSkyNibbles(), chunk.skyLight(), copy, roLight);
        }

        for (BlockEntityData data : chunk.blockEntities()) {
            BlockPos blockPos = new BlockPos(chunk.x() * 16 + data.x(), data.y(), chunk.z() * 16 + data.z());
            BlockEntity blockEntity = BlockEntities.create(data, blockPos, levelChunk.getBlockState(blockPos));
            if (blockEntity != null) addBlockEntity(levelChunk, blockEntity);
        }
        if (chunk.defaultBePositions() != null) {
            addDefaultBlockEntitiesFromPositions(levelChunk, chunk.defaultBePositions());
        } else if (blockEntities) {
            addDefaultBlockEntities(levelChunk, chunk.sections());
        }

        HeightmapUtil.apply(levelChunk, chunk.heightmaps(), chunk.unpackedHeightmaps());
        if (chunk.structures() != null) {
            StructureUtil.apply(level, levelChunk, chunk.structures());
        }
        PoiChunk poiChunk;
        if (chunk.poiPositions() != null) {
            poiChunk = PoiUtil.buildPoiChunkFromPositions(level, levelChunk, chunk.poiPositions());
        } else {
            poiChunk = poi ? PoiUtil.buildPoiChunk(level, levelChunk, sectionsWithPoi) : PoiChunk.empty(level, chunk.x(), chunk.z());
        }

        List<PreparedEntity> entities = chunk.entities().isEmpty() ? List.of() : new ArrayList<>(chunk.entities().size());
        for (TntEntity entity : chunk.entities()) {
            CompoundTag data = copy ? entity.data().copy() : entity.data();
            Location location = entity.getLocation(level.getWorld(), chunk.x(), chunk.z());
            TntEntity.prepareData(location, data);
            entities.add(new PreparedEntity(entity, data));
        }
        CompoundTag persistentData = chunk.persistentData();
        if (persistentData != null) {
            levelChunk.persistentDataContainer.putAll(copy ? persistentData.copy() : persistentData);
            levelChunk.persistentDataContainer.dirty(false);
        }
        // Pre-initialize chunk state and ChunkCompletion[12] off-thread so main-thread insertion allocates nothing
        levelChunk.setLightCorrect(light);
        levelChunk.tryMarkSaved();
        levelChunk.needsDecoration = false;
        levelChunk.mustNotSave = true;
        levelChunk.setFullStatus(ChunkUtils.ENTITY_TICKING_SUPPLIER);
        if (offThreadTicks) {
            levelChunk.setLoadedTicksHash(ChunkConverter.scheduledTicksHash(levelChunk));
        }
        levelChunk.setTntDirty(false);
        NewChunkHolder.ChunkCompletion[] completions = ChunkUtils.buildCompletions(levelChunk);
        return new PreparedChunk(levelChunk, poiChunk, light, entities, offThreadTicks ? null : packedTicks,
                worldAccess.prepareChunkData(level.getWorld(), chunk.x(), chunk.z(), chunk.userData()), null, completions);
    }

    private static <T> void unpackTicksOffThread(List<SavedTick<T>> saved, LevelChunkTicks<T> container, long gameTime) {
        if (saved.isEmpty()) return;
        long subTickOrder = -saved.size();
        for (SavedTick<T> tick : saved) {
            container.schedule(tick.unpack(gameTime, subTickOrder++));
        }
    }

    /** A chunk of air for around the world, so nothing is generated there */
    static PreparedChunk createEmpty(ServerLevel level, ChunkPos pos) {
        LevelChunkSection[] sections = new LevelChunkSection[level.getSectionsCount()];
        for (int i = 0; i < sections.length; i++) sections[i] = Sections.empty(level).createLevelSection(level, pos, level.getMinSectionY() + i, false, false);
        NoUnloadLevelChunk chunk = new NoUnloadLevelChunk(level, pos, UpgradeData.EMPTY, new LevelChunkTicks<>(), new LevelChunkTicks<>(), 0L, sections, null, null);
        boolean[] emptySections = new boolean[chunk.getSectionsCount()];
        Arrays.fill(emptySections, true);
        chunk.starlight$setBlockEmptinessMap(emptySections);
        chunk.starlight$setSkyEmptinessMap(emptySections.clone());
        HeightmapUtil.ensurePrimed(chunk);
        chunk.setLightCorrect(true);
        chunk.tryMarkSaved();
        chunk.needsDecoration = false;
        chunk.mustNotSave = true;
        chunk.setFullStatus(ChunkUtils.ENTITY_TICKING_SUPPLIER);
        chunk.setTntDirty(false);
        NewChunkHolder.ChunkCompletion[] completions = ChunkUtils.buildCompletions(chunk);
        return new PreparedChunk(chunk, PoiChunk.empty(level, chunk.locX, chunk.locZ), true, List.of(), null, null, null, completions);
    }

    /** A new chunk already has arrays for no light at all in every section */
    private static void setNibbles(SWMRNibbleArray[] nibbles, byte @Nullable [][] light, boolean copy, boolean readOnlySharedLight) {
        if (light.length != nibbles.length) throw new CorruptWorldException("Light for " + light.length + " instead of " + nibbles.length + " sections");
        LightUtil.applyToNibbles(nibbles, light, copy, readOnlySharedLight);
    }

    private static void addBlockEntity(LevelChunk chunk, BlockEntity blockEntity) {
        blockEntity.setLevel(chunk.getLevel());
        chunk.addAndRegisterBlockEntity(blockEntity);
    }

    /** Directly creates default block entities from sparse positions stored in TNT */
    private static void addDefaultBlockEntitiesFromPositions(NoUnloadLevelChunk chunk, int[] positions) {
        if (positions.length == 0) return;
        boolean hasStored = !chunk.getBlockEntities().isEmpty();
        int baseX = chunk.locX << 4;
        int baseZ = chunk.locZ << 4;
        int minY = chunk.getMinSectionY() << 4;
        LevelChunkSection[] sections = chunk.getSections();
        for (int encoded : positions) {
            int relY = encoded >>> 8;
            int s = relY >>> 4;
            if (s < 0 || s >= sections.length) continue;
            int lx = encoded & 15;
            int lz = (encoded >>> 4) & 15;
            int ly = relY & 15;
            BlockState state = sections[s].getBlockState(lx, ly, lz);
            if (!state.hasBlockEntity()) continue;
            BlockPos pos = new BlockPos(baseX + lx, minY + relY, baseZ + lz);
            if (hasStored && chunk.getBlockEntities().containsKey(pos)) continue;
            BlockEntity blockEntity = BlockEntities.createDefault(pos, state);
            if (blockEntity != null) addBlockEntity(chunk, blockEntity);
        }
    }

    /** Block entities are only saved if there is something in them */
    private static void addDefaultBlockEntities(NoUnloadLevelChunk chunk, TntSection[] sections) {
        boolean hasStored = !chunk.getBlockEntities().isEmpty();
        int[] indices = PaletteUtil.sectionScratch();
        for (int i = 0; i < sections.length; i++) {
            TntSection section = sections[i];
            if (section.counts() != null ? !section.counts().blockEntities() : !section.mayHaveBlock(BlockState::hasBlockEntity)) continue;
            section.blocks().storage().unpack(indices);
            Palette<BlockState> palette = section.blocks().palette();
            // For a global palette these are all block states, so only look them up when they appear
            BlockState[] withBlockEntity = palette instanceof GlobalPalette ? null : new BlockState[palette.getSize()];
            if (withBlockEntity != null) {
                for (int id = 0; id < withBlockEntity.length; id++) {
                    BlockState state = palette.valueFor(id);
                    if (state.hasBlockEntity()) withBlockEntity[id] = state;
                }
            }
            for (int index = 0; index < indices.length; index++) {
                BlockState state = withBlockEntity != null ? withBlockEntity[indices[index]] : palette.valueFor(indices[index]);
                if (state == null || withBlockEntity == null && !state.hasBlockEntity()) continue;
                BlockPos pos = new BlockPos(chunk.locX * 16 + (index & 15), (chunk.getMinSectionY() + i) * 16 + (index >> 8), chunk.locZ * 16 + (index >> 4 & 15));
                if (hasStored && chunk.getBlockEntities().containsKey(pos)) continue;
                BlockEntity blockEntity = BlockEntities.createDefault(pos, state);
                if (blockEntity != null) addBlockEntity(chunk, blockEntity);
            }
        }
    }

    void scheduleTicks(ServerLevel level) {
        if (ticks == null) return;
        scheduleTicks(level, ticks.blocks(), chunk.getBlockTicks());
        scheduleTicks(level, ticks.fluids(), chunk.getFluidTicks());
    }

    private static <T> void scheduleTicks(ServerLevel level, List<SavedTick<T>> ticks, TickContainerAccess<T> container) {
        for (SavedTick<T> tick : ticks) container.schedule(createTick(level, tick));
    }

    @SuppressWarnings("unchecked")
    private static <T> net.minecraft.world.ticks.ScheduledTick<T> createTick(ServerLevel level, SavedTick<T> tick) {
        if (tick.type() instanceof Block block) {
            return (net.minecraft.world.ticks.ScheduledTick<T>) level.createTick(tick.pos(), block, tick.delay(), tick.priority());
        }
        return (net.minecraft.world.ticks.ScheduledTick<T>) level.createTick(tick.pos(), (Fluid) tick.type(), tick.delay(), tick.priority());
    }
}
