package dev.emortal.tnt;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import dev.emortal.tnt.core.config.Config;
import dev.emortal.tnt.core.generator.TntGenerator;
import dev.emortal.tnt.core.generator.TntStreamLoader;
import dev.emortal.tnt.core.generator.TntWorldLoader;
import dev.emortal.tnt.core.source.BytesTntSource;
import dev.emortal.tnt.core.source.DirectoryTntSource;
import dev.emortal.tnt.core.source.FileTntSource;
import dev.emortal.tnt.core.source.TntSource;
import dev.emortal.tnt.core.util.FoliaUtil;
import dev.emortal.tnt.core.util.TaskFutures;
import dev.emortal.tnt.core.world.*;
import dev.emortal.tnt.nms.VersionUtil;
import dev.emortal.tnt.util.NoopWorldAccess;
import dev.emortal.tnt.util.WorldFiles;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.*;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.world.WorldLoadEvent;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.atomic.AtomicReference;

@SuppressWarnings("unused")
public class Tnt {

    private static final Logger LOGGER = LoggerFactory.getLogger(Tnt.class);

    private static final Set<NamespacedKey> LOADING_WORLDS = new CopyOnWriteArraySet<>();
    private static final Set<CompletableFuture<Void>> SAVES = ConcurrentHashMap.newKeySet();
    private static final Map<NamespacedKey, ScheduledTask> AUTOSAVE_TASK_MAP = new ConcurrentHashMap<>();

    private Tnt() {

    }

    public static FileTntSource getDefaultFolderSource(String worldName) {
        Path worldsFolder = TntPlugin.getWorldsPath();
        Path path = worldsFolder.resolve(worldName + WorldFiles.EXTENSION);
        if (dev.emortal.tnt.util.WorldKey.isOutsideWorldsFolder(path) || dev.emortal.tnt.util.WorldKey.isWorldsFolderRoot(path)) {
            throw new IllegalArgumentException("World path escapes worlds folder: " + worldName);
        }
        return new FileTntSource(path);
    }

    /**
     * Returns a regional {@link DirectoryTntSource} when {@code config.regionSize() > 0}, or a single-file
     * {@link FileTntSource} when {@code config.regionSize() == 0}.
     */
    public static TntSource getDefaultSource(String worldName, Config config) {
        if (config.regionSize() > 0) {
            Path dir = TntPlugin.getWorldsPath().resolve(worldName);
            if (dev.emortal.tnt.util.WorldKey.isOutsideWorldsFolder(dir) || dev.emortal.tnt.util.WorldKey.isWorldsFolderRoot(dir)) {
                throw new IllegalArgumentException("World path escapes worlds folder: " + worldName);
            }
            return new DirectoryTntSource(dir, config.regionShift());
        }
        return getDefaultFolderSource(worldName);
    }

    private static TntWorldAccess defaultWorldAccess() {
        return new NoopWorldAccess(TntPlugin.getPlugin());
    }

    public static boolean isLoading(NamespacedKey worldKey) {
        return LOADING_WORLDS.contains(worldKey);
    }

    public static void setLoading(NamespacedKey worldKey, boolean loading) {
        if (loading) {
            LOADING_WORLDS.add(worldKey);
        } else {
            LOADING_WORLDS.remove(worldKey);
        }
    }

    /**
     * Load a tnt world using the source defined in the config
     *
     * @param worldName The name of the world to load
     * @return CompletableFuture with the created bukkit world (completes immediately if not async)
     * @see Tnt#getDefaultFolderSource(String)
     */
    public static CompletableFuture<@Nullable World> createWorld(@Nullable TntSource source, String worldName) {
        return createWorld(source, worldName, defaultWorldAccess());
    }

    /**
     * Load a tnt world with config read from config.yml and with the default TntWorldAccess
     *
     * @param worldName The name for the tnt world
     * @return CompletableFuture with the created bukkit world (completes immediately if not async)
     */
    public static CompletableFuture<@Nullable World> createWorld(TntWorld tntWorld, String worldName) {
        return createWorld(tntWorld, worldName, defaultWorldAccess());
    }

    /**
     * Load a tnt world with config read from config.yml
     *
     * @param tntSource The source to load the tnt world from
     * @param worldName The name for the tnt world
     * @param worldAccess Saves and loads custom data with every chunk
     * @return CompletableFuture with the created bukkit world (completes immediately if not async)
     * @see Tnt#getDefaultFolderSource(String)
     * @see BytesTntSource
     */
    public static CompletableFuture<@Nullable World> createWorld(@Nullable TntSource tntSource, String worldName, TntWorldAccess worldAccess) {
        FileConfiguration fileConfig = TntPlugin.getPlugin().getConfig();
        Config config = Config.readFromConfig(fileConfig, worldName); // If world not in config, use defaults
        return createWorld(tntSource, worldName, config, worldAccess, TntDataConverter.DEFAULT);
    }

