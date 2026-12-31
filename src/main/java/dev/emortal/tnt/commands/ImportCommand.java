package dev.emortal.tnt.commands;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import dev.emortal.tnt.TntPlugin;
import dev.emortal.tnt.core.config.Config;
import dev.emortal.tnt.core.format.PolarConverter;
import dev.emortal.tnt.core.source.DirectoryTntSource;
import dev.emortal.tnt.core.util.TaskFutures;
import dev.emortal.tnt.util.WorldFiles;
import dev.emortal.tnt.util.WorldKey;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;

public class ImportCommand extends TntCommand {

    private static final Logger LOGGER = LoggerFactory.getLogger(ImportCommand.class);

    public ImportCommand() {
        super("import", "Import .polar world(s) from PolarPaper into TNT");
    }

    private static Path polarWorldsPath() {
        Path plugins = TntPlugin.getPlugin().getDataPath().getParent();
        Path lower = plugins.resolve("polarpaper").resolve("worlds");
        if (Files.isDirectory(lower)) return lower;
        Path camel = plugins.resolve("PolarPaper").resolve("worlds");
        return Files.isDirectory(camel) ? camel : lower;
    }

    /** Names of loaded worlds in TNT's namespace. Importing over one would be undone by its next save */
    private static Set<String> loadedWorldNames() {
        String namespace = new NamespacedKey(TntPlugin.getPlugin(), "import").getNamespace();
        Set<String> names = new HashSet<>();
        for (World world : Bukkit.getWorlds()) {
            if (world.getKey().getNamespace().equals(namespace)) names.add(world.getKey().getKey());
        }
        return names;
    }

    /** True if a regional world directory has the same name as this {@code .tnt} file */
    private static boolean hasRegionalWorld(Path target) {
        return DirectoryTntSource.isRegionalWorld(
                target.resolveSibling(WorldFiles.stripExtension(target.getFileName().toString())));
    }

    private static int importAll(CommandContext<CommandSourceStack> ctx, boolean overwrite) {
        CommandSender sender = ctx.getSource().getSender();
        Path polarDir = polarWorldsPath();
        Path tntDir = TntPlugin.getWorldsPath();

        if (!Files.isDirectory(polarDir)) {
            sender.sendMessage(Component.text("PolarPaper worlds folder not found at " + polarDir, NamedTextColor.RED));
            return Command.SINGLE_SUCCESS;
        }

        Config defaults = Config.getDefaultConfig(TntPlugin.getPlugin().getConfig());
        Set<String> loaded = loadedWorldNames();
        sender.sendMessage(Component.text("Importing all .polar worlds from PolarPaper...", NamedTextColor.GRAY));
        long before = System.nanoTime();

        CompletableFuture.runAsync(() -> {
            try {
                PolarConverter.BatchResult res = PolarConverter.convertDirectory(
                        polarDir, tntDir, defaults.compression(), defaults.compressionLevel(),
                        defaults.resolveGroupSize(), overwrite,
                        target -> loaded.contains(WorldKey.getWorldName(target)) || hasRegionalWorld(target));
                long ms = (System.nanoTime() - before) / 1_000_000L;
                sender.sendMessage(Component.text(String.format(Locale.ROOT,
                        "Imported %d world(s) (%d skipped, %d failed): %s -> %s in %dms",
                        res.converted(), res.skipped(), res.failed(),
                        formatBytes(res.inputBytes()), formatBytes(res.outputBytes()), ms),
                        res.failed() == 0 ? NamedTextColor.AQUA : NamedTextColor.YELLOW));
                for (String err : res.errors()) {
                    sender.sendMessage(Component.text("  Failed: " + err, NamedTextColor.RED));
                }
            } catch (IOException e) {
                LOGGER.error("Failed to import PolarPaper worlds", e);
                sender.sendMessage(Component.text("Failed to import PolarPaper worlds: " + e.getMessage(), NamedTextColor.RED));
            }
        }, TaskFutures.VIRTUAL_THREAD_EXECUTOR);

        return Command.SINGLE_SUCCESS;
    }

