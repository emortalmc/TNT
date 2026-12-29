package dev.emortal.tnt.core.generator;

import dev.emortal.tnt.core.config.Config;
import dev.emortal.tnt.core.format.TntReader;
import dev.emortal.tnt.core.source.RegionalTntSource;
import dev.emortal.tnt.core.source.TntSource;
import dev.emortal.tnt.core.userdata.WorldUserData;
import dev.emortal.tnt.core.world.SurvivalDataStore;
import dev.emortal.tnt.core.world.TntWorldAccess;
import net.kyori.adventure.builder.AbstractBuilder;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.generator.ChunkGenerator;
import org.bukkit.generator.WorldInfo;
import org.jetbrains.annotations.Nullable;
import org.joml.Vector3i;

import java.io.IOException;
import java.util.Random;
import java.util.concurrent.CompletableFuture;

public abstract class TntGenerator extends ChunkGenerator {
    private volatile Config config;
    private volatile @Nullable TntSource source;
    private final TntWorldAccess worldAccess;
    private volatile byte[] userData = new byte[0];
    private volatile long seed;
    private volatile @Nullable SurvivalDataStore survivalDataStore;

    public TntGenerator(Config config, @Nullable TntSource source, TntWorldAccess worldAccess) {
        this.config = config;
        this.source = source;
        this.worldAccess = worldAccess;
        this.seed = config.seed();
    }

    /**
     * Called right before the level is created, for work that doesn't need the level. It isn't created if this throws
     */
    public void prepare() throws IOException {
    }

    /**
     * Called after the level was created
     *
     * @return completes once all chunks are part of the world
     */
    public abstract CompletableFuture<Void> load(World world);

    public Config getConfig() {
        return this.config;
    }

    public void setConfig(Config config) {
        this.config = config;
    }

    public @Nullable TntSource getSource() {
        return source;
    }

    public void setSource(@Nullable TntSource source) {
        this.source = source;
    }

    public TntWorldAccess getWorldAccess() {
        return this.worldAccess;
    }

    public Component getInfoComponent(World world) {
        TextComponent.Builder builder = Component.text();

        builder.append(Component.text("Info for ", NamedTextColor.AQUA))
                .append(Component.text(world.getKey().getKey(), NamedTextColor.AQUA))
                .append(Component.text(":", NamedTextColor.AQUA))
                .appendNewline();

        builder.append(Component.text(" Compression: ", NamedTextColor.AQUA))
                .append(Component.text(getConfig().compression().name(), NamedTextColor.AQUA))
                .appendNewline();

        builder.append(Component.text(" Source: ", NamedTextColor.AQUA))
                .append(Component.text(getSource() == null ? "None" : getSource().getClass().getSimpleName(), NamedTextColor.AQUA));
        if (source != null) {
            builder.append(Component.text(" (", NamedTextColor.GRAY));
            if (source instanceof RegionalTntSource regional) {
                int r = regional.regionSize();
                builder.append(Component.text(r + "x" + r + " regions, ", NamedTextColor.GRAY));
            }
            long size = source.size();
            if (size < 10_000) builder.append(Component.text(size + " bytes", NamedTextColor.GRAY));
            else if (size < 10_000_000) builder.append(Component.text(size/1000 + " kB", NamedTextColor.GRAY));
            else builder.append(Component.text(size/1_000_000 + " MB", NamedTextColor.GRAY));
            builder.append(Component.text(")", NamedTextColor.GRAY));
        }
        builder.appendNewline();

        builder.append(Component.text(" Generator: ", NamedTextColor.AQUA))
                .append(Component.text(getClass().getSimpleName(), NamedTextColor.AQUA))
                .appendNewline();

        builder.append(Component.text(" Spawn: ", NamedTextColor.AQUA))
                .append(Component.text(getConfig().spawnString(), NamedTextColor.AQUA))
                .appendNewline();

        if (getConfig().survival()) {
            builder.append(Component.text(" Mode: ", NamedTextColor.AQUA))
                    .append(Component.text("Survival (seed " + getSeed() + ")", NamedTextColor.GREEN))
                    .appendNewline();
        }

        Vector3i center = WorldUserData.readSchematicOffset(getUserData());
        if (center != null) {
            builder.append(Component.text(" Schematic center: " + center.x + ", " + center.y + ", " + center.z, NamedTextColor.AQUA))
                    .appendNewline();
        }

        addInfoComponent(world, builder);

        return ((AbstractBuilder<TextComponent>)builder).build();
    }