    /**
     * Creates a tnt world with config read from config.yml
     *
     * @param worldName The name for the tnt world
     * @param worldAccess Saves and loads custom data with every chunk
     * @return CompletableFuture with the created bukkit world (completes immediately if not async)
     */
    public static CompletableFuture<@Nullable World> createWorld(TntWorld tntWorld, String worldName, TntWorldAccess worldAccess) {
        FileConfiguration fileConfig = TntPlugin.getPlugin().getConfig();
        Config config = Config.readFromConfig(fileConfig, worldName); // If world not in config, use defaults
        return createWorld(tntWorld, worldName, config, worldAccess);
    }

    /**
     * Creates a tnt world with the default TntWorldAccess
     *
     * @param tntSource The source to load the tnt world from
     * @param worldName The name for the tnt world
     * @param config Custom config for the tnt world
     * @return CompletableFuture with the created bukkit world (completes immediately if not async)
     * @see Tnt#getDefaultFolderSource(String)
     * @see BytesTntSource
     */
    public static CompletableFuture<@Nullable World> createWorld(@Nullable TntSource tntSource, String worldName, Config config) {
        return createWorld(tntSource, worldName, config, defaultWorldAccess(), TntDataConverter.DEFAULT);
    }

    /**
     * Creates a tnt world with the default TntWorldAccess
     *
     * @param worldName The name for the tnt world
     * @param config Custom config for the tnt world
     * @return CompletableFuture with the created bukkit world (completes immediately if not async)
     */
    public static CompletableFuture<@Nullable World> createWorld(TntWorld tntWorld, String worldName, Config config) {
        return createWorld(tntWorld, worldName, config, defaultWorldAccess());
    }

    /**
     * Creates a tnt world
     *
     * @param source The source to load the tnt world from
     * @param worldName The name for the tnt world
     * @param config Custom config for the tnt world
     * @return CompletableFuture with the created bukkit world (completes immediately if not async)
     * @see Tnt#getDefaultFolderSource(String)
     * @see BytesTntSource
     */
    public static CompletableFuture<@Nullable World> createWorld(@Nullable TntSource source, String worldName, Config config, TntWorldAccess worldAccess, TntDataConverter dataConverter) {
        TntGenerator loader = new TntStreamLoader(config, source, worldAccess, dataConverter);
        return createWorld(loader, worldName);
    }

    /**
     * Creates a tnt world
     *
     * @param worldName The name for the tnt world
     * @param config Custom config for the tnt world
     * @return CompletableFuture with the created bukkit world (completes immediately if not async)
     */
    public static CompletableFuture<@Nullable World> createWorld(TntWorld tntWorld, String worldName, Config config, TntWorldAccess worldAccess) {
        TntGenerator loader = new TntWorldLoader(config, tntWorld, worldAccess);
        return createWorld(loader, worldName);
    }

    /**
     * Creates a tnt world
     *
     * @param generator Generator for the world
     * @param worldName The name for the tnt world
     * @return CompletableFuture with the created bukkit world (completes immediately if not async)
     * @see TntStreamLoader
     */
    public static CompletableFuture<@Nullable World> createWorld(TntGenerator generator, String worldName) {
        worldName = worldName.toLowerCase().replace(" ", "_");

        NamespacedKey worldKey = NamespacedKey.fromString(worldName, TntPlugin.getPlugin());
        if (worldKey == null) {
            LOGGER.warn("Invalid world name '{}'", worldName);
            return CompletableFuture.completedFuture(null);
        }

        // Also makes sure that a world isn't created twice at the same time
        if (Bukkit.getWorld(worldKey) != null || !LOADING_WORLDS.add(worldKey)) {
            LOGGER.warn("A world with the name '{}' already exists, skipping.", worldName);
            return CompletableFuture.completedFuture(null);
        }

        Config config = generator.getConfig();

        long beforeTime = System.nanoTime();
        String finalWorldName = worldName;
        try {
            generator.prepare();
        } catch (IOException | RuntimeException e) {
            setLoading(worldKey, false);
            LOGGER.error("Failed to load world {}", finalWorldName, e);
            return CompletableFuture.completedFuture(null);
        }

        WorldCreator worldCreator = WorldCreator.ofKey(worldKey)
                .type(config.worldType())
                .environment(config.environment())
                .generateStructures(config.survival())
                .generator(generator);
        if (generator.getSeed() != 0L) {
            worldCreator.seed(generator.getSeed());
        } else if (config.seed() != 0L) {
            worldCreator.seed(config.seed());
            generator.setSeed(config.seed());
        }

        AtomicReference<@Nullable World> created = new AtomicReference<>();
        CompletableFuture<@Nullable World> level;
        try {
            level = VersionUtil.createNoSaveLevel(worldCreator, config.spawn(), config.difficulty(), config.gamerules(), config.time());
        } catch (RuntimeException e) {
            level = CompletableFuture.failedFuture(e);
        }
        return level.thenCompose(world -> {
                    if (world == null) throw new IllegalStateException("The level could not be created");
                    created.set(world);
                    if (generator.getSeed() == 0L) generator.setSeed(world.getSeed());

                    // Since saving is disabled in the level anyway, setAutoSave is now essentially setting whether
                    // chunks should be allowed to unload and be removed from memory
                    world.setAutoSave(false);
                    return generator.load(world).thenApply(_ -> world);
        }).thenCompose(world -> TaskFutures.runGlobal(TntPlugin.getPlugin(), () -> {
                    LOGGER.info("Loaded {} in {}ms", finalWorldName, (System.nanoTime() - beforeTime) / 1_000_000);
                    setLoading(worldKey, false);
                    startAutoSaveTask(world, config);
                    new WorldLoadEvent(world).callEvent();
                    return world;
                })).handle((world, e) -> {
                    if (e == null) return CompletableFuture.completedFuture(world);
                    LOGGER.error("Failed to load world {}", finalWorldName, e);
                    return removeFailedWorld(worldKey, created.get(), generator);
                }).thenCompose(future -> future);
    }

