package dev.emortal.tnt.core.world;

import net.minecraft.nbt.CompoundTag;
import org.jetbrains.annotations.Nullable;

/**
 * A block entity that isn't just the default one of its block
 *
 * @param x relative to the chunk
 * @param y in the world
 * @param z relative to the chunk
 * @param data everything but the id and position, null if it has none
 */
public record BlockEntityData(int x, int y, int z, String id, @Nullable CompoundTag data) {
}
