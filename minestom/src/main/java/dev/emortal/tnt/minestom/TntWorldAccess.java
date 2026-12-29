package dev.emortal.tnt.minestom;

import net.minestom.server.MinecraftServer;
import net.minestom.server.instance.Chunk;
import net.minestom.server.instance.Instance;
import net.minestom.server.registry.DynamicRegistry;
import net.minestom.server.registry.RegistryKey;
import net.minestom.server.world.biome.Biome;

/**
 * Callback interface for loading and saving custom world-level and per-chunk user data alongside TNT worlds,
 * as well as customizing biome registry resolution.
 */
public interface TntWorldAccess {
    TntWorldAccess DEFAULT = new TntWorldAccess() {};

    byte[] EMPTY = new byte[0];

    /** Called when an instance is loaded with non-empty world user data */
    default void loadWorldData(Instance instance, byte[] userData) {
    }

    /** Called when saving an instance to produce world-level user data */
    default byte[] saveWorldData(Instance instance) {
        return EMPTY;
    }

    /** Called when a chunk is loaded with non-empty per-chunk user data */
    default void loadChunkData(Chunk chunk, byte[] userData) {
    }

    /** Called when saving a chunk to produce per-chunk user data */
    default byte[] saveChunkData(Chunk chunk) {
        return EMPTY;
    }

    /** Resolves a biome string name (e.g. {@code minecraft:plains}) to a Minestom biome registry ID */
    default int getBiomeId(String name) {
        DynamicRegistry<Biome> registry = MinecraftServer.getBiomeRegistry();
        int id = registry.getId(RegistryKey.of(name));
        if (id >= 0) return id;
        int plains = registry.getId(Biome.PLAINS);
        return Math.max(plains, 0);
    }

    /** Resolves a Minestom biome registry ID to its string name */
    default String getBiomeName(int id) {
        DynamicRegistry<Biome> registry = MinecraftServer.getBiomeRegistry();
        RegistryKey<Biome> key = registry.getKey(id);
        return key != null ? key.name() : Biome.PLAINS.name();
    }
}
