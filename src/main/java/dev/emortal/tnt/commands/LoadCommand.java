package dev.emortal.tnt.commands;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import dev.emortal.tnt.Tnt;
import dev.emortal.tnt.TntPlugin;
import dev.emortal.tnt.core.generator.TntGenerator;
import dev.emortal.tnt.core.source.TntSource;
import dev.emortal.tnt.util.WorldFiles;
import dev.emortal.tnt.util.WorldKey;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.World;

import java.io.IOException;
import java.nio.file.Path;

public class LoadCommand extends TntCommand {

    public LoadCommand() {
        super("load", "Load a tnt world from the worlds folder");
    }

    private static int run(CommandContext<CommandSourceStack> ctx) {
        String worldName = ctx.getArgument("world name", String.class);

        loadWorld(ctx, worldName);

        return Command.SINGLE_SUCCESS;
    }

    protected static void loadWorld(CommandContext<CommandSourceStack> ctx, String worldPath) {
        Path rawPath = WorldKey.validatePath(ctx.getSource().getSender(), worldPath);
        if (rawPath == null) return;
        Path path = WorldFiles.find(rawPath);
        if (path == null) {
            ctx.getSource().getSender().sendMessage(Component.text("File '" + rawPath.getFileName() + "' does not exist", NamedTextColor.RED));
            return;
        }

        String newWorldName = WorldKey.getWorldName(path);

        NamespacedKey worldKey = NamespacedKey.fromString(newWorldName, TntPlugin.getPlugin());
        World bukkitWorld = worldKey == null ? null : Bukkit.getWorld(worldKey);
        if (bukkitWorld != null) {
            TntGenerator tntWorld = TntGenerator.fromWorld(bukkitWorld);
            if (tntWorld == null) {
                ctx.getSource().getSender().sendMessage(
                        Component.text()
                                .append(Component.text("Non-tnt world '", NamedTextColor.RED))
                                .append(Component.text(newWorldName, NamedTextColor.RED))
                                .append(Component.text("' already loaded!", NamedTextColor.RED))
                );
            } else {
                ctx.getSource().getSender().sendMessage(
                        Component.text()
                                .append(Component.text("World '", NamedTextColor.RED))
                                .append(Component.text(newWorldName, NamedTextColor.RED))
                                .append(Component.text("' already loaded!", NamedTextColor.RED))
                );
            }
            return;
        }

        TntSource source;
        try {
            source = WorldFiles.openSource(path);
        } catch (IOException e) {
            ctx.getSource().getSender().sendMessage(Component.text("Failed to open world '" + newWorldName + "': " + e.getMessage(), NamedTextColor.RED));
            return;
        }
        loadWorld(ctx, source, newWorldName);
    }

    protected static void loadWorld(CommandContext<CommandSourceStack> ctx, TntSource source, String newWorldName) {
        ctx.getSource().getSender().sendMessage(
                Component.text()
                        .append(Component.text("Loading '", NamedTextColor.GRAY))
                        .append(Component.text(newWorldName, NamedTextColor.GRAY))
                        .append(Component.text("'...", NamedTextColor.GRAY))
        );

        long before = System.nanoTime();

        Tnt.createWorld(source, newWorldName).whenComplete((world, _) -> {
            boolean successful = world != null;
            if (successful) {
                int ms = (int) ((System.nanoTime() - before) / 1_000_000);

                ctx.getSource().getSender().sendMessage(
                        Component.text()
                                .append(Component.text("Loaded '", NamedTextColor.AQUA))
                                .append(Component.text(newWorldName, NamedTextColor.AQUA))
                                .append(Component.text("' in ", NamedTextColor.AQUA))
                                .append(Component.text(ms, NamedTextColor.AQUA))
                                .append(Component.text("ms. ", NamedTextColor.AQUA))
                                .append(Component.text("Click to teleport", NamedTextColor.WHITE, TextDecoration.UNDERLINED)
                                        .clickEvent(ClickEvent.runCommand("/tnt goto " + newWorldName))
                                        .hoverEvent(HoverEvent.showText(Component.text()
                                                .append(Component.text("Click to run ", NamedTextColor.AQUA))
                                                .append(Component.text("/tnt goto " + newWorldName)))))
                );
            } else {
                ctx.getSource().getSender().sendMessage(
                        Component.text()
                                .append(Component.text("Failed to load world '", NamedTextColor.RED))
                                .append(Component.text(newWorldName, NamedTextColor.RED))
                                .append(Component.text("'", NamedTextColor.RED))
                );
            }
        });
    }

    @Override
    protected int executeDefault(CommandContext<CommandSourceStack> ctx) {
        ctx.getSource().getSender().sendMessage(
                Component.text()
                        .append(Component.text("Usage: /tnt load <worldname>", NamedTextColor.RED))
        );
        return Command.SINGLE_SUCCESS;
    }

    @Override
    protected void addToBuilder(LiteralArgumentBuilder<CommandSourceStack> builder) {
        builder.then(createFileWorldNameArgument(true)
                .executes(LoadCommand::run));
    }
}
