package dev.emortal.tnt.minestom;

/** Scheduled block or fluid tick stored in a TNT chunk. */
public record TntTick(int x, int y, int z, String id, int delay, byte priority) {
}
