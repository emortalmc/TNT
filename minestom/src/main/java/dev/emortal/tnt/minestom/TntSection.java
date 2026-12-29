package dev.emortal.tnt.minestom;

import net.minestom.server.instance.Section;
import net.minestom.server.instance.block.Block;
import net.minestom.server.instance.palette.Palette;
import org.jetbrains.annotations.Nullable;

/**
 * Decoded section data in Minestom-native packed format. Immutable once constructed so a decoded {@link TntWorld}
 * can be safely cloned across multiple Minestom instances in parallel.
 */
public final class TntSection {
    private static final int AIR_STATE_ID = Block.AIR.stateId();

    private final int singleBlockStateId;
    private final int @Nullable [] blockPalette;
    private final long @Nullable [] blockData;
    private final int blockBits;
    private final int blockNonAirCount;

    private final int singleBiomeId;
    private final int @Nullable [] biomePalette;
    private final long @Nullable [] biomeData;
    private final int biomeBits;
    private final int biomeDimension;

    public TntSection(int singleBlockStateId, int @Nullable [] blockPalette, long @Nullable [] blockData,
                      int blockBits, int blockNonAirCount,
                      int singleBiomeId, int @Nullable [] biomePalette, long @Nullable [] biomeData,
                      int biomeBits, int biomeDimension) {
        this.singleBlockStateId = singleBlockStateId;
        this.blockPalette = blockPalette;
        this.blockData = blockData;
        this.blockBits = blockBits;
        this.blockNonAirCount = blockNonAirCount;
        this.singleBiomeId = singleBiomeId;
        this.biomePalette = biomePalette;
        this.biomeData = biomeData;
        this.biomeBits = biomeBits;
        this.biomeDimension = biomeDimension;
    }

    public static TntSection single(int blockStateId, int biomeId, int biomeDimension) {
        int nonAir = blockStateId == AIR_STATE_ID ? 0 : 4096;
        return new TntSection(blockStateId, null, null, 0, nonAir, biomeId, null, null, 0, biomeDimension);
    }

    public boolean onlyAir() {
        return blockNonAirCount == 0;
    }

    public boolean isSingleBlock() {
        return blockPalette == null;
    }

    public int singleBlockStateId() {
        return singleBlockStateId;
    }

    public int @Nullable [] blockPalette() {
        return blockPalette;
    }

    public long @Nullable [] blockData() {
        return blockData;
    }

    public int blockBits() {
        return blockBits;
    }

    public int blockNonAirCount() {
        return blockNonAirCount;
    }

    public boolean isSingleBiome() {
        return biomePalette == null;
    }

    public int singleBiomeId() {
        return singleBiomeId;
    }

    public int @Nullable [] biomePalette() {
        return biomePalette;
    }

    public long @Nullable [] biomeData() {
        return biomeData;
    }

    public int biomeBits() {
        return biomeBits;
    }

    public int biomeDimension() {
        return biomeDimension;
    }

    /**
     * Loads this section's block and biome palettes directly into a Minestom {@link Section}.
     *
     * @param copyArrays if true, copies packed arrays so this {@link TntSection} remains immutable for reuse/cloning
     */
    public void applyTo(Section target, boolean copyArrays) {
        Palette blocks = target.blockPalette();
        if (blockPalette == null) {
            if (singleBlockStateId != 0 || !blocks.isEmpty()) {
                blocks.fill(singleBlockStateId);
            }
        } else {
            PaletteOps.loadPalette(blocks, blockPalette, blockData, blockBits, blockNonAirCount, copyArrays);
        }

        Palette biomes = target.biomePalette();
        if (biomePalette == null) {
            biomes.fill(singleBiomeId);
        } else {
            PaletteOps.loadPalette(biomes, biomePalette, biomeData, biomeBits, -1, copyArrays);
        }
    }
}