    /** A world that is only loaded in part must not be used, or saved over the original */
    private static CompletableFuture<@Nullable World> removeFailedWorld(NamespacedKey worldKey, @Nullable World world, TntGenerator generator) {
        // Folia can't unload worlds. It stays marked as loading there, so it can't be saved
        if (world != null && FoliaUtil.isFolia() && !FoliaUtil.isCanvas()) {
            generator.close();
            return CompletableFuture.completedFuture(null);
        }
        if (world == null) {
            generator.close();
            setLoading(worldKey, false);
            return CompletableFuture.completedFuture(null);
        }
        CompletableFuture<Boolean> unloaded = TaskFutures.runGlobal(TntPlugin.getPlugin(), () -> VersionUtil.getWorldUnloader().unloadWorld(TntPlugin.getPlugin(), world)).thenCompose(future -> future);
        return unloaded.handle((success, e) -> {
            generator.close();
            if (e == null && success) setLoading(worldKey, false);
            else LOGGER.error("Failed to unload {}, it can't be used until the server restarts", worldKey, e);
            return null;
        });
    }

    public static void stopAutoSaveTask(NamespacedKey worldKey) {
        ScheduledTask prevTask = AUTOSAVE_TASK_MAP.get(worldKey);
        if (prevTask != null) {
            prevTask.cancel();
            AUTOSAVE_TASK_MAP.remove(worldKey);
        }
    }

    public static void startAutoSaveTask(World world, Config config) {
        startAutoSaveTask(world, config.autoSaveIntervalTicks(), config.announceAutosave());
    }

    public static void startAutoSaveTask(World world, int autosaveIntervalTicks, boolean announceAutosave) {
        stopAutoSaveTask(world.getKey());

        if (autosaveIntervalTicks == -1) return;

        ScheduledTask autosaveTask = Bukkit.getGlobalRegionScheduler().runAtFixedRate(TntPlugin.getPlugin(), t -> {
            long before = System.nanoTime();
            String savingMsg = String.format("Autosaving '%s'...", world.getKey().getKey());
            LOGGER.info(savingMsg);
            if (announceAutosave) for (Player plr : Bukkit.getOnlinePlayers()) {
                if (!plr.hasPermission("tnt.notifications")) continue;
                plr.sendMessage(Component.text(savingMsg, NamedTextColor.AQUA));
            }

            updateConfig(world, world.getKey().getKey()); // config should only be updated synchronously
            saveWorld(world)
                    .whenComplete((_, e) -> {
                        if (e != null) {
                            String errorMsg = String.format("Failed to save '%s'. Check the console for details.", world.getKey().getKey());
                            LOGGER.error(errorMsg, e);
                            for (Player plr : Bukkit.getOnlinePlayers()) {
                                if (!plr.hasPermission("tnt.notifications")) continue;
                                plr.sendMessage(Component.text(errorMsg, NamedTextColor.RED));
                            }
                            return;
                        }

                        int ms = (int) ((System.nanoTime() - before) / 1_000_000);
                        String savedMsg = String.format("Saved '%s' in %sms", world.getKey().getKey(), ms);
                        LOGGER.info(savedMsg);
                        if (announceAutosave) for (Player plr : Bukkit.getOnlinePlayers()) {
                            if (!plr.hasPermission("tnt.notifications")) continue;
                            plr.sendMessage(Component.text(savedMsg, NamedTextColor.AQUA));
                        }
                    });
        }, autosaveIntervalTicks, autosaveIntervalTicks);

        AUTOSAVE_TASK_MAP.put(world.getKey(), autosaveTask);
    }

