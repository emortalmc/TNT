package dev.emortal.tnt;

import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.plugin.lifecycle.event.LifecycleEventManager;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import dev.emortal.tnt.commands.CommandManager;
import dev.emortal.tnt.core.NmsCompats;
import dev.emortal.tnt.core.config.Config;
import dev.emortal.tnt.core.format.Frames;
import dev.emortal.tnt.core.generator.ChunkUtils;
import dev.emortal.tnt.core.generator.TntGenerator;
import dev.emortal.tnt.core.source.TntSource;
import dev.emortal.tnt.core.util.BlockStateStrings;
import dev.emortal.tnt.core.util.FoliaUtil;
import dev.emortal.tnt.core.util.ShutdownExecutor;
import dev.emortal.tnt.core.util.TaskFutures;
import dev.emortal.tnt.core.world.Sections;
import dev.emortal.tnt.nms.VersionUtil;
import dev.emortal.tnt.util.WorldFiles;
import dev.emortal.tnt.util.WorldKey;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.NotNull;

import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.stream.Stream;

public final class TntPlugin extends JavaPlugin {

    private static final long SAVE_ON_STOP_TIMEOUT_SECONDS = 60;

    @Override
    public void onEnable() {
        NmsCompats.install(VersionUtil.getNmsCompat(), VersionUtil.getEntitySerializer());
        registerCommands();
        registerEvents();

        saveDefaultConfig();

        if (getConfig().getBoolean("sharePaperWorldConfig", true)) {
            boolean installed = VersionUtil.getSharedWorldConfig().install(key -> {
                NamespacedKey worldKey = NamespacedKey.fromString(key);
                if (worldKey == null) return false;
                if (Tnt.isLoading(worldKey)) return true;
                World world = getServer().getWorld(worldKey);
                return world != null && TntGenerator.fromWorld(world) != null;
            });
            if (installed) getLogger().info("Tnt worlds will share a single paper world config");
        }

        if (getConfig().getBoolean("prewarmOnStartup", true)) {
            CompletableFuture.runAsync(() -> {
                try {
                    Frames.prewarm();
                    Sections.prewarm();
                    ChunkUtils.prewarm();
                    BlockStateStrings.registryHash();
                } catch (Throwable t) {
                    getLogger().log(Level.FINE, "Startup prewarm failed", t);
                }
            }, TaskFutures.CODEC_EXECUTOR);
        }

        try {
            loadStartupWorlds();
        } catch (IOException e) {
            TntPlugin.getPlugin().getLogger().warning("Exception while loading startup worlds");
            StringWriter sw = new StringWriter();
            e.printStackTrace(new PrintWriter(sw));
            String exceptionAsString = sw.toString();
            TntPlugin.getPlugin().getLogger().warning(exceptionAsString);
        }
    }

    @Override
    public void onDisable() {
        ShutdownExecutor.start();
        try {
            if (!ShutdownExecutor.awaitCompletion(Tnt.currentSaves(), SAVE_ON_STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                getLogger().severe("Gave up waiting for worlds that are still being saved");
            }
            for (World world : getServer().getWorlds()) {
                TntGenerator generator = TntGenerator.fromWorld(world);
                if (generator == null) continue;

                Path worldFolderPath = world.getWorldFolder().toPath();
                if (Files.exists(worldFolderPath)) {
                    getLogger().info("Clearing temp files for " + world.getKey().getKey());
                    try (Stream<Path> paths = Files.walk(worldFolderPath)) {
                        paths.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
                    } catch (IOException e) {
                        getLogger().warning("Failed to delete temp files for " + world.getKey().getKey());
                        StringWriter sw = new StringWriter();
                        e.printStackTrace(new PrintWriter(sw));
                        String exceptionAsString = sw.toString();
                        getLogger().warning(exceptionAsString);
                    }
                }

                if (!generator.getConfig().saveOnStop()) {
                    getLogger().info(String.format("Not saving '%s' as it has save on stop disabled", world.getKey().getKey()));
                    continue;
                }
                if (Tnt.isLoading(world.getKey())) {
                    getLogger().info(String.format("Not saving '%s' as it was not fully loaded", world.getKey().getKey()));
                    continue;
                }

                saveOnStop(world);
            }
        } finally {
            ShutdownExecutor.stop();
            VersionUtil.getSharedWorldConfig().uninstall();
        }
    }

    private void saveOnStop(World world) {
        String worldName = world.getKey().getKey();
        getLogger().info("Saving '" + worldName + "'...");

        long before = System.nanoTime();
        Tnt.updateConfig(world, worldName);

        CompletableFuture<Void> saveFuture = Tnt.saveWorld(world);
        if (!ShutdownExecutor.awaitCompletion(saveFuture, SAVE_ON_STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            getLogger().severe(String.format("Gave up saving '%s' after %s seconds", worldName, SAVE_ON_STOP_TIMEOUT_SECONDS));
            return;
        }

        try {
            saveFuture.join();
        } catch (CompletionException | CancellationException e) {
            getLogger().log(Level.SEVERE, String.format("Failed to save '%s'", worldName), e);
            return;
        }

        int ms = (int) ((System.nanoTime() - before) / 1_000_000);
        getLogger().info(String.format("Saved '%s' in %sms", worldName, ms));
    }

    public static TntPlugin getPlugin() {
        return getPlugin(TntPlugin.class);
    }

    public static Path getConfigPath() {
        Path pluginFolder = TntPlugin.getPlugin().getDataPath();
        return pluginFolder.resolve("config.yml");
    }

    public static Path getWorldsPath() {
        Path pluginFolder = TntPlugin.getPlugin().getDataPath();
        return pluginFolder.resolve("worlds");
    }

    public static void registerEvents() {
        FoliaUtil.isFolia(); // Fix classloader error on stop

        TntPlugin.getPlugin().getServer().getPluginManager().registerEvents(new TntListener(), TntPlugin.getPlugin());
    }

    public static void registerCommands() {
        LifecycleEventManager<@NotNull Plugin> manager = getPlugin().getLifecycleManager();
        manager.registerEventHandler(LifecycleEvents.COMMANDS, event -> {
            Commands commands = event.registrar();
            new CommandManager().register(commands);
        });
    }

    public static void loadStartupWorlds() throws IOException {
        Path worldsFolder = TntPlugin.getWorldsPath();

        Files.createDirectories(worldsFolder);

        for (Path path : WorldFiles.listWorlds(worldsFolder, 4)) {
            String worldName = WorldKey.getWorldName(path);

            Config config = Config.readFromConfig(TntPlugin.getPlugin().getConfig(), worldName);

            if (!config.loadOnStartup()) continue;

            TntPlugin.getPlugin().getLogger().info("Loading world: " + worldName);

            try {
                TntSource source = WorldFiles.openSource(path);
                Tnt.createWorld(source, worldName);
            } catch (IOException e) {
                TntPlugin.getPlugin().getLogger().log(Level.WARNING, "Failed to open world: " + worldName, e);
            }
        }
    }

}