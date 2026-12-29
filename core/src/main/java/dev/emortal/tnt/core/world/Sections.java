package dev.emortal.tnt.core.world;

import net.minecraft.core.Holder;
import net.minecraft.core.IdMap;
import net.minecraft.core.IdMapper;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.util.BitStorage;
import net.minecraft.util.Mth;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.util.ZeroBitStorage;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.Configuration;
import net.minecraft.world.level.chunk.GlobalPalette;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.util.Arrays;
import java.util.List;

/** Creates sections straight from their packed data */
@ApiStatus.Internal
public final class Sections {
    private static final Logger LOGGER = LoggerFactory.getLogger(Sections.class);
    private static final int MAX_BITS = 16;

    // Strategies, configurations and empty storages hold no state of a section, so all sections share them
    private static final Strategy<BlockState> BLOCK_STRATEGY = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
    private static final Configuration[] BLOCK_CONFIGURATIONS = configurations(BLOCK_STRATEGY);
    public static final int BIOME_ENTRIES = Strategy.createForBiomes(new IdMapper<Holder<Biome>>()).entryCount();
    private static final BitStorage SINGLE_BLOCK = new ZeroBitStorage(16 * 16 * 16);
    private static final BitStorage SINGLE_BIOME = new ZeroBitStorage(BIOME_ENTRIES);
    private static final PalettedContainer.Data<BlockState> SINGLE_AIR_DATA = singleBlock(Blocks.AIR.defaultBlockState());
    private static volatile @Nullable BiomeStrategy sharedBiomeStrategy;
    private static volatile @Nullable TntSection empty;

    // Not present on every version
    private static final @Nullable MethodHandle UPDATE_DATA = findUpdateData();
    private static final @Nullable MethodHandle DIRECT_CONTAINER_CTOR = findDirectContainerCtor();
    private static final @Nullable VarHandle NON_EMPTY_COUNT = countHandle("nonEmptyBlockCount");
    private static final @Nullable VarHandle TICKING_COUNT = countHandle("tickingBlockCount");
    private static final @Nullable VarHandle TICKING_FLUID_COUNT = countHandle("tickingFluidCount");
    private static final @Nullable VarHandle SPECIAL_COLLIDING_COUNT = countHandle("specialCollidingBlocks");
    private static final @Nullable VarHandle FLUID_COUNT = countHandle("fluidCount");
    private static final boolean CAN_SET_COUNTS = canSetCounts();

    private Sections() {
    }

    /** Ensure static handles and strategies are initialized (used by prewarmOnStartup) */
    public static void prewarm() {
        // Triggering <clinit> is sufficient
    }

    private record BiomeStrategy(Registry<Biome> registry, IdMap<Holder<Biome>> ids, Strategy<Holder<Biome>> strategy, Configuration[] configurations) {
    }