    @SuppressWarnings("unchecked")
    private static <T> void setGameRule(World world, GameRule<?> rule, Object value) {
        world.setGameRule((GameRule<T>) rule, (T)value);
    }

    /**
     * Writes this world's properties to config (e.g. gamerules)
     * Should only be called synchronously
     */
    public static Config updateConfig(World world, String worldName) {
        TntPlugin.getPlugin().reloadConfig();
        FileConfiguration fileConfig = TntPlugin.getPlugin().getConfig();
        Config defaultConfig = Config.getDefaultConfig(fileConfig);
        Config newConfig = Config.readFromConfig(fileConfig, worldName, defaultConfig.toBuilder()).toBuilder().fromWorld(world).build(); // If world not in config, use defaults

        Config.writeToConfig(TntPlugin.getConfigPath(), fileConfig, worldName, newConfig);

        return newConfig;
    }

    /**
     * Reads the config for the world and updates the world's properties (e.g. gamerules)
     */
    public static void reloadConfig(World world) {
        TntPlugin.getPlugin().reloadConfig();

        TntGenerator generator = TntGenerator.fromWorld(world);
        if (generator == null) return;

        Config config = Config.readFromConfig(TntPlugin.getPlugin().getConfig(), world.getKey().getKey());

        generator.setConfig(config);

        world.setDifficulty(org.bukkit.Difficulty.valueOf(config.difficulty().name()));

        for (Map.Entry<String, Object> gamerule : config.gamerules().entrySet()) {
            NamespacedKey key = NamespacedKey.fromString(gamerule.getKey());
            if (key == null) continue;
            GameRule<?> rule = org.bukkit.Registry.GAME_RULE.get(key);
            if (rule == null) {
                LOGGER.warn("Invalid gamerule: {}", key.asMinimalString());
                continue;
            }
            setGameRule(world, rule, gamerule.getValue());
        }

        Tnt.startAutoSaveTask(world, config);
    }

    /**
     * Saves a tnt world asynchronously using the source used to load it
     * <br>
     * Will not save if a source was not used to load the world
     *
     * @param world The bukkit world (needs to be a tnt world)
     * @see TntGenerator#getSource()
     */
    public static CompletableFuture<Void> saveWorld(World world) {
        TntGenerator generator = TntGenerator.fromWorld(world);
        if (generator == null) return CompletableFuture.completedFuture(null);
        TntSource source = generator.getSource();
        if (source == null) return CompletableFuture.completedFuture(null);
        return saveWorld(world, source);
    }

    /**
     * Saves a tnt world asynchronously using the given source
     *
     * @param world The bukkit world (needs to be a tnt world)
     * @param tntSource The source to use to save the tnt world
     * @see Tnt#getDefaultFolderSource(String)
     * @see BytesTntSource
     */
    @SuppressWarnings("unused")
    public static CompletableFuture<Void> saveWorld(World world, TntSource tntSource) {
        TntGenerator generator = TntGenerator.fromWorld(world);
        if (generator == null) return CompletableFuture.completedFuture(null);
        return saveWorld(world, tntSource, generator.getWorldAccess(), BlockSelector.ALL, generator.getConfig());
    }

    /**
     * Updates and saves a tnt world asynchronously using the given source
     * <br>
     * The future is completed exceptionally if saving failed. Never wait for it on the main thread or a region's
     * thread, as those are needed to copy the chunks
     *
     * @param world The bukkit world to retrieve new chunks from
     * @param tntSource The source to use to save the tnt world
     * @param tntWorldAccess Saves and loads custom data with every chunk
     * @param blockSelector Used to filter which blocks should be updated (essentially a crop)
     * @param config Decides what is saved and how it's compressed
     * @see BlockSelector#ALL
     */
    public static CompletableFuture<Void> saveWorld(World world, TntSource tntSource, TntWorldAccess tntWorldAccess, BlockSelector blockSelector, Config config) {
        if (Tnt.isLoading(world.getKey())) return CompletableFuture.failedFuture(new IllegalStateException(world.getKey() + " is still loading"));

        TntGenerator generator = TntGenerator.fromWorld(world);
        byte[] prevWorldUserData = generator == null ? new byte[0] : generator.getUserData();

        CompletableFuture<Void> save = WorldSaver.save(tntSource, world, tntWorldAccess, config, blockSelector, false, prevWorldUserData);
        SAVES.add(save);
        save.whenComplete((_, _) -> SAVES.remove(save));
        return save;
    }

    /** @return completes once nothing is being saved anymore */
    static CompletableFuture<Void> currentSaves() {
        return CompletableFuture.allOf(SAVES.toArray(new CompletableFuture[0]));
    }

}
