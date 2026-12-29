package dev.emortal.tnt.core.format;

public final class TntConstants {
    /** "BOOM" */
    public static final int MAGIC = 0x424F4F4D;
    /** "TNTR" (regional world metadata header) */
    public static final int REGION_META_MAGIC = 0x544E5452;
    public static final byte VERSION = 2;

    // Header flags byte: bits 0..2 = compression, bit 4 = footerTables, bit 5 = sectionYOrder,
    // bit 6 = hasSeed (8-byte LE long in tables), bit 7 = hasSidecar (survival SavedData blob in tables)
    public static final int COMPRESSION_MASK = 0x07;
    public static final int FLAG_FOOTER_TABLES = 1 << 4;
    public static final int FLAG_SECTION_Y_ORDER = 1 << 5;
    public static final int FLAG_HAS_SEED = 1 << 6;
    public static final int FLAG_HAS_SIDECAR = 1 << 7;
    public static final int KNOWN_HEADER_FLAGS = COMPRESSION_MASK | FLAG_FOOTER_TABLES
            | FLAG_SECTION_Y_ORDER | FLAG_HAS_SEED | FLAG_HAS_SIDECAR;
    public static final int FOOTER_TRAILER_SIZE = 16;

    public static final CompressionType DEFAULT_COMPRESSION = CompressionType.ZSTD;
    public static final int DEFAULT_COMPRESSION_LEVEL = 7;

    /** Chunks per independently compressed group. Bigger groups compress slightly better, smaller ones load in parallel sooner */
    public static final int GROUP_CHUNKS = 64;
    /** Smaller 4x4 groups used when saving/optimising for lazy on-demand chunk loading */
    public static final int LAZY_GROUP_CHUNKS = 16;

    /** Of the tables or a chunk group, uncompressed. Far more than anything real, but a tiny file could claim to be huge */
    public static final int MAX_FRAME_SIZE = 256 << 20;

    public static final int SECTION_BLOCKS = 16 * 16 * 16;
    public static final int LIGHT_LENGTH = 2048;
    public static final int HEIGHTMAP_SIZE = 16 * 16;
    public static final int HEIGHTMAP_TYPES = 6;

    // Block and biome data of a section (3 bits, 0..7)
    public static final int DATA_DEFAULT = 0; // air, or for biomes the same single biome as the section before
    public static final int DATA_SINGLE = 1;
    public static final int DATA_PACKED = 2;
    public static final int DATA_RUNS = 3;
    // Block-only modes
    public static final int BLOCK_Y_LAYERED = 4;
    public static final int DATA_REF = 6;
    // Biome-only modes
    public static final int BIOME_2D_PACKED = 4;
    public static final int BIOME_2D_RUNS = 5;

    // Light data of a section (3 bits, 0..7)
    public static final int LIGHT_MISSING = 0;
    public static final int LIGHT_DARK = 1;
    public static final int LIGHT_FULL = 2;
    public static final int LIGHT_PRESENT = 3;
    public static final int LIGHT_CONSTANT = 4; // constant nibble 1..14
    public static final int LIGHT_REF = 5;      // back-reference to identical earlier light section in group
    public static final int LIGHT_LAYERED = 6;  // per-Y-layer skip (all-0/all-15/same-as-adj/SWAR-predicted present)

    // Chunk flags
    public static final int CHUNK_LIGHT = 1;
    public static final int CHUNK_BLOCK_ENTITIES = 1 << 1;
    public static final int CHUNK_ENTITIES = 1 << 2;
    public static final int CHUNK_TICKS = 1 << 3;
    public static final int CHUNK_PERSISTENT_DATA = 1 << 4;
    public static final int CHUNK_USER_DATA = 1 << 5;
    public static final int CHUNK_SPARSE_POI = 1 << 6;
    public static final int CHUNK_SPARSE_DEFAULT_BE = 1 << 7;
    public static final int CHUNK_FLAGS_KNOWN = (1 << 8) - 1;

    // Group flags (first byte of SECTION_META)
    public static final int GROUP_FLAG_PAETH_HEIGHTMAP = 1;
    public static final int GROUP_FLAG_HAS_STRUCTURES = 1 << 1;
    public static final int GROUP_FLAG_HM_V2 = 1 << 3;
    public static final int GROUP_FLAGS_KNOWN = GROUP_FLAG_PAETH_HEIGHTMAP | GROUP_FLAG_HAS_STRUCTURES
            | GROUP_FLAG_HM_V2;

    // Table feature flags packed into upper bits of biomeBits byte (bits 0..3 = biomeBits, bits 4..7 = table flags)
    public static final int TABLE_FLAG_NUMERIC_BLOCKS = 1 << 4;
    public static final int TABLE_FLAG_COMPACT_GROUPS = 1 << 5;

    private TntConstants() {
    }
}
