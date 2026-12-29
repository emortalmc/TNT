package dev.emortal.tnt.commands;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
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
import dev.emortal.tnt.core.world.BlockSelector;
import dev.emortal.tnt.core.world.WorldSaver;
import dev.emortal.tnt.util.NoopWorldAccess;
import dev.emortal.tnt.util.WorldKey;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


public class ConvertCommand extends TntCommand {

    private static final Logger LOGGER = LoggerFactory.getLogger(ConvertCommand.class);

    public ConvertCommand() {
        super("convert", "Convert the current world to tnt");
    }

    private int execute(CommandContext<CommandSourceStack> ctx) {
        boolean saveLight = false;
        try {
            saveLight = ctx.getArgument("save light", Boolean.class);
        } catch (IllegalArgumentException _) {}
        return execute(ctx, saveLight);
    }

    private int executeWithLight(CommandContext<CommandSourceStack> ctx) {
        return execute(ctx, ctx.getArgument("save light", Boolean.class));
    }

    private int execute(CommandContext<CommandSourceStack> ctx, boolean saveLight) {
        CommandSender sender = ctx.getSource().getSender();
        // Being ran from console
        if (!(sender instanceof Player player)) return Command.SINGLE_SUCCESS;

        World bukkitWorld = player.getWorld();
        NamespacedKey worldKey = bukkitWorld.getKey();

        String newWorldName = ctx.getArgument("new world name", String.class);
        Integer chunkRadius = ctx.getArgument("chunk radius", Integer.class);

        // newWorldName becomes a file name, so it must not be able to go outside the worlds folder
        if (WorldKey.validatePath(ctx.getSource().getSender(), newWorldName) == null) return Command.SINGLE_SUCCESS;

        NamespacedKey newWorldKey = NamespacedKey.fromString(newWorldName, TntPlugin.getPlugin());
        if (newWorldKey == null) {
            sender.sendMessage(Component.text("Invalid world name", NamedTextColor.RED));
            return Command.SINGLE_SUCCESS;
        }

        TntGenerator tntGenerator = TntGenerator.fromWorld(bukkitWorld);
        if (tntGenerator != null) {
            sender.sendMessage(
                    Component.text()
                            .append(Component.text("World '", NamedTextColor.RED))
                            .append(Component.text(newWorldKey.getKey(), NamedTextColor.RED))
                            .append(Component.text("' is already converted! ", NamedTextColor.RED))
                            .append(Component.text("Use ", NamedTextColor.RED))
                            .append(Component.text("/tnt save ", NamedTextColor.WHITE))
                            .append(Component.text(worldKey.getKey(), NamedTextColor.WHITE))
            );
            return Command.SINGLE_SUCCESS;
        }

        World newBukkitWorld = Bukkit.getWorld(newWorldKey);
        if (newBukkitWorld != null) {
            sender.sendMessage(
                    Component.text()
                            .append(Component.text("World '", NamedTextColor.RED))
                            .append(Component.text(newBukkitWorld.getKey().toString(), NamedTextColor.RED))
                            .append(Component.text("' already exists!", NamedTextColor.RED))
            );
            return Command.SINGLE_SUCCESS;
        }

        long before = System.nanoTime();

        Chunk playerChunk = player.getChunk();
        int offsetX = playerChunk.getX();
        int offsetZ = playerChunk.getZ();

        sender.sendMessage(
                Component.text()
                        .append(Component.text("Converting '", NamedTextColor.GRAY))
                        .append(Component.text(worldKey.toString(), NamedTextColor.GRAY))
                        .append(Component.text("'...", NamedTextColor.GRAY))
        );

        Config config = Config.readFromConfig(TntPlugin.getPlugin().getConfig(), newWorldName).toBuilder()
                .saveLight(saveLight)
                .build();
        TntSource source = Tnt.getDefaultSource(newWorldName, config);
        WorldSaver.save(source, bukkitWorld, new NoopWorldAccess(TntPlugin.getPlugin()),
                config,
                BlockSelector.square(offsetX, offsetZ, chunkRadius), true,
                new byte[0]).whenComplete((_, e) -> {
            if (e != null) {
                sender.sendMessage(Component.text("Failed to save '" + worldKey.getKey() + "'"));
                LOGGER.error("Failed to save: " + worldKey.getKey(), e);
                return;
            }

            int ms = (int) ((System.nanoTime() - before) / 1_000_000);
            sender.sendMessage(
                    Component.text()
                            .append(Component.text("Converted '", NamedTextColor.AQUA))
                            .append(Component.text(worldKey.toString(), NamedTextColor.AQUA))
                            .append(Component.text("' to '", NamedTextColor.AQUA))
                            .append(Component.text(newWorldKey.getKey(), NamedTextColor.AQUA))
                            .append(Component.text("' in ", NamedTextColor.AQUA))
                            .append(Component.text(ms, NamedTextColor.AQUA))
                            .append(Component.text("ms. ", NamedTextColor.AQUA))
                            .append(Component.text("Click to load now", NamedTextColor.WHITE, TextDecoration.UNDERLINED)
                                    .clickEvent(ClickEvent.runCommand("/tnt load " + newWorldKey.getKey()))
                                    .hoverEvent(HoverEvent.showText(Component.text()
                                            .append(Component.text("Click to run ", NamedTextColor.AQUA))
                                            .append(Component.text("/tnt load " + newWorldKey.getKey())))))
            );
        });

        return Command.SINGLE_SUCCESS;
    }

    @Override
    protected int executeDefault(CommandContext<CommandSourceStack> ctx) {
        ctx.getSource().getSender().sendMessage(
                Component.text()
                        .append(Component.text("Usage: /tnt convert <new world name> <chunk radius> [save light] (While in a non-tnt world) to convert the chunks around you", NamedTextColor.RED))
        );
        return Command.SINGLE_SUCCESS;
    }

    @Override
    protected void addToBuilder(LiteralArgumentBuilder<CommandSourceStack> builder) {
        builder.then(Commands.argument("new world name", StringArgumentType.string())
                .suggests((ctx, b) -> {
                    if (ctx.getSource().getSender() instanceof Player player) {
                        b.suggest(player.getWorld().getKey().value());
                    }
                    return b.buildFuture();
                })
                .then(Commands.argument("chunk radius", IntegerArgumentType.integer(1, 512))
                        .executes(this::execute)
                        .then(Commands.argument("save light", BoolArgumentType.bool())
                                .executes(this::executeWithLight))
                )
        );
    }
}
