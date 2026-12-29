package dev.emortal.tnt.core.world;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.levelgen.blending.BlendingData;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.ticks.LevelChunkTicks;
import org.jspecify.annotations.Nullable;

public class NoUnloadLevelChunk extends LevelChunk {

    /**
     * Whether the load events were fired and the unload events were not fired since, only accessed on the chunk's thread
     */
    private boolean loadEventsFired;

    /** Only accessed on the chunk's thread after it was inserted */
    private boolean missingTickingBlocks;

    /**
     * Tracks whether this chunk was modified since it was loaded or last saved, so incremental saves can copy
     * untouched chunk groups verbatim.
     */
    private volatile boolean tntDirty;
    /** Snapshot hash of persistent entities at load/save time so untouched groups with stationary mobs stay clean */
    private int loadedEntityHash;
    /** Snapshot hash of scheduled block/fluid ticks + moving pistons at load/save time */
    private int loadedTicksHash;

    public NoUnloadLevelChunk(Level level, ChunkPos pos) {
        super(level, pos);
    }

    public NoUnloadLevelChunk(Level level, ChunkPos pos, UpgradeData data, LevelChunkTicks<Block> blockTicks, LevelChunkTicks<Fluid> fluidTicks, long inhabitedTime, LevelChunkSection @Nullable [] sections, @Nullable PostLoadProcessor postLoad, @Nullable BlendingData blendingData) {
        super(level, pos, data, blockTicks, fluidTicks, inhabitedTime, sections, postLoad, blendingData);
    }

    public NoUnloadLevelChunk(ServerLevel level, ProtoChunk chunk, @Nullable PostLoadProcessor postLoad) {
        super(level, chunk, postLoad);
    }

    public boolean isTntDirty() {
        return tntDirty || this.persistentDataContainer.dirty();
    }

    public void setTntDirty(boolean dirty) {
        this.tntDirty = dirty;
    }

    public int loadedEntityHash() {
        return loadedEntityHash;
    }

    public void setLoadedEntityHash(int hash) {
        this.loadedEntityHash = hash;
    }

    public int loadedTicksHash() {
        return loadedTicksHash;
    }

    public void setLoadedTicksHash(int hash) {
        this.loadedTicksHash = hash;
    }

    @Override
    public @Nullable BlockState setBlockState(BlockPos pos, BlockState state, int flags) {
        BlockState prev = super.setBlockState(pos, state, flags);
        if (prev != null) this.tntDirty = true;
        return prev;
    }

    @Override
    public void setBlockEntity(BlockEntity blockEntity) {
        super.setBlockEntity(blockEntity);
        this.tntDirty = true;
    }

    @Override
    public void removeBlockEntity(BlockPos pos) {
        super.removeBlockEntity(pos);
        this.tntDirty = true;
    }

    @Override
    public void markUnsaved() {
        super.markUnsaved();
        this.tntDirty = true;
    }

    /**
     * Fires ChunkLoadEvent and EntitiesLoadEvent like for any other chunk, called by the chunk system when the chunk
     * becomes accessible
     */
    @Override
    public void loadCallback() {
        if (this.loadEventsFired) return;
        this.loadEventsFired = true;
        super.loadCallback();
    }

    /**
     * Fires EntitiesUnloadEvent and ChunkUnloadEvent like for any other chunk. The chunk is never saved by the chunk
     * system, whatever the event's save flag is
     */
    @Override
    public void unloadCallback() {
        if (!this.loadEventsFired) return;
        this.loadEventsFired = false;
        boolean mustNotSave = this.mustNotSave;
        super.unloadCallback();
        this.mustNotSave |= mustNotSave;
    }

    /** Whether there are block entities that are only created once something needs them */
    boolean hasPendingBlockEntities() {
        return !this.pendingBlockEntities.isEmpty();
    }

    public void setMissingTickingBlocks(boolean missingTickingBlocks) {
        this.missingTickingBlocks = missingTickingBlocks;
    }

    /**
     * Paper keeps the position of every randomly ticking block in a section, which takes up to 40 kB for one full of
     * water. Most worlds never use them as random ticks are off, so they are only collected once the chunk needs them
     */
    public void ensureTickingBlocks() {
        if (!this.missingTickingBlocks) return;
        this.missingTickingBlocks = false;
        for (LevelChunkSection section : this.getSections()) {
            if (section.isRandomlyTickingBlocks()) section.recalcBlockCounts();
        }
    }
}