    /** For additional lines */
    public void addInfoComponent(World world, TextComponent.Builder builder) {
    }

    public byte[] getUserData() {
        return userData;
    }

    /** Stored with the world the next time it's saved */
    public void setUserData(byte[] userData) {
        this.userData = userData;
    }

    /** World generation seed (loaded from file if stored, otherwise from config) */
    public long getSeed() {
        return seed;
    }

    public void setSeed(long seed) {
        this.seed = seed;
    }

    /** Survival sidecar data store (non-null only when {@code survival: true}) */
    public @Nullable SurvivalDataStore getSurvivalDataStore() {
        return survivalDataStore;
    }

    public void setSurvivalDataStore(@Nullable SurvivalDataStore store) {
        this.survivalDataStore = store;
    }

    /** Whether vanilla worldgen should generate unvisited chunk {@code (chunkX, chunkZ)} (survival mode only) */
    protected boolean shouldVanillaGenerate(int chunkX, int chunkZ) {
        return false;
    }

    @Override
    public boolean shouldGenerateNoise(WorldInfo worldInfo, Random random, int chunkX, int chunkZ) {
        return shouldVanillaGenerate(chunkX, chunkZ);
    }

    @Override
    public boolean shouldGenerateSurface(WorldInfo worldInfo, Random random, int chunkX, int chunkZ) {
        return shouldVanillaGenerate(chunkX, chunkZ);
    }

    @Override
    public boolean shouldGenerateBedrock() {
        return getConfig().survival();
    }

    @Override
    public boolean shouldGenerateCaves(WorldInfo worldInfo, Random random, int chunkX, int chunkZ) {
        return shouldVanillaGenerate(chunkX, chunkZ);
    }

    @Override
    public boolean shouldGenerateDecorations(WorldInfo worldInfo, Random random, int chunkX, int chunkZ) {
        return shouldVanillaGenerate(chunkX, chunkZ);
    }

    @Override
    public boolean shouldGenerateMobs(WorldInfo worldInfo, Random random, int chunkX, int chunkZ) {
        return shouldVanillaGenerate(chunkX, chunkZ);
    }

    @Override
    public boolean shouldGenerateStructures(WorldInfo worldInfo, Random random, int chunkX, int chunkZ) {
        return shouldVanillaGenerate(chunkX, chunkZ);
    }

    @Override
    public boolean isParallelCapable() {
        return true;
    }

    @Override
    public @Nullable Location getFixedSpawnLocation(World world, Random random) {
        Location loc = getConfig().spawn();
        loc.setWorld(world);
        return loc;
    }

    /**
     * Proactively decodes and directly inserts nearby unmaterialized chunks in a lazy-loaded world ahead of Paper's
     * chunk loader (bypassing ProtoChunk stages and Starlight relighting). No-op for eagerly-loaded worlds.
     */
    public void prefetchAround(int chunkX, int chunkZ) {
    }

    /**
     * Unloads unmodified lazily-loaded chunks far from players/spawn to keep memory bounded during exploration.
     *
     * @return number of chunks unloaded
     */
    public int evictCleanChunksNow() {
        return 0;
    }

    /**
     * Flushes dirty out-of-range chunks to disk (when a source is available) and then evicts all out-of-range clean
     * chunks from memory. Completes with the total number of chunks evicted.
     */
    public CompletableFuture<Integer> flushDirtyAndEvictAsync() {
        return CompletableFuture.completedFuture(0);
    }

    /** Notifies a lazy regional loader that {@code (regionX, regionZ)} was rewritten on disk */
    public void onRegionSaved(int regionX, int regionZ) {
    }

    /** Notifies a lazy single-file loader that its backing file was rewritten on disk */
    public void onSingleFileSaved() {
    }

    /**
     * Returns the live {@link TntReader} backing a single-file lazy-loaded world, or null otherwise.
     */
    public @Nullable TntReader lazyReader() {
        return null;
    }

    /** Releases any native resources held by this generator (called on world unload). */
    public void close() {
        SurvivalDataStore store = this.survivalDataStore;
        if (store != null) store.cleanupTempFiles();
    }

    public static @Nullable TntGenerator fromWorld(@Nullable World world) {
        if (world == null) return null;
        ChunkGenerator generator = world.getGenerator();
        if (generator instanceof TntGenerator tntGenerator) return tntGenerator;
        return null;
    }
}
