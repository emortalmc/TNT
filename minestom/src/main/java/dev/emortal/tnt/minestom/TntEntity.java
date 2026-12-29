package dev.emortal.tnt.minestom;

import net.kyori.adventure.nbt.CompoundBinaryTag;

/** Entity stored in a TNT chunk. {@code x} and {@code z} are relative to the chunk corner, {@code y} is world Y. */
public record TntEntity(double x, double y, double z, float yaw, float pitch, CompoundBinaryTag data) {
}
