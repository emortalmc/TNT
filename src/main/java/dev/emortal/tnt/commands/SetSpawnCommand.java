package dev.emortal.tnt.commands;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import dev.emortal.tnt.TntPlugin;
import dev.emortal.tnt.core.config.Config;
import dev.emortal.tnt.core.generator.TntGenerator;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;

public class SetSpawnCommand extends TntCommand {

    public SetSpawnCommand() {
        super("setspawn", "Set the spawn of the current tnt world");
    }

    private int execute(CommandContext<CommandSourceStack> ctx, boolean rounded) {
        CommandSender sender = ctx.getSource().getSender();
        if (!(sender instanceof Player player)) {
            ctx.getSource().getSender().sendMessage(
                    Component.text()
                            .append(Component.text("Usage: /tnt setspawn (while in a tnt world)", NamedTextColor.RED))
            );
            return Command.SINGLE_SUCCESS;
        }

        World bukkitWorld = player.getWorld();

        TntGenerator tntGenerator = TntGenerator.fromWorld(bukkitWorld);
        if (tntGenerator == null) {
            ctx.getSource().getSender().sendMessage(
                    Component.text()
                            .append(Component.text("World '", NamedTextColor.RED))
                            .append(Component.text(bukkitWorld.getName(), NamedTextColor.RED))
                            .append(Component.text("' is not a tnt world!", NamedTextColor.RED))
            );
            return Command.SINGLE_SUCCESS;
        }

        Bukkit.getGlobalRegionScheduler().execute(TntPlugin.getPlugin(), () -> {
            FileConfiguration fileConfig = TntPlugin.getPlugin().getConfig();
            Config config = Config.readFromConfig(fileConfig, bukkitWorld);

            Location spawnPos = player.getLocation().clone();
            if (rounded) {
                spawnPos = player.getLocation().toBlockLocation();
                spawnPos.setYaw(Math.round(spawnPos.getYaw()));
                spawnPos.setPitch(Math.round(spawnPos.getPitch()));
            }

            Config newConfig = config.toBuilder().spawn(spawnPos).build();

            Config.writeToConfig(TntPlugin.getConfigPath(), TntPlugin.getPlugin().getConfig(), bukkitWorld.getKey().getKey(), newConfig);

            bukkitWorld.setSpawnLocation(spawnPos);

            ctx.getSource().getSender().sendMessage(
                    Component.text()
                            .append(Component.text("Set spawn for ", NamedTextColor.AQUA))
                            .append(Component.text(bukkitWorld.getName(), NamedTextColor.AQUA))
                            .append(Component.text(" to ", NamedTextColor.AQUA))
                            .append(Component.text(newConfig.spawnString(), NamedTextColor.AQUA))
            );
        });

        return Command.SINGLE_SUCCESS;
    }

    @Override
    protected int executeDefault(CommandContext<CommandSourceStack> ctx) {
        return execute(ctx, false);
    }

    @Override
    protected void addToBuilder(LiteralArgumentBuilder<CommandSourceStack> builder) {
        builder.then(Commands.literal("rounded")
                .executes(ctx -> execute(ctx, true)));
    }
}
