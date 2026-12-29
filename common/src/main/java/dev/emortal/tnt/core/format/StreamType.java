package dev.emortal.tnt.core.format;

/**
 * The streams a chunk group is split into, in the order they are stored. Values of one kind compress better next to
 * each other than interleaved with everything else in the chunk.
 */
public enum StreamType {
    CHUNKS,
    SECTIONS,
    BLOCK_PALETTES,
    BLOCK_RUN_VALUES,
    BLOCK_RUN_LENGTHS,
    BIOME_PALETTES,
    BIOME_RUN_VALUES,
    BIOME_RUN_LENGTHS,
    HEIGHTMAPS,
    OBJECTS,
    NBT_SHAPES,
    NBT_STRINGS,
    NBT_LENGTHS,
    NBT_BYTES,
    NBT_SHORTS,
    NBT_INTS,
    NBT_LONGS,
    NBT_FLOATS,
    NBT_DOUBLES,
    NBT_ARRAYS,
    USER_DATA,
    // Copied in bulk while reading, everything before is read value by value
    BLOCK_DATA,
    BIOME_DATA,
    BLOCK_LIGHT,
    SKY_LIGHT,
    // Sparse POIs, default BE positions, Y-layer flags, dedup refs, constant light values, fastLayout counts
    SECTION_META;

    public static final StreamType[] VALUES = values();
    public static final int COUNT = VALUES.length;
    public static final int FIRST_BULK = BLOCK_DATA.ordinal();
    public static final int LAST_BULK = SKY_LIGHT.ordinal();

    public static boolean isBulk(int ordinal) {
        return ordinal >= FIRST_BULK && ordinal <= LAST_BULK;
    }
}
