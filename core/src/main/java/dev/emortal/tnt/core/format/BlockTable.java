package dev.emortal.tnt.core.format;

import ca.spottedleaf.moonrise.patches.collisions.CollisionUtil;
import dev.emortal.tnt.core.world.BlockCounts;
import dev.emortal.tnt.core.world.Sections;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.material.FluidState;

import java.util.concurrent.atomic.AtomicReferenceArray;

/** The block states of a world, with what has to be counted for each */
final class BlockTable {
    private static final int NON_AIR = 1;
    private static final int FLUID = 1 << 1;
    private static final int TICKING = 1 << 2;
    private static final int TICKING_FLUID = 1 << 3;
    private static final int SPECIAL_COLLIDING = 1 << 4;
    private static final int BLOCK_ENTITY = 1 << 5;
    private static final int POI = 1 << 6;

    final BlockState[] states;
    private final byte[] flags;
    /** Most sections are a single block, so they share it. It doesn't matter if two threads create the same one */
    private final AtomicReferenceArray<Single> singles;

    record Single(PalettedContainer.Data<BlockState> blocks, BlockCounts counts) {
    }

    BlockTable(BlockState[] states) {
        this.states = states;
        this.flags = new byte[states.length];
        this.singles = new AtomicReferenceArray<>(states.length);
        for (int i = 0; i < states.length; i++) flags[i] = (byte) flags(states[i]);
    }

    /** Has to match LevelChunkSection#recalcBlockCounts */
    static int flags(BlockState state) {
        if (state.isAir()) return 0;
        int flags = NON_AIR;
        FluidState fluid = state.getFluidState();
        if (!fluid.isEmpty()) {
            flags |= FLUID;
            if (fluid.isRandomlyTicking()) flags |= TICKING_FLUID;
        }
        if (state.isRandomlyTicking()) flags |= TICKING;
        if (CollisionUtil.isSpecialCollidingBlock(state)) flags |= SPECIAL_COLLIDING;
        if (state.hasBlockEntity()) flags |= BLOCK_ENTITY;
        if (PoiTypes.hasPoi(state)) flags |= POI;
        return flags;
    }

    boolean isPoi(int id) {
        return (flags[id] & POI) != 0;
    }

    boolean isBlockEntity(int id) {
        return (flags[id] & BLOCK_ENTITY) != 0;
    }

    Single single(int id) {
        Single single = singles.get(id);
        if (single == null) {
            single = new Single(Sections.singleBlock(states[id]), count(new int[]{id}, new int[]{TntConstants.SECTION_BLOCKS}, 1));
            singles.set(id, single);
        }
        return single;
    }

    /** @param counts how often each of the ids occurs in the section */
    BlockCounts count(int[] ids, int[] counts, int size) {
        int nonAir = 0, fluid = 0, ticking = 0, tickingFluid = 0, specialColliding = 0, all = 0;
        for (int i = 0; i < size; i++) {
            int amount = counts[i];
            if (amount == 0) continue;
            int flags = this.flags[ids[i]];
            all |= flags;
            if ((flags & NON_AIR) != 0) nonAir += amount;
            if ((flags & FLUID) != 0) fluid += amount;
            if ((flags & TICKING) != 0) ticking += amount;
            if ((flags & TICKING_FLUID) != 0) tickingFluid += amount;
            if ((flags & SPECIAL_COLLIDING) != 0) specialColliding += amount;
        }
        return new BlockCounts(nonAir, fluid, ticking, tickingFluid, specialColliding, (all & BLOCK_ENTITY) != 0, (all & POI) != 0);
    }
}
