package dev.emortal.tnt.util;

import dev.emortal.tnt.core.source.DirectoryTntSource;
import dev.emortal.tnt.core.source.FileTntSource;
import dev.emortal.tnt.core.source.TntSource;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;

public final class WorldFiles {
    public static final String EXTENSION = ".tnt";

    private WorldFiles() {
    }

    /** True for either a single-file {@code *.tnt} world or a regional world directory containing {@code world.tntmeta} */
    public static boolean isWorld(Path path) {
        if (DirectoryTntSource.isRegionalWorld(path)) return true;
        return !Files.isDirectory(path) && path.getFileName().toString().endsWith(EXTENSION);
    }

    /** Finds a single-file {@code .tnt} world or regional world directory, whether or not the path has {@code .tnt} */
    public static @Nullable Path find(Path path) {
        if (Files.exists(path) && isWorld(path)) return path;
        Path withExtension = path.resolveSibling(path.getFileName() + EXTENSION);
        return Files.isRegularFile(withExtension) ? withExtension : null;
    }

    /** Opens either a {@link DirectoryTntSource} (regional directory) or {@link FileTntSource} (single {@code .tnt} file) */
    public static TntSource openSource(Path path) throws IOException {
        if (DirectoryTntSource.isRegionalWorld(path)) {
            return DirectoryTntSource.openExisting(path);
        }
        return new FileTntSource(path);
    }

    /** Walks {@code root} up to {@code maxDepth} for worlds, without descending into regional world directories */
    public static List<Path> listWorlds(Path root, int maxDepth) throws IOException {
        List<Path> result = new ArrayList<>();
        if (!Files.isDirectory(root)) return result;
        Files.walkFileTree(root, EnumSet.of(FileVisitOption.FOLLOW_LINKS), maxDepth, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (!dir.equals(root) && DirectoryTntSource.isRegionalWorld(dir)) {
                    result.add(dir);
                    return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (file.getFileName().toString().endsWith(EXTENSION)) {
                    result.add(file);
                }
                return FileVisitResult.CONTINUE;
            }
        });
        return result;
    }

    public static String stripExtension(String name) {
        return name.endsWith(EXTENSION) ? name.substring(0, name.length() - EXTENSION.length()) : name;
    }
}
