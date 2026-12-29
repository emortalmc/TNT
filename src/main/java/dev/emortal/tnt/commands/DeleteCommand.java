package dev.emortal.tnt.commands;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import dev.emortal.tnt.core.generator.TntGenerator;
import dev.emortal.tnt.util.WorldKey;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.minecraft.resources.Identifier;
import org.bukkit.World;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class DeleteCommand extends TntCommand {

    private static final Logger LOGGER = LoggerFactory.getLogger(DeleteCommand.class);

    public DeleteCommand() {
        super("delete", "Delete a tnt world");
    }

    private static int run(CommandContext<CommandSourceStack> ctx) {
        Identifier worldId = ctx.getArgument("world name", Identifier.class);

        World world = WorldKey.getWorld(worldId);
        if (world == null) {
            ctx.getSource().getSender().sendMessage(
                    Component.text()
                            .append(Component.text("'", NamedTextColor.RED))
                            .append(Component.text(worldId.getPath(), NamedTextColor.RED))
                            .append(Component.text("' does not exist", NamedTextColor.RED))
            );
            return Command.SINGLE_SUCCESS;
        }

        deleteWorld(ctx, world);

        return Command.SINGLE_SUCCESS;
    }

    private static int confirmMessage(CommandContext<CommandSourceStack> ctx) {
        Identifier worldId = ctx.getArgument("world name", Identifier.class);

        World world = WorldKey.getWorld(worldId);
        if (world == null) {
            ctx.getSource().getSender().sendMessage(
                    Component.text()
                            .append(Component.text("'", NamedTextColor.RED))
                            .append(Component.text(worldId.getPath(), NamedTextColor.RED))
                            .append(Component.text("' does not exist", NamedTextColor.RED))
            );
            return Command.SINGLE_SUCCESS;
        }
        TntGenerator generator = TntGenerator.fromWorld(world);
        if (generator == null) {
            ctx.getSource().getSender().sendMessage(
                    Component.text()
                            .append(Component.text("Not deleting non-tnt world '", NamedTextColor.RED))
                            .append(Component.text(world.getKey().getKey(), NamedTextColor.RED))
                            .append(Component.text("'", NamedTextColor.RED))
            );
            return Command.SINGLE_SUCCESS;
        }

        ctx.getSource().getSender().sendMessage(
                Component.text()
                        .append(Component.text("Confirm deleting ", NamedTextColor.AQUA))
                        .append(Component.text("'", NamedTextColor.AQUA))
                        .append(Component.text(worldId.getPath(), NamedTextColor.AQUA))
                        .append(Component.text("'? ", NamedTextColor.AQUA))
                        .append(Component.text("CONFIRM", NamedTextColor.GREEN, TextDecoration.UNDERLINED)
                                .clickEvent(ClickEvent.runCommand("/tnt delete " + worldId.getPath() + " confirm")))
        );

        return Command.SINGLE_SUCCESS;
    }

    private static void deleteWorld(CommandContext<CommandSourceStack> ctx, World world) {
        TntGenerator generator = TntGenerator.fromWorld(world);
        if (generator == null) {
            ctx.getSource().getSender().sendMessage(
                    Component.text()
                            .append(Component.text("Not deleting non-tnt world '", NamedTextColor.RED))
                            .append(Component.text(world.getKey().getKey(), NamedTextColor.RED))
                            .append(Component.text("'", NamedTextColor.RED))
            );
            return;
        }
        if (generator.getSource() == null) {
            ctx.getSource().getSender().sendMessage(Component.text("No source is defined for this world", NamedTextColor.RED));
            return;
        }

        try {
            generator.getSource().delete();
        } catch (UnsupportedOperationException _) {
            ctx.getSource().getSender().sendMessage(Component.text("This world's source does not support deleting", NamedTextColor.RED));
            return;
        } catch (Exception e) {
            ctx.getSource().getSender().sendMessage(Component.text("Failed to delete world", NamedTextColor.RED));
            LOGGER.error("Failed to delete world: " + world.getKey().getKey(), e);
            return;
        }

        ctx.getSource().getSender().sendMessage(
                Component.text()
                        .append(Component.text("Deleted '", NamedTextColor.AQUA))
                        .append(Component.text(world.getKey().getKey(), NamedTextColor.AQUA))
                        .append(Component.text("'!", NamedTextColor.AQUA))
        );

        UnloadCommand.bukkitUnload(ctx, world);
    }

    @Override
    protected int executeDefault(CommandContext<CommandSourceStack> ctx) {
        ctx.getSource().getSender().sendMessage(
                Component.text()
                        .append(Component.text("Usage: /tnt delete <worldname>", NamedTextColor.RED))
        );
        return Command.SINGLE_SUCCESS;
    }

    @Override
    protected void addToBuilder(LiteralArgumentBuilder<CommandSourceStack> builder) {
        builder.then(createWorldNameArgument(true)
                .executes(DeleteCommand::confirmMessage)
                .then(Commands.literal("confirm")
                    .executes(DeleteCommand::run)));
    }
}
