package dev.emortal.tnt.minestom;

import net.kyori.adventure.nbt.CompoundBinaryTag;
import org.jetbrains.annotations.Nullable;

/** Block entity stored in a TNT chunk. {@code x} and {@code z} are chunk-relative (0..15), {@code y} is world Y. */
public record TntBlockEntity(int x, int y, int z, String id, @Nullable CompoundBinaryTag data) {
}
