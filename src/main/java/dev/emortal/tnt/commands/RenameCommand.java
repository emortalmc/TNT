package dev.emortal.tnt.commands;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import dev.emortal.tnt.core.generator.TntGenerator;
import dev.emortal.tnt.util.WorldKey;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.World;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

public class RenameCommand extends TntCommand {

    private static final Logger LOGGER = LoggerFactory.getLogger(RenameCommand.class);

    public RenameCommand() {
        super("rename", "Rename a tnt world in the worlds folder");
    }

    private static int run(CommandContext<CommandSourceStack> ctx) {
        String worldPath = ctx.getArgument("world name", String.class);
        Path path = WorldKey.validatePath(ctx.getSource().getSender(), worldPath);
        if (path == null) return Command.SINGLE_SUCCESS;
        if (!Files.exists(path)) {
            ctx.getSource().getSender().sendMessage(Component.text("File '" + path.getFileName() + "' does not exist", NamedTextColor.RED));
            return Command.SINGLE_SUCCESS;
        }

        String oldName = WorldKey.getWorldName(path);
        String newWorldName = ctx.getArgument("new world name", String.class);
        Path newPath = WorldKey.validatePath(ctx.getSource().getSender(), newWorldName);
        if (newPath == null) return Command.SINGLE_SUCCESS;
        if (Files.exists(newPath)) {
            ctx.getSource().getSender().sendMessage(Component.text("File '" + newPath.getFileName() + "' already exists", NamedTextColor.RED));
            return Command.SINGLE_SUCCESS;
        }

        World bukkitWorld = WorldKey.getWorld(oldName);
        if (bukkitWorld != null) {
            TntGenerator tntGenerator = TntGenerator.fromWorld(bukkitWorld);
            if (tntGenerator == null) {
                ctx.getSource().getSender().sendMessage(
                        Component.text()
                                .append(Component.text("Not renaming non-tnt world '", NamedTextColor.RED))
                                .append(Component.text(bukkitWorld.getWorldPath().toString(), NamedTextColor.RED))
                                .append(Component.text("'", NamedTextColor.RED))
                );
            } else {
                UnloadCommand.bukkitUnload(ctx, bukkitWorld).thenAccept(success -> {
                    if (success) {
                        renameWorld(ctx, path, oldName, newWorldName);
                    }
                });
            }
            return Command.SINGLE_SUCCESS;
        }

        renameWorld(ctx, path, oldName, newWorldName);

        return Command.SINGLE_SUCCESS;
    }

    private static void renameWorld(CommandContext<CommandSourceStack> ctx, Path worldPath, String oldName, String newName) {
        Path newPath = WorldKey.validatePath(ctx.getSource().getSender(), newName);
        if (newPath == null) return;
        if (Files.exists(newPath)) {
            ctx.getSource().getSender().sendMessage(Component.text("File '" + newPath.getFileName() + "' already exists", NamedTextColor.RED));
            return;
        }

        try {
            Files.move(worldPath, newPath);

            ctx.getSource().getSender().sendMessage(
                    Component.text()
                            .append(Component.text("Renamed '", NamedTextColor.AQUA))
                            .append(Component.text(oldName, NamedTextColor.AQUA))
                            .append(Component.text("' to '", NamedTextColor.AQUA))
                            .append(Component.text(newName, NamedTextColor.AQUA))
                            .append(Component.text("'!", NamedTextColor.AQUA))
            );
        } catch (IOException e) {
            LOGGER.error("Failed to rename world: " + oldName, e);

            ctx.getSource().getSender().sendMessage(
                    Component.text()
                            .append(Component.text("Failed to rename '", NamedTextColor.RED))
                            .append(Component.text(oldName, NamedTextColor.RED))
                            .append(Component.text("'", NamedTextColor.RED))
            );
        }
    }

    @Override
    protected int executeDefault(CommandContext<CommandSourceStack> ctx) {
        ctx.getSource().getSender().sendMessage(
                Component.text()
                        .append(Component.text("Usage: /tnt rename <worldname>", NamedTextColor.RED))
        );
        return Command.SINGLE_SUCCESS;
    }

    @Override
    protected void addToBuilder(LiteralArgumentBuilder<CommandSourceStack> builder) {
        builder.then(createFileWorldNameArgument(false)
                .then(Commands.argument("new world name", StringArgumentType.greedyString())
                        .executes(RenameCommand::run)));
    }
}
