package dev.emortal.tnt.core.world;

import net.minecraft.world.level.chunk.ChunkAccess;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

/**
 * Saves and loads custom data with every chunk. Entities, persistent data containers and scheduled ticks are part of
 * the format and don't need it.
 */
public interface TntWorldAccess {
    Plugin getPlugin();

    /**
     * Called off the tick thread, for expensive work such as parsing
     *
     * @param userData the data returned by {@link #saveChunkData}, empty if there was none
     * @return passed on to {@link #loadChunkData}
     */
    default @Nullable Object prepareChunkData(World world, int chunkX, int chunkZ, byte[] userData) {
        return userData;
    }

    /** Called on the chunk's tick thread once it is part of the world */
    default void loadChunkData(World world, ChunkAccess chunk, @Nullable Object preparedData) {
    }

    /**
     * Called on the chunk's tick thread for every chunk that is saved
     *
     * @param entities the entities that are saved with the chunk
     * @return the data to store, empty for nothing
     */
    default byte[] saveChunkData(ChunkAccess chunk, Entity[] entities) {
        return new byte[0];
    }
}
