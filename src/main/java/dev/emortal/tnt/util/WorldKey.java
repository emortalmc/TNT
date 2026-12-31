package dev.emortal.tnt.util;

import dev.emortal.tnt.TntPlugin;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.minecraft.resources.Identifier;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.jetbrains.annotations.Nullable;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;

public class WorldKey {

    public static String getWorldName(Path path) {
        Path worldsFolder = TntPlugin.getWorldsPath();
        return WorldFiles.stripExtension(worldsFolder.toAbsolutePath().relativize(path.toAbsolutePath()).toString())
                .replace(" ", "_")
                .toLowerCase();
    }

    /**
     * Gets a bukkit world by first trying Tnt's namespace, then Minecraft's namespace
     * @param worldName The name of the world
     * @return null if no world found
     */
    public static @Nullable World getWorld(String worldName) {
        worldName = WorldFiles.stripExtension(worldName)
                .replace(" ", "_")
                .toLowerCase();

        // try tnt namespace
        NamespacedKey worldKey = NamespacedKey.fromString(worldName, TntPlugin.getPlugin());
        if (worldKey == null) return null;
        World world = Bukkit.getWorld(worldKey);
        if (world != null) return world;

        // try minecraft namespace
        worldKey = NamespacedKey.fromString(worldName);
        if (worldKey == null) return null;
        world = Bukkit.getWorld(worldKey);
        return world;
    }

    public static @Nullable World getWorld(Identifier id) {
        NamespacedKey worldKey;
        World world;

        if (id.getNamespace().equals(Identifier.DEFAULT_NAMESPACE)) {
            // try tnt namespace
            worldKey = NamespacedKey.fromString(id.getPath(), TntPlugin.getPlugin());
            if (worldKey == null) return null;
            world = Bukkit.getWorld(worldKey);
            if (world != null) return world;
        }

        worldKey = new NamespacedKey(id.getNamespace(), id.getPath());
        world = Bukkit.getWorld(worldKey);
        return world;
    }

    public static boolean isOutsideWorldsFolder(Path path) {
        Path worldsFolder = TntPlugin.getWorldsPath().toAbsolutePath().normalize();
        Path normalized = path.toAbsolutePath().normalize();
        if (!normalized.startsWith(worldsFolder)) {
            return true;
        }
        try {
            Path realRoot = worldsFolder.toRealPath();
            // Walk up to the nearest existing ancestor to catch symlinks pointing outside worldsFolder
            Path check = normalized;
            while (check != null && !java.nio.file.Files.exists(check)) {
                check = check.getParent();
            }
            if (check != null && !check.toRealPath().startsWith(realRoot)) {
                return true;
            }
        } catch (java.io.IOException _) {
            return true;
        }
        return false;
    }

    public static boolean isWorldsFolderRoot(Path path) {
        return path.toAbsolutePath().normalize().equals(TntPlugin.getWorldsPath().toAbsolutePath().normalize());
    }

    public static @Nullable Path validatePath(CommandSender sender, String userPath) {
        Path worldsFolder = TntPlugin.getWorldsPath();
        Path path;
        try {
            path = worldsFolder.resolve(userPath);
        } catch (InvalidPathException _) {
            sender.sendMessage(Component.text("Invalid path", NamedTextColor.RED));
            return null;
        }

        if (isOutsideWorldsFolder(path) || isWorldsFolderRoot(path)) {
            sender.sendMessage(Component.text("Outside of worlds folder", NamedTextColor.RED));
            return null;
        }

        return path;
    }

}
