package dev.emortal.tnt.core.util;

import dev.emortal.tnt.core.world.TntChunk;
import net.minecraft.util.BitStorage;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import org.jetbrains.annotations.Nullable;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.Set;
import java.util.function.Predicate;

public final class HeightmapUtil {
    public static final Set<Heightmap.Types> FULL_TYPES = ChunkStatus.FULL.heightmapsAfter();

    public static final int HEIGHTMAP_SIZE = 16 * 16;
    private static final Heightmap.Types[] FULL_TYPES_ARRAY = FULL_TYPES.toArray(Heightmap.Types[]::new);

    private static final @Nullable VarHandle HEIGHTMAP_DATA = findField("data", BitStorage.class);
    private static final @Nullable VarHandle HEIGHTMAP_RAW = findField("heightmapRaw", char[].class);
    private static final boolean CAN_DIRECT_APPLY = HEIGHTMAP_DATA != null && HEIGHTMAP_RAW != null;

    private HeightmapUtil() {
    }

    private static @Nullable VarHandle findField(String name, Class<?> type) {
        try {
            return MethodHandles.privateLookupIn(Heightmap.class, MethodHandles.lookup()).findVarHandle(Heightmap.class, name, type);
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    /** Position of a heightmap in {@link TntChunk#heightmaps()} */
    public static int toIndex(Heightmap.Types type) {
        return switch (type) {
            case MOTION_BLOCKING -> 0;
            case MOTION_BLOCKING_NO_LEAVES -> 1;
            case OCEAN_FLOOR -> 2;
            case OCEAN_FLOOR_WG -> 3;
            case WORLD_SURFACE -> 4;
            case WORLD_SURFACE_WG -> 5;
        };
    }

    /** Copies the heightmaps of a chunk, which is cheap enough to do on the tick thread */
    public static long @Nullable [][] snapshot(ChunkAccess chunk) {
        long[][] heightmaps = new long[Heightmap.Types.values().length][];
        for (Heightmap.Types type : FULL_TYPES_ARRAY) {
            if (chunk.hasPrimedHeightmap(type)) heightmaps[toIndex(type)] = chunk.getOrCreateHeightmapUnprimed(type).getRawData().clone();
        }
        return heightmaps;
    }

    /** Sets the heightmaps of a chunk, calculating the ones that are missing. The arrays are copied by the chunk */
    public static void apply(ChunkAccess chunk, long @Nullable [][] heightmaps) {
        apply(chunk, heightmaps, null);
    }

    /**
     * Sets heightmaps, using unpacked values when available to skip packing into an intermediate long[] and unpacking
     * back into Paper's {@code char[] heightmapRaw}.
     */
    public static void apply(ChunkAccess chunk, long @Nullable [][] heightmaps, short @Nullable [][] unpacked) {
        int bits = bitsPerEntry(chunk.getHeight());
        int length = PaletteUtil.packedLength(HEIGHTMAP_SIZE, bits);
        EnumSet<Heightmap.Types> missing = null;
        for (Heightmap.Types type : FULL_TYPES_ARRAY) {
            int idx = toIndex(type);
            short[] raw = unpacked == null ? null : unpacked[idx];
            if (raw != null && raw.length == HEIGHTMAP_SIZE && CAN_DIRECT_APPLY) {
                Heightmap hm = chunk.getOrCreateHeightmapUnprimed(type);
                char[] chars = (char[]) HEIGHTMAP_RAW.get(hm);
                long[] packed = ((BitStorage) HEIGHTMAP_DATA.get(hm)).getRaw();
                if (chars.length == HEIGHTMAP_SIZE && packed.length == length) {
                    int perLong = 64 / bits;
                    int entry = 0;
                    for (int l = 0; l < length; l++) {
                        long v = 0;
                        for (int slot = 0; slot < perLong && entry < HEIGHTMAP_SIZE; slot++, entry++) {
                            int h = raw[entry] & 0xFFFF;
                            chars[entry] = (char) h;
                            v |= (long) h << (slot * bits);
                        }
                        packed[l] = v;
                    }
                    continue;
                }
            }
            long[] data = heightmaps == null ? null : heightmaps[idx];
            if (data != null && data.length == length) {
                chunk.setHeightmap(type, data);
            } else {
                if (missing == null) missing = EnumSet.noneOf(Heightmap.Types.class);
                missing.add(type);
            }
        }
        if (missing != null) primeHeightmaps(chunk, missing);
    }

    public static int bitsPerEntry(int worldHeight) {
        return Mth.ceillog2(worldHeight + 1);
    }

    /**
     * Ensures all {@link #FULL_TYPES} heightmaps are primed on the chunk.
     * Fast no-op when they were already loaded or primed off-thread.
     */
    public static void ensurePrimed(ChunkAccess chunk) {
        EnumSet<Heightmap.Types> missing = null;
        for (Heightmap.Types type : FULL_TYPES_ARRAY) {
            if (!chunk.hasPrimedHeightmap(type)) {
                if (missing == null) missing = EnumSet.noneOf(Heightmap.Types.class);
                missing.add(type);
            }
        }
        if (missing != null) {
            primeHeightmaps(chunk, missing);
        }
    }

    /**
     * Section-aware heightmap priming that skips all-air sections and accesses {@link LevelChunkSection}
     * directly instead of calling {@code chunk.getBlockState(BlockPos)} for every air block.
     */
    @SuppressWarnings("unchecked")
    public static void primeHeightmaps(ChunkAccess chunk, Set<Heightmap.Types> types) {
        if (types.isEmpty()) return;

        int count = types.size();
        Heightmap.Types[] typeArr = new Heightmap.Types[count];
        Predicate<BlockState>[] predicates = new Predicate[count];
        int[][] results = new int[count][HEIGHTMAP_SIZE];

        int idx = 0;
        for (Heightmap.Types type : types) {
            typeArr[idx] = type;
            predicates[idx] = type.isOpaque();
            idx++;
        }

        byte[] remaining = new byte[HEIGHTMAP_SIZE];
        Arrays.fill(remaining, (byte) ((1 << count) - 1));
        int remainingCols = HEIGHTMAP_SIZE;
        int fullMask = (1 << count) - 1;

        LevelChunkSection[] sections = chunk.getSections();
        for (int s = sections.length - 1; s >= 0 && remainingCols > 0; s--) {
            LevelChunkSection section = sections[s];
            if (section == null || section.hasOnlyAir()) continue;

            int relBaseY = s << 4;
            for (int z = 0; z < 16 && remainingCols > 0; z++) {
                int zOffset = z << 4;
                for (int x = 0; x < 16; x++) {
                    int col = x | zOffset;
                    int mask = remaining[col] & 0xFF;
                    if (mask == 0) continue;

                    for (int ly = 15; ly >= 0; ly--) {
                        BlockState state = section.getBlockState(x, ly, z);
                        if (state.getBlock() == Blocks.AIR) continue;

                        for (int t = 0; t < count; t++) {
                            int bit = 1 << t;
                            if ((mask & bit) != 0 && predicates[t].test(state)) {
                                results[t][col] = relBaseY + ly + 1;
                                mask &= ~bit;
                            }
                        }

                        if (mask == 0) {
                            remainingCols--;
                            break;
                        }
                    }

                    remaining[col] = (byte) mask;
                }
            }
        }

        int bitsPerEntry = bitsPerEntry(chunk.getHeight());
        for (int t = 0; t < count; t++) {
            chunk.setHeightmap(typeArr[t], PaletteUtil.pack(results[t], bitsPerEntry));
        }
    }
}