    private static int importSingle(CommandContext<CommandSourceStack> ctx, String fileArg) {
        CommandSender sender = ctx.getSource().getSender();
        String fileName = fileArg.endsWith(".polar") ? fileArg : fileArg + ".polar";
        Path polarDir = polarWorldsPath().toAbsolutePath().normalize();
        Path tntDir = TntPlugin.getWorldsPath().toAbsolutePath().normalize();

        Path source;
        try {
            Path inPolar = polarDir.resolve(fileName).toAbsolutePath().normalize();
            Path inTnt = tntDir.resolve(fileName).toAbsolutePath().normalize();
            if (inPolar.startsWith(polarDir) && !inPolar.equals(polarDir) && Files.isRegularFile(inPolar)) {
                source = inPolar;
            } else if (inTnt.startsWith(tntDir) && !inTnt.equals(tntDir) && Files.isRegularFile(inTnt)) {
                source = inTnt;
            } else {
                sender.sendMessage(Component.text("Polar file '" + fileName + "' not found in PolarPaper/worlds or TNT/worlds", NamedTextColor.RED));
                return Command.SINGLE_SUCCESS;
            }
        } catch (InvalidPathException _) {
            sender.sendMessage(Component.text("Invalid path", NamedTextColor.RED));
            return Command.SINGLE_SUCCESS;
        }

        String relName = fileName.substring(0, fileName.length() - ".polar".length());
        Path target = WorldKey.validatePath(sender, relName + ".tnt");
        if (target == null) return Command.SINGLE_SUCCESS;
        if (loadedWorldNames().contains(WorldKey.getWorldName(target))) {
            sender.sendMessage(Component.text("World '" + relName + "' is already loaded!", NamedTextColor.RED));
            return Command.SINGLE_SUCCESS;
        }
        if (Files.exists(target) || hasRegionalWorld(target)) {
            sender.sendMessage(Component.text("World '" + relName + "' already exists", NamedTextColor.RED));
            return Command.SINGLE_SUCCESS;
        }

        Config cfg = Config.readFromConfig(TntPlugin.getPlugin().getConfig(), relName);
        sender.sendMessage(Component.text("Importing '" + fileName + "'...", NamedTextColor.GRAY));
        long before = System.nanoTime();

        CompletableFuture.runAsync(() -> {
            try {
                long beforeSize = Files.size(source);
                PolarConverter.polarToTnt(source, target, cfg.compression(), cfg.compressionLevel(), cfg.resolveGroupSize());
                long afterSize = Files.size(target);
                long ms = (System.nanoTime() - before) / 1_000_000L;
                sender.sendMessage(
                        Component.text(String.format(Locale.ROOT,
                                "Imported '%s' (%s -> %s) in %dms. ",
                                relName, formatBytes(beforeSize), formatBytes(afterSize), ms), NamedTextColor.AQUA)
                                .append(Component.text("Click to load", NamedTextColor.WHITE, TextDecoration.UNDERLINED)
                                        .clickEvent(ClickEvent.runCommand("/tnt load " + relName))
                                        .hoverEvent(HoverEvent.showText(Component.text("Click to run /tnt load " + relName, NamedTextColor.AQUA))))
                );
            } catch (Throwable e) {
                LOGGER.error("Failed to import '{}'", fileName, e);
                sender.sendMessage(Component.text("Failed to import '" + fileName + "': " + e.getMessage(), NamedTextColor.RED));
            }
        }, TaskFutures.VIRTUAL_THREAD_EXECUTOR);

        return Command.SINGLE_SUCCESS;
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        return String.format(Locale.ROOT, "%.2f MB", bytes / (1024.0 * 1024.0));
    }

    @Override
    protected int executeDefault(CommandContext<CommandSourceStack> ctx) {
        ctx.getSource().getSender().sendMessage(
                Component.text("Usage: /tnt import <all [overwrite] | world.polar>", NamedTextColor.RED)
        );
        return Command.SINGLE_SUCCESS;
    }

    @Override
    protected void addToBuilder(LiteralArgumentBuilder<CommandSourceStack> builder) {
        builder.then(Commands.literal("all")
                        .executes(ctx -> importAll(ctx, false))
                        .then(Commands.argument("overwrite", BoolArgumentType.bool())
                                .executes(ctx -> importAll(ctx, ctx.getArgument("overwrite", Boolean.class)))))
                .then(Commands.argument("file", StringArgumentType.greedyString())
                        .suggests((_, s) -> {
                            Path polarDir = polarWorldsPath();
                            if (Files.isDirectory(polarDir)) {
                                try (Stream<Path> list = Files.list(polarDir)) {
                                    list.forEach(p -> {
                                        String name = p.getFileName().toString();
                                        if (name.endsWith(".polar") && name.toLowerCase(Locale.ROOT).startsWith(s.getRemainingLowerCase())) {
                                            s.suggest(name);
                                        }
                                    });
                                } catch (IOException _) {
                                }
                            }
                            return s.buildFuture();
                        })
                        .executes(ctx -> importSingle(ctx, ctx.getArgument("file", String.class))));
    }
}
