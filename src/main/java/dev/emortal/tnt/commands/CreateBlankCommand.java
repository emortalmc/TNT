package dev.emortal.tnt.commands;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import dev.emortal.tnt.Tnt;
import dev.emortal.tnt.TntPlugin;
import dev.emortal.tnt.core.config.Config;
import dev.emortal.tnt.core.generator.TntGenerator;
import dev.emortal.tnt.core.source.TntSource;
import dev.emortal.tnt.util.WorldKey;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.configuration.file.FileConfiguration;

public class CreateBlankCommand extends TntCommand {

    public CreateBlankCommand() {
        super("createblank", "Create a blank world");
    }

    private static int run(CommandContext<CommandSourceStack> ctx) {
        String worldName = ctx.getArgument("new world name", String.class);

        // worldName becomes a file name, so it must not be able to go outside the worlds folder
        if (WorldKey.validatePath(ctx.getSource().getSender(), worldName) == null) return Command.SINGLE_SUCCESS;

        NamespacedKey worldKey = NamespacedKey.fromString(worldName, TntPlugin.getPlugin());
        World bukkitWorld = worldKey == null ? null : Bukkit.getWorld(worldKey);
        if (bukkitWorld != null) {
            ctx.getSource().getSender().sendMessage(
                    Component.text()
                            .append(Component.text("World '", NamedTextColor.RED))
                            .append(Component.text(worldName, NamedTextColor.RED))
                            .append(Component.text("' already exists!", NamedTextColor.RED))
            );
            return Command.SINGLE_SUCCESS;
        }

        FileConfiguration fileConfig = TntPlugin.getPlugin().getConfig();
        Config defaultConfig = Config.getDefaultConfig(fileConfig);
        Config.writeToConfig(TntPlugin.getConfigPath(), fileConfig, worldName, defaultConfig);

        Tnt.createWorld((TntSource) null, worldName, defaultConfig).thenAccept(world -> {
            if (world == null) {
                ctx.getSource().getSender().sendMessage(Component.text("Failed to create blank world", NamedTextColor.RED));
                return;
            }

            TntGenerator generator = TntGenerator.fromWorld(world);
            if (generator != null) generator.setSource(Tnt.getDefaultSource(worldName, defaultConfig)); // change source to the path so it can be saved/autosaved properly

            ctx.getSource().getSender().sendMessage(
                    Component.text()
                            .append(Component.text("Created blank world '", NamedTextColor.AQUA))
                            .append(Component.text(worldName, NamedTextColor.AQUA))
                            .append(Component.text("'. ", NamedTextColor.AQUA))
                            .append(Component.text("Click to teleport", NamedTextColor.WHITE, TextDecoration.UNDERLINED)
                                    .clickEvent(ClickEvent.runCommand("/tnt goto " + worldName))
                                    .hoverEvent(HoverEvent.showText(Component.text()
                                            .append(Component.text("Click to run ", NamedTextColor.AQUA))
                                            .append(Component.text("/tnt goto " + worldName)))))
            );
        });

        return Command.SINGLE_SUCCESS;
    }

    @Override
    protected int executeDefault(CommandContext<CommandSourceStack> ctx) {
        ctx.getSource().getSender().sendMessage(
                Component.text()
                        .append(Component.text("Usage: /tnt createblank <worldname>", NamedTextColor.RED))
        );
        return Command.SINGLE_SUCCESS;
    }

    @Override
    protected void addToBuilder(LiteralArgumentBuilder<CommandSourceStack> builder) {
        builder.then(Commands.argument("new world name", StringArgumentType.greedyString())
                .executes(CreateBlankCommand::run));
    }
}
