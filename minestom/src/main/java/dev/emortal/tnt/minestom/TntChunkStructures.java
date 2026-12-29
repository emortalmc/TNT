package dev.emortal.tnt.minestom;

import net.kyori.adventure.nbt.CompoundBinaryTag;

import java.util.Map;

/** Survival chunk structures (starts & references) preserved losslessly across Paper and Minestom. */
public record TntChunkStructures(Map<String, CompoundBinaryTag> starts, Map<String, long[]> references) {
    public boolean isEmpty() {
        return starts.isEmpty() && references.isEmpty();
    }
}
