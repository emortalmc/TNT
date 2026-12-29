package dev.emortal.tnt.core.world;

/**
 * What Paper wants to know about the blocks of a section, known from reading it so that they don't have to be counted
 * again
 *
 * @param blockEntities whether any block has a block entity
 * @param poi whether any block is a point of interest for villagers and the like
 */
public record BlockCounts(int nonAir, int fluid, int ticking, int tickingFluid, int specialColliding, boolean blockEntities, boolean poi) {
}