    private static Configuration[] configurations(Strategy<?> strategy) {
        try {
            MethodHandle handle = MethodHandles.privateLookupIn(Strategy.class, MethodHandles.lookup())
                    .findVirtual(Strategy.class, "getConfigurationForBitCount", MethodType.methodType(Configuration.class, int.class));
            Configuration[] configurations = new Configuration[MAX_BITS + 1];
            for (int bits = 0; bits <= MAX_BITS; bits++) configurations[bits] = (Configuration) handle.invokeExact((Strategy<?>) strategy, bits);
            return configurations;
        } catch (Throwable e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static @Nullable MethodHandle findDirectContainerCtor() {
        try {
            return MethodHandles.privateLookupIn(PalettedContainer.class, MethodHandles.lookup())
                    .findConstructor(PalettedContainer.class, MethodType.methodType(
                            void.class, Strategy.class, Configuration.class, BitStorage.class, Palette.class, List.class, Object.class, Object[].class));
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    private static BiomeStrategy biomeStrategy(Registry<Biome> registry) {
        BiomeStrategy cached = sharedBiomeStrategy;
        if (cached == null || cached.registry() != registry) {
            IdMap<Holder<Biome>> ids = registry.asHolderIdMap();
            Strategy<Holder<Biome>> strategy = Strategy.createForBiomes(ids);
            cached = new BiomeStrategy(registry, ids, strategy, configurations(strategy));
            sharedBiomeStrategy = cached;
        }
        return cached;
    }

    private static @Nullable VarHandle countHandle(String name) {
        try {
            return MethodHandles.privateLookupIn(LevelChunkSection.class, MethodHandles.lookup())
                    .findVarHandle(LevelChunkSection.class, name, short.class);
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    /** Whether every count of a section is known, a new one would stay 0 */
    private static boolean canSetCounts() {
        int expected = FLUID_COUNT == null ? 4 : 5;
        int counts = 0;
        for (var field : LevelChunkSection.class.getDeclaredFields()) {
            if (field.getType() == short.class && !java.lang.reflect.Modifier.isStatic(field.getModifiers())) counts++;
        }
        boolean known = NON_EMPTY_COUNT != null && TICKING_COUNT != null && TICKING_FLUID_COUNT != null && SPECIAL_COLLIDING_COUNT != null && counts == expected;
        if (!known) LOGGER.warn("Unknown section layout, blocks will be counted again while loading worlds");
        return known;
    }

    static PalettedContainer<BlockState> airContainer() {
        return new PalettedContainer<>(Blocks.AIR.defaultBlockState(), BLOCK_STRATEGY, null);
    }

    /**
     * Data of a single value never changes, a container that gets another value replaces it. So any number of sections
     * can use the same one
     */
    public static <T> PalettedContainer.Data<T> copy(PalettedContainer.Data<T> data) {
        return data.storage() instanceof ZeroBitStorage ? data : data.copy();
    }

    /**
     * Lightweight snapshot for saving: copies only the raw {@code long[]} storage and an array-backed read-only
     * {@link Palette} wrapper, avoiding {@code HashMapPalette}/{@code FastHashMapPalette} hash-table reconstruction on
     * the main thread.
     */
    @SuppressWarnings("unchecked")
    public static <T> PalettedContainer.Data<T> lightweightSnapshot(PalettedContainer.Data<T> data) {
        BitStorage storage = data.storage();
        if (storage instanceof ZeroBitStorage) return data;
        Palette<T> palette = data.palette();
        if (palette instanceof GlobalPalette) {
            return new PalettedContainer.Data<>(data.configuration(), storage.copy(), palette);
        }
        int size = palette.getSize();
        Object[] entries = new Object[size];
        for (int i = 0; i < size; i++) entries[i] = palette.valueFor(i);
        return new PalettedContainer.Data<>(data.configuration(), storage.copy(), new ArrayPalette<>((T[]) entries));
    }

    /** Read-only array-backed palette used solely during save encoding (only valueFor/getSize/maybeHas are called) */
    private static final class ArrayPalette<T> implements Palette<T> {
        private final T[] values;

        ArrayPalette(T[] values) {
            this.values = values;
        }

        @Override
        public int idFor(T value, net.minecraft.world.level.chunk.PaletteResize<T> resizeHandler) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean maybeHas(java.util.function.Predicate<T> filter) {
            for (T v : values) if (filter.test(v)) return true;
            return false;
        }

        @Override
        public T valueFor(int id) {
            return values[id];
        }

        @Override
        public void read(net.minecraft.network.FriendlyByteBuf buffer, IdMap<T> map) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void write(net.minecraft.network.FriendlyByteBuf buffer, IdMap<T> map) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int getSerializedSize(IdMap<T> map) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int getSize() {
            return values.length;
        }

        @Override
        public Palette<T> copy() {
            return new ArrayPalette<>(values.clone());
        }
    }

    /** Air and plains */
    public static TntSection empty(Level level) {
        Registry<Biome> registry = level.registryAccess().lookupOrThrow(Registries.BIOME);
        TntSection cached = empty;
        if (cached == null) {
            cached = new TntSection(singleBlock(Blocks.AIR.defaultBlockState()), singleBiome(registry, registry.getOrThrow(Biomes.PLAINS)), true, new BlockCounts(0, 0, 0, 0, 0, false, false));
            empty = cached;
        }
        return cached;
    }

    public static PalettedContainer.Data<BlockState> singleBlock(BlockState state) {
        Configuration configuration = BLOCK_CONFIGURATIONS[0];
        return new PalettedContainer.Data<>(configuration, SINGLE_BLOCK, configuration.createPalette(BLOCK_STRATEGY, List.of(state)));
    }

    public static PalettedContainer.Data<Holder<Biome>> singleBiome(Registry<Biome> registry, Holder<Biome> biome) {
        BiomeStrategy strategy = biomeStrategy(registry);
        Configuration configuration = strategy.configurations()[0];
        return new PalettedContainer.Data<>(configuration, SINGLE_BIOME, configuration.createPalette(strategy.strategy(), List.of(biome)));
    }

    /** Fills the packed data for the layout the server uses for a palette of this size */
    public interface DataReader {
        /** @param ids registry id of every palette entry if the server stores those instead of palette indices */
        long[] read(int bits, int @Nullable [] ids);
    }

    public static PalettedContainer.Data<BlockState> blocks(BlockState[] palette, DataReader reader) {
        return data(BLOCK_STRATEGY, BLOCK_CONFIGURATIONS, Block.BLOCK_STATE_REGISTRY, Arrays.asList(palette), reader);
    }

    public static PalettedContainer.Data<BlockState> blocks(List<BlockState> palette, DataReader reader) {
        return data(BLOCK_STRATEGY, BLOCK_CONFIGURATIONS, Block.BLOCK_STATE_REGISTRY, palette, reader);
    }

    public static PalettedContainer.Data<Holder<Biome>> biomes(Registry<Biome> registry, Holder<Biome>[] palette, DataReader reader) {
        BiomeStrategy strategy = biomeStrategy(registry);
        return data(strategy.strategy(), strategy.configurations(), strategy.ids(), Arrays.asList(palette), reader);
    }

    public static PalettedContainer.Data<Holder<Biome>> biomes(Registry<Biome> registry, List<Holder<Biome>> palette, DataReader reader) {
        BiomeStrategy strategy = biomeStrategy(registry);
        return data(strategy.strategy(), strategy.configurations(), strategy.ids(), palette, reader);
    }

    private static <T> PalettedContainer.Data<T> data(Strategy<T> strategy, Configuration[] configurations, IdMap<T> registryIds, List<T> palette, DataReader reader) {
        int paletteSize = palette.size();
        Configuration configuration = configurations[Mth.ceillog2(paletteSize)];
        int[] ids = null;
        if (!(configuration instanceof Configuration.Simple)) {
            ids = new int[paletteSize];
            for (int i = 0; i < paletteSize; i++) ids[i] = registryIds.getId(palette.get(i));
        }
        int bits = configuration.bitsInMemory();
        long[] packed = reader.read(bits, ids);
        return new PalettedContainer.Data<>(configuration, new SimpleBitStorage(bits, strategy.entryCount(), packed),
                configuration.createPalette(strategy, palette));
    }

    @SuppressWarnings("unchecked")
    private static <T> PalettedContainer<T> directContainer(Strategy<T> strategy, PalettedContainer.Data<T> data, T defaultVal, T @Nullable [] presets) {
        try {
            return (PalettedContainer<T>) (PalettedContainer<?>) DIRECT_CONTAINER_CTOR.invokeExact(
                    (Strategy<?>) strategy,
                    data.configuration(),
                    data.storage(),
                    (Palette<?>) data.palette(),
                    (List<?>) null,
                    (Object) defaultVal,
                    (Object[]) presets);
        } catch (Throwable e) {
            throw new IllegalStateException(e);
        }
    }

    static LevelChunkSection createLevelSection(Level level, PalettedContainer.Data<BlockState> blockData, PalettedContainer.Data<Holder<Biome>> biomeData,
                                                @Nullable BlockCounts counts, BlockState @Nullable [] presets, boolean tickingBlocks) {
        BiomeStrategy biomeStrategy = sharedBiomeStrategy;
        if (biomeStrategy == null) biomeStrategy = biomeStrategy(level.registryAccess().lookupOrThrow(Registries.BIOME));
        return createMutableLevelSection(biomeStrategy, blockData, biomeData, counts, presets, tickingBlocks);
    }

    /** Creates a copy-on-write LevelChunkSection sharing read-only block PalettedContainer.Data until the first write */
    static LevelChunkSection createCowLevelSection(Level level, PalettedContainer.Data<BlockState> blockData, PalettedContainer.Data<Holder<Biome>> biomeData,
                                                   @Nullable BlockCounts counts, boolean tickingBlocks) {
        BiomeStrategy biomeStrategy = sharedBiomeStrategy;
        if (biomeStrategy == null) biomeStrategy = biomeStrategy(level.registryAccess().lookupOrThrow(Registries.BIOME));

        boolean shareBlocks = !(blockData.storage() instanceof ZeroBitStorage);
        PalettedContainer.Data<Holder<Biome>> ownedBiomes = Sections.copy(biomeData);
        if (!shareBlocks) {
            return createMutableLevelSection(biomeStrategy, blockData, ownedBiomes, counts, null, tickingBlocks);
        }
        PalettedContainer<BlockState> blocks;
        PalettedContainer<Holder<Biome>> biomes;
        if (DIRECT_CONTAINER_CTOR != null) {
            blocks = directContainer(BLOCK_STRATEGY, SINGLE_AIR_DATA, Blocks.AIR.defaultBlockState(), null);
            biomes = directContainer(biomeStrategy.strategy(), ownedBiomes, ownedBiomes.palette().valueFor(0), null);
        } else {
            blocks = new PalettedContainer<>(Blocks.AIR.defaultBlockState(), BLOCK_STRATEGY, null);
            biomes = new PalettedContainer<>(ownedBiomes.palette().valueFor(0), biomeStrategy.strategy(), null);
            biomes.data = ownedBiomes;
        }
        CowLevelChunkSection section = new CowLevelChunkSection(blocks, biomes);
        blocks.data = blockData;
        updateData(blocks);
        updateData(biomes);
        applyCounts(section, counts, tickingBlocks);
        return section;
    }

    private static LevelChunkSection createMutableLevelSection(BiomeStrategy biomeStrategy, PalettedContainer.Data<BlockState> blockData,
                                                               PalettedContainer.Data<Holder<Biome>> biomeData,
                                                               @Nullable BlockCounts counts, BlockState @Nullable [] presets, boolean tickingBlocks) {
        PalettedContainer<BlockState> blocks;
        PalettedContainer<Holder<Biome>> biomes;
        if (DIRECT_CONTAINER_CTOR != null) {
            // Avoids allocating throwaway Data + ZeroBitStorage + SingleValuePalette for every section
            blocks = directContainer(BLOCK_STRATEGY, SINGLE_AIR_DATA, Blocks.AIR.defaultBlockState(), presets);
            biomes = directContainer(biomeStrategy.strategy(), biomeData, biomeData.palette().valueFor(0), null);
            LevelChunkSection section = new LevelChunkSection(blocks, biomes);
            blocks.data = blockData;
            if (presets != null && !isOnlyPlainAir(blockData)) {
                for (BlockState preset : presets) blocks.data.palette().idFor(preset, blocks);
            }
            updateData(blocks);
            updateData(biomes);
            applyCounts(section, counts, tickingBlocks);
            return section;
        }

        blocks = new PalettedContainer<>(Blocks.AIR.defaultBlockState(), BLOCK_STRATEGY, presets);
        biomes = new PalettedContainer<>(biomeData.palette().valueFor(0), biomeStrategy.strategy(), null);
        biomes.data = biomeData;

        // The section counts its blocks when it's created, which is only cheap as long as all of them are air
        LevelChunkSection section = new LevelChunkSection(blocks, biomes);
        blocks.data = blockData;
        if (presets != null && !isOnlyPlainAir(blockData)) {
            // Paper expects its anti-xray blocks in the palette of every section that has any other block
            for (BlockState preset : presets) blocks.data.palette().idFor(preset, blocks);
        }
        updateData(blocks);
        updateData(biomes);
        applyCounts(section, counts, tickingBlocks);
        return section;
    }

    /** Copy-on-write section that shares read-only block PalettedContainer.Data until the first block mutation */
    static final class CowLevelChunkSection extends LevelChunkSection {
        private volatile boolean blocksShared = true;

        CowLevelChunkSection(PalettedContainer<BlockState> blocks, PalettedContainer<Holder<Biome>> biomes) {
            super(blocks, biomes);
        }

        private void unshareBlocks() {
            if (!blocksShared) return;
            synchronized (this) {
                if (!blocksShared) return;
                PalettedContainer<BlockState> st = getStates();
                st.data = Sections.copy(st.data);
                updateData(st);
                blocksShared = false;
            }
        }

        @Override
        public BlockState setBlockState(int x, int y, int z, BlockState state, boolean useLocks) {
            if (blocksShared) unshareBlocks();
            return super.setBlockState(x, y, z, state, useLocks);
        }
    }

    private static void applyCounts(LevelChunkSection section, @Nullable BlockCounts counts, boolean tickingBlocks) {
        if (counts == null || !CAN_SET_COUNTS || tickingBlocks && counts.ticking() > 0) {
            section.recalcBlockCounts();
        } else {
            NON_EMPTY_COUNT.set(section, (short) counts.nonAir());
            TICKING_COUNT.set(section, (short) counts.ticking());
            TICKING_FLUID_COUNT.set(section, (short) counts.tickingFluid());
            SPECIAL_COLLIDING_COUNT.set(section, (short) counts.specialColliding());
            if (FLUID_COUNT != null) FLUID_COUNT.set(section, (short) counts.fluid());
        }
    }

    /** Up to 26.2 Paper keeps a copy of the palette in the data for faster reads, which it only updates itself when resizing */
    private static void updateData(PalettedContainer<?> container) {
        if (UPDATE_DATA == null) return;
        try {
            UPDATE_DATA.invokeExact((PalettedContainer<?>) container, (PalettedContainer.Data<?>) container.data);
        } catch (Throwable e) {
            throw new IllegalStateException(e);
        }
    }

    private static @Nullable MethodHandle findUpdateData() {
        try {
            return MethodHandles.privateLookupIn(PalettedContainer.class, MethodHandles.lookup())
                    .findVirtual(PalettedContainer.class, "updateData", MethodType.methodType(void.class, PalettedContainer.Data.class));
        } catch (NoSuchMethodException | IllegalAccessException e) {
            return null;
        }
    }

    private static boolean isOnlyPlainAir(PalettedContainer.Data<BlockState> blocks) {
        return blocks.palette().getSize() == 1 && blocks.palette().valueFor(0) == Blocks.AIR.defaultBlockState();
    }
}
