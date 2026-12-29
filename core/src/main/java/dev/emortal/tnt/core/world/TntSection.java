package dev.emortal.tnt.core.world;

import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.Nullable;

import java.util.function.Predicate;

/**
 * The blocks and biomes of a 16x16x16 section, in the layout the server uses. Considered immutable.
 *
 * @param onlyAir whether every block is some kind of air
 * @param counts null if they were not counted
 */
@ApiStatus.Internal
public record TntSection(PalettedContainer.Data<BlockState> blocks, PalettedContainer.Data<Holder<Biome>> biomes,
                         boolean onlyAir, @Nullable BlockCounts counts) {

    public BlockState block(int index) {
        return blocks.palette().valueFor(blocks.storage().get(index));
    }

    /** False if no block matches, but may be true for a block that is only left over in the palette */
    public boolean mayHaveBlock(Predicate<BlockState> predicate) {
        return blocks.palette().maybeHas(predicate);
    }

    /** Whether leaving the section out would not lose anything, sections nothing was saved for are air and plains */
    public boolean isDefault() {
        // Cave air and void air are only air as well
        if (!onlyAir || mayHaveBlock(state -> state.isAir() && state != Blocks.AIR.defaultBlockState())) return false;
        Palette<Holder<Biome>> palette = biomes.palette();
        return palette.getSize() == 1 && palette.valueFor(0).is(Biomes.PLAINS);
    }

    /**
     * @param level the level the section will be in, for its anti-xray presets
     * @param tickingBlocks whether to collect the positions of randomly ticking blocks now, otherwise
     *                      {@link NoUnloadLevelChunk#ensureTickingBlocks()} has to do it before they are used
     * @param copy whether the data is used again and must not change with the level
     */
    public LevelChunkSection createLevelSection(Level level, net.minecraft.world.level.ChunkPos chunkPos, int sectionY, boolean tickingBlocks, boolean copy) {
        return createLevelSection(level, chunkPos, sectionY, tickingBlocks, copy, true);
    }

    public LevelChunkSection createLevelSection(Level level, net.minecraft.world.level.ChunkPos chunkPos, int sectionY, boolean tickingBlocks, boolean copy, boolean copyOnWrite) {
        var controller = level.chunkPacketBlockController;
        BlockState[] presets = controller == null ? null : controller.getPresetBlockStates(level, chunkPos, sectionY);
        if (copy && copyOnWrite && presets == null) {
            return Sections.createCowLevelSection(level, blocks, biomes, counts, tickingBlocks);
        }
        return Sections.createLevelSection(level, copy ? Sections.copy(blocks) : blocks, copy ? Sections.copy(biomes) : biomes, counts, presets, tickingBlocks);
    }

    /** The section with every block that doesn't match replaced with air */
    public TntSection filter(BlockSelector selector, int chunkX, int chunkZ, int sectionY) {
        if (selector == BlockSelector.ALL || onlyAir) return this;
        PalettedContainer<BlockState> filtered = Sections.airContainer();
        boolean onlyAir = true;
        for (int i = 0; i < 16 * 16 * 16; i++) {
            if (!selector.test(i, chunkX, chunkZ, sectionY)) continue;
            BlockState state = block(i);
            if (!state.isAir()) onlyAir = false;
            filtered.set(i & 15, i >> 8, i >> 4 & 15, state);
        }
        return new TntSection(filtered.data, biomes, onlyAir, null);
    }
}
