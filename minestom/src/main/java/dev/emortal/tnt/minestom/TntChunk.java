package dev.emortal.tnt.minestom;

import net.kyori.adventure.nbt.CompoundBinaryTag;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/** Decoded chunk in a TNT world. */
public record TntChunk(
        int x,
        int z,
        TntSection[] sections,
        byte @Nullable [][] blockLight,
        byte @Nullable [][] skyLight,
        long @Nullable [][] heightmaps,
        List<TntBlockEntity> blockEntities,
        List<TntEntity> entities,
        List<TntTick> blockTicks,
        List<TntTick> fluidTicks,
        @Nullable CompoundBinaryTag persistentData,
        byte[] userData,
        @Nullable TntChunkStructures structures
) {
    /** Whether this chunk has nothing non-default to persist */
    public boolean isDefault(int plainsBiomeId) {
        if (!blockEntities.isEmpty() || !entities.isEmpty() || !blockTicks.isEmpty() || !fluidTicks.isEmpty()
                || persistentData != null || userData.length > 0
                || (structures != null && !structures.isEmpty())) {
            return false;
        }
        for (TntSection section : sections) {
            if (!section.onlyAir()) return false;
            if (!section.isSingleBiome() || section.singleBiomeId() != plainsBiomeId) return false;
        }
        return true;
    }
}
