package dev.emortal.tnt.nms;

import dev.emortal.tnt.Tnt;
import dev.emortal.tnt.TntPlugin;
import dev.emortal.tnt.core.NmsCompat;
import dev.emortal.tnt.core.SharedWorldConfig;
import dev.emortal.tnt.core.WorldUnloader;
import dev.emortal.tnt.core.generator.TntGenerator;
import dev.emortal.tnt.core.userdata.EntitySerializer;
import dev.emortal.tnt.core.util.FoliaUtil;
import org.bukkit.Difficulty;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.craftbukkit.util.Versioning;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;

public class VersionUtil {
    private VersionUtil() {
    }

    public static CompletableFuture<@Nullable World> createNoSaveLevel(WorldCreator creator, Location spawnPos, Difficulty difficulty, Map<String, Object> gamerules, long time) {
        Plugin plugin = TntPlugin.getPlugin();
        String version = Versioning.getCurrentApiVersion();
        return switch (version) {
            case "1.21.11" -> new dev.emortal.tnt.paper_1_21_11.NoSaveLevelCreatorImpl().createLevel(plugin, creator, spawnPos, difficulty, gamerules, time);
            case "26.1", "26.1.1", "26.1.2", "26.2" -> new dev.emortal.tnt.paper_26_2.NoSaveLevelCreatorImpl().createLevel(plugin, creator, spawnPos, difficulty, gamerules, time);
            case "26.3" -> new dev.emortal.tnt.paper_26_3.NoSaveLevelCreatorImpl().createLevel(plugin, creator, spawnPos, difficulty, gamerules, time);
            default -> new dev.emortal.tnt.paper_26_4.NoSaveLevelCreatorImpl().createLevel(plugin, creator, spawnPos, difficulty, gamerules, time);
        };
    }

    public static SharedWorldConfig getSharedWorldConfig() {
        String version = Versioning.getCurrentApiVersion();
        return switch (version) {
            case "1.21.11" -> new dev.emortal.tnt.paper_1_21_11.SharedWorldConfigImpl();
            case "26.1", "26.1.1", "26.1.2", "26.2", "26.3" -> new dev.emortal.tnt.paper_26_3.SharedWorldConfigImpl();
            default -> new dev.emortal.tnt.paper_26_4.SharedWorldConfigImpl();
        };
    }

    public static EntitySerializer getEntitySerializer() {
        String version = Versioning.getCurrentApiVersion();
        return switch (version) {
            case "1.21.11", "26.1", "26.1.1", "26.1.2" -> new dev.emortal.tnt.paper_26_1.EntitySerializerImpl();
            case "26.2", "26.3" -> new dev.emortal.tnt.paper_26_3.EntitySerializerImpl();
            default -> new dev.emortal.tnt.paper_26_4.EntitySerializerImpl();
        };
    }

    public static NmsCompat getNmsCompat() {
        String version = Versioning.getCurrentApiVersion();
        return switch (version) {
            case "1.21.11", "26.1", "26.1.1", "26.1.2", "26.2", "26.3" -> new dev.emortal.tnt.paper_26_3.NmsCompatImpl();
            default -> new dev.emortal.tnt.paper_26_4.NmsCompatImpl();
        };
    }

    public static WorldUnloader getWorldUnloader() {
        WorldUnloader unloader = FoliaUtil.isCanvas()
                ? new dev.emortal.tnt.canvas_26_2.WorldUnloaderImpl()
                : new dev.emortal.tnt.paper_26_3.WorldUnloaderImpl();
        return (plugin, world) -> {
            Path worldFolder = TntGenerator.fromWorld(world) != null ? world.getWorldFolder().toPath() : null;
            return unloader.unloadWorld(plugin, world).thenApply(success -> {
                if (success && worldFolder != null) deleteFolder(worldFolder);
                return success;
            });
        };
    }

    private static void deleteFolder(Path folder) {
        if (!Files.exists(folder)) return;
        try (Stream<Path> paths = Files.walk(folder)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException e) {
                    WorldUnloader.LOGGER.warn("Failed to delete {}", path, e);
                }
            });
        } catch (IOException e) {
            WorldUnloader.LOGGER.warn("Failed to delete world folder {}", folder, e);
        }
    }

}
