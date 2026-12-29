package dev.emortal.tnt.commands;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import dev.emortal.tnt.Tnt;
import dev.emortal.tnt.TntPlugin;
import dev.emortal.tnt.core.generator.TntGenerator;
import dev.emortal.tnt.util.WorldKey;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.minecraft.resources.Identifier;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CompletableFuture;

public class SaveCommand extends TntCommand {

    private static final Logger LOGGER = LoggerFactory.getLogger(SaveCommand.class);

    public SaveCommand() {
        super("save", "Save the tnt world");
    }

    protected static CompletableFuture<Boolean> saveWorld(CommandContext<CommandSourceStack> ctx, Identifier worldId) {
        CommandSender sender = ctx.getSource().getSender();

        World bukkitWorld = WorldKey.getWorld(worldId);
        if (bukkitWorld == null) {
            sender.sendMessage(
                    Component.text()
                            .append(Component.text("World '", NamedTextColor.RED))
                            .append(Component.text(worldId.getPath(), NamedTextColor.RED))
                            .append(Component.text("' does not exist!", NamedTextColor.RED))
            );
            return CompletableFuture.completedFuture(false);
        }

        TntGenerator tntGenerator = TntGenerator.fromWorld(bukkitWorld);
        if (tntGenerator == null) {
            sender.sendMessage(
                    Component.text()
                            .append(Component.text("World '", NamedTextColor.RED))
                            .append(Component.text(worldId.getPath(), NamedTextColor.RED))
                            .append(Component.text("' is not a tnt world!", NamedTextColor.RED))
            );
            return CompletableFuture.completedFuture(false);
        }

        sender.sendMessage(
                Component.text()
                        .append(Component.text("Saving '", NamedTextColor.GRAY))
                        .append(Component.text(worldId.getPath(), NamedTextColor.GRAY))
                        .append(Component.text("'...", NamedTextColor.GRAY))
        );

        long before = System.nanoTime();

        Bukkit.getGlobalRegionScheduler().execute(TntPlugin.getPlugin(), () -> {
            Tnt.updateConfig(bukkitWorld, bukkitWorld.getKey().getKey()); // config should only be updated synchronously
        });

        return Tnt.saveWorld(bukkitWorld).thenApply(_ -> {
            int ms = (int) ((System.nanoTime() - before) / 1_000_000);
            sender.sendMessage(
                    Component.text()
                            .append(Component.text("Saved '", NamedTextColor.AQUA))
                            .append(Component.text(worldId.getPath(), NamedTextColor.AQUA))
                            .append(Component.text("' in ", NamedTextColor.AQUA))
                            .append(Component.text(ms, NamedTextColor.AQUA))
                            .append(Component.text("ms", NamedTextColor.AQUA))
            );

            return true;
        }).exceptionally(e -> {
            String errorMsg = String.format("Failed to save '%s'. Check the console for details.", bukkitWorld.getKey().getKey());
            LOGGER.error(errorMsg, e);
            sender.sendMessage(Component.text(errorMsg, NamedTextColor.RED));
            return false;
        });
    }

    private static int run(CommandContext<CommandSourceStack> ctx) {
        Identifier worldId = ctx.getArgument("world name", Identifier.class);
        saveWorld(ctx, worldId);
        return Command.SINGLE_SUCCESS;
    }

    @Override
    protected int executeDefault(CommandContext<CommandSourceStack> ctx) {
        ctx.getSource().getSender().sendMessage(
                Component.text()
                        .append(Component.text("Usage: /tnt save <worldname>", NamedTextColor.RED))
        );
        return Command.SINGLE_SUCCESS;
    }

    @Override
    protected void addToBuilder(LiteralArgumentBuilder<CommandSourceStack> builder) {
        builder.then(createWorldNameArgument(true)
                .executes(SaveCommand::run));
    }
}
