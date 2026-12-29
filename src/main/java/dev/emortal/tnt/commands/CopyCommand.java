package dev.emortal.tnt.commands;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import dev.emortal.tnt.Tnt;
import dev.emortal.tnt.core.generator.TntGenerator;
import dev.emortal.tnt.core.source.DirectoryTntSource;
import dev.emortal.tnt.core.source.FileTntSource;
import dev.emortal.tnt.core.source.RegionalTntSource;
import dev.emortal.tnt.core.source.TntSource;
import dev.emortal.tnt.util.WorldFiles;
import dev.emortal.tnt.util.WorldKey;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.minecraft.resources.Identifier;
import org.bukkit.World;
import org.bukkit.command.CommandSender;

import java.nio.file.Files;
import java.nio.file.Path;

public class CopyCommand extends TntCommand {

    public CopyCommand() {
        super("copy", "Save then copy a tnt world");
    }

    public static int run(CommandContext<CommandSourceStack> ctx) {
        CommandSender sender = ctx.getSource().getSender();

        Identifier worldId = ctx.getArgument("world name", Identifier.class);
        String newWorldPath = ctx.getArgument("new world path", String.class);

        Path path = WorldKey.validatePath(sender, newWorldPath);
        if (path == null) return Command.SINGLE_SUCCESS;
        if (Files.exists(path)) {
            sender.sendMessage(Component.text("File '" + path.getFileName() + "' already exists", NamedTextColor.RED));
            return Command.SINGLE_SUCCESS;
        }

        String newWorldName = WorldKey.getWorldName(path);

        World bukkitWorld = WorldKey.getWorld(worldId);
        if (bukkitWorld == null) {
            ctx.getSource().getSender().sendMessage(
                    Component.text()
                            .append(Component.text("'", NamedTextColor.RED))
                            .append(Component.text(worldId.getPath(), NamedTextColor.RED))
                            .append(Component.text("' does not exist", NamedTextColor.RED))
            );
            return Command.SINGLE_SUCCESS;
        }

        TntGenerator tntGenerator = TntGenerator.fromWorld(bukkitWorld);
        if (tntGenerator == null) {
            ctx.getSource().getSender().sendMessage(
                    Component.text()
                            .append(Component.text("'", NamedTextColor.RED))
                            .append(Component.text(worldId.getPath(), NamedTextColor.RED))
                            .append(Component.text("' is not a tnt world", NamedTextColor.RED))
            );
            return Command.SINGLE_SUCCESS;
        }

        TntSource source = tntGenerator.getSource();
        if (source == null) {
            sender.sendMessage(Component.text("No source defined for this world", NamedTextColor.RED));
            return Command.SINGLE_SUCCESS;
        }

        SaveCommand.saveWorld(ctx, worldId).thenAccept(success -> {
            if (!success) {
                sender.sendMessage(Component.text("Failed to save world before copying", NamedTextColor.RED));
                return;
            }

            sender.sendMessage(
                    Component.text()
                            .append(Component.text("Creating '", NamedTextColor.GRAY))
                            .append(Component.text(newWorldName, NamedTextColor.GRAY))
                            .append(Component.text("'...", NamedTextColor.GRAY))
            );

            Tnt.createWorld(source, newWorldName).thenAccept(world -> {
                if (world == null) {
                    sender.sendMessage(Component.text("Failed to copy world", NamedTextColor.RED));
                    return;
                }

                TntGenerator generator = TntGenerator.fromWorld(world);
                if (generator != null) {
                    TntSource copyTarget = source instanceof RegionalTntSource reg
                            ? new DirectoryTntSource(path, reg.regionShift())
                            : new FileTntSource(path);
                    generator.setSource(copyTarget); // change source to the path so it can be saved/autosaved properly
                }

                sender.sendMessage(
                        Component.text()
                                .append(Component.text("Copied '", NamedTextColor.AQUA))
                                .append(Component.text(worldId.getPath(), NamedTextColor.AQUA))
                                .append(Component.text("' to '", NamedTextColor.AQUA))
                                .append(Component.text(newWorldName, NamedTextColor.AQUA))
                                .append(Component.text("'. ", NamedTextColor.AQUA))
                                .append(Component.text("Click to teleport", NamedTextColor.WHITE, TextDecoration.UNDERLINED)
                                        .clickEvent(ClickEvent.runCommand("/tnt goto " + world.getKey()))
                                        .hoverEvent(HoverEvent.showText(Component.text()
                                                .append(Component.text("Click to run ", NamedTextColor.AQUA))
                                                .append(Component.text("/tnt goto " + world.getKey())))))
                );
            });
        });

        return Command.SINGLE_SUCCESS;
    }

    @Override
    protected int executeDefault(CommandContext<CommandSourceStack> ctx) {
        ctx.getSource().getSender().sendMessage(
                Component.text()
                        .append(Component.text("Usage: /tnt copy <world name> <new world path> to copy a tnt world\nNote: the world will be saved before copying", NamedTextColor.RED))
        );
        return Command.SINGLE_SUCCESS;
    }

    @Override
    protected void addToBuilder(LiteralArgumentBuilder<CommandSourceStack> builder) {
        builder.then(createWorldNameArgument(true)
                .then(Commands.argument("new world path", StringArgumentType.greedyString())
                        .suggests((_, s) -> {
                            if (s.getRemaining().contains(".")) return s.buildFuture();
                            s.suggest(s.getRemaining() + WorldFiles.EXTENSION);
                            return s.buildFuture();
                        })
                        .executes(CopyCommand::run)));
    }
}
