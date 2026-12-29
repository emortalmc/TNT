package dev.emortal.tnt.core.world;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.chunk.ChunkAccess;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * @param sections from the bottom to the top of the world
 * @param blockLight null if the chunk was saved without light, otherwise one entry for every section and one below and
 *                   above the world. Entries are null, {@link dev.emortal.tnt.core.util.LightUtil#DARK},
 *                   {@link dev.emortal.tnt.core.util.LightUtil#FULL} or 2048 bytes
 * @param skyLight see blockLight
 * @param heightmaps by {@link dev.emortal.tnt.core.util.HeightmapUtil#toIndex}, in the layout the server uses
 * @param persistentData the chunk's persistent data container
 * @param userData written by {@link TntWorldAccess#saveChunkData}
 * @param unpackedHeightmaps optional unpacked heightmaps for direct Heightmap population on load
 * @param poiPositions optional sparse chunk-relative POI positions {@code (y - minY) << 8 | z << 4 | x}
 * @param defaultBePositions optional sparse chunk-relative default block-entity positions
 * @param structures optional vanilla structure starts and references (null when chunk has no structures)
 */
public record TntChunk(
        int x, int z,
        TntSection[] sections,
        byte @Nullable [] @Nullable [] blockLight,
        byte @Nullable [] @Nullable [] skyLight,
        long @Nullable [][] heightmaps,
        List<BlockEntityData> blockEntities,
        List<TntEntity> entities,
        ChunkAccess.@Nullable PackedTicks ticks,
        @Nullable CompoundTag persistentData,
        byte[] userData,
        short @Nullable [][] unpackedHeightmaps,
        int @Nullable [] poiPositions,
        int @Nullable [] defaultBePositions,
        @Nullable ChunkStructures structures
) {
    public TntChunk(
            int x, int z,
            TntSection[] sections,
            byte @Nullable [] @Nullable [] blockLight,
            byte @Nullable [] @Nullable [] skyLight,
            long @Nullable [][] heightmaps,
            List<BlockEntityData> blockEntities,
            List<TntEntity> entities,
            ChunkAccess.@Nullable PackedTicks ticks,
            @Nullable CompoundTag persistentData,
            byte[] userData
    ) {
        this(x, z, sections, blockLight, skyLight, heightmaps, blockEntities, entities, ticks, persistentData, userData, null, null, null, null);
    }

    /** Whether leaving the chunk out of the file would not lose anything but its light */
    public boolean isDefault() {
        if (ticks != null && !(ticks.blocks().isEmpty() && ticks.fluids().isEmpty())) return false;
        if (!blockEntities.isEmpty() || !entities.isEmpty() || persistentData != null || userData.length != 0) return false;
        if (structures != null && !structures.isEmpty()) return false;
        for (TntSection section : sections) {
            if (!section.isDefault()) return false;
        }
        return true;
    }

    public TntChunk withUserData(byte[] userData) {
        return new TntChunk(x, z, sections, blockLight, skyLight, heightmaps, blockEntities, entities, ticks, persistentData, userData, unpackedHeightmaps, poiPositions, defaultBePositions, structures);
    }
}
