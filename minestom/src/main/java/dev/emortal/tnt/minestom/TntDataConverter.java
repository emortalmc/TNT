package dev.emortal.tnt.minestom;

import net.kyori.adventure.nbt.CompoundBinaryTag;
import net.minestom.server.MinecraftServer;

/** Upgrades data from older Minecraft versions when reading TNT worlds. */
public interface TntDataConverter {
    TntDataConverter DEFAULT = new TntDataConverter() {};

    static int currentDataVersion() {
        return MinecraftServer.DATA_VERSION;
    }

    default String convertBlockState(String state, int fromVersion, int toVersion) {
        return state;
    }

    default String convertBiome(String biome, int fromVersion, int toVersion) {
        return biome;
    }

    default String convertBlock(String block, int fromVersion, int toVersion) {
        return block;
    }

    default TntBlockEntity convertBlockEntity(TntBlockEntity blockEntity, int fromVersion, int toVersion) {
        return blockEntity;
    }

    default CompoundBinaryTag convertEntity(CompoundBinaryTag entity, int fromVersion, int toVersion) {
        return entity;
    }
}
