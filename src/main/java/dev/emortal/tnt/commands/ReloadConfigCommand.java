package dev.emortal.tnt.commands;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import dev.emortal.tnt.Tnt;
import dev.emortal.tnt.TntPlugin;
import dev.emortal.tnt.core.config.Config;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.World;

public class ReloadConfigCommand extends TntCommand {

    public ReloadConfigCommand() {
        super("reloadconfig", "Reload the config");
    }

    protected int executeDefault(CommandContext<CommandSourceStack> ctx) {
        TntPlugin.getPlugin().reloadConfig();

        int numWorlds = 0;
        for (World bukkitWorld : Bukkit.getWorlds()) {
            if (!Config.isInConfig(TntPlugin.getPlugin().getConfig(), bukkitWorld.getKey().getKey())) continue;

            Tnt.reloadConfig(bukkitWorld);

            numWorlds++;
        }

        ctx.getSource().getSender().sendMessage(
                Component.text()
                        .append(Component.text("Reloaded config for ", NamedTextColor.AQUA))
                        .append(Component.text(numWorlds, NamedTextColor.AQUA))
                        .append(Component.text(" worlds", NamedTextColor.AQUA))
        );

        return Command.SINGLE_SUCCESS;
    }

    @Override
    protected void addToBuilder(LiteralArgumentBuilder<CommandSourceStack> builder) {

    }
}

