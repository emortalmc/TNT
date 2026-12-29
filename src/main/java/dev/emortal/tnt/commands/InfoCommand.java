package dev.emortal.tnt.commands;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import dev.emortal.tnt.TntPlugin;
import dev.emortal.tnt.core.generator.TntGenerator;
import dev.emortal.tnt.util.WorldKey;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.minecraft.resources.Identifier;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

public class InfoCommand extends TntCommand {

    public InfoCommand() {
        super("info", "Get info for a tnt world");
    }

    protected static int printInfo(CommandContext<CommandSourceStack> ctx, Identifier worldId) {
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

        Bukkit.getGlobalRegionScheduler().execute(TntPlugin.getPlugin(), () -> {
            Component infoComponent = tntGenerator.getInfoComponent(bukkitWorld);
            ctx.getSource().getSender().sendMessage(infoComponent);
        });

        return Command.SINGLE_SUCCESS;
    }

    @Override
    protected int executeDefault(CommandContext<CommandSourceStack> ctx) {
        CommandSender sender = ctx.getSource().getSender();
        if (!(sender instanceof Player player)) {
            ctx.getSource().getSender().sendMessage(
                    Component.text()
                            .append(Component.text("Usage: /tnt info (while in a tnt world)", NamedTextColor.RED))
            );
            return Command.SINGLE_SUCCESS;
        }

        NamespacedKey worldKey = player.getWorld().getKey();
        return printInfo(ctx, Identifier.fromNamespaceAndPath(worldKey.namespace(), worldKey.getKey()));
    }

    private static int executeArgument(CommandContext<CommandSourceStack> ctx) {
        Identifier worldId = ctx.getArgument("world name", Identifier.class);
        return printInfo(ctx, worldId);
    }

    @Override
    protected void addToBuilder(LiteralArgumentBuilder<CommandSourceStack> builder) {
        builder.then(createWorldNameArgument(true)
                .executes(InfoCommand::executeArgument));
    }
}
