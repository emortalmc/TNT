package dev.emortal.tnt.core.world;

import net.minecraft.nbt.CompoundTag;

import java.util.Map;

/**
 * Vanilla chunk structure data ({@code StructureStart}s and {@code References}), keyed by canonical structure
 * identifier string (e.g. {@code "minecraft:fortress"}). Null on chunks without structures.
 */
public record ChunkStructures(Map<String, CompoundTag> starts, Map<String, long[]> references) {
    public boolean isEmpty() {
        return starts.isEmpty() && references.isEmpty();
    }
}
