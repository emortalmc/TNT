package dev.emortal.tnt.commands;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import dev.emortal.tnt.Tnt;
import dev.emortal.tnt.TntPlugin;
import dev.emortal.tnt.core.config.Config;
import dev.emortal.tnt.core.source.TntSource;
import dev.emortal.tnt.core.userdata.WorldUserData;
import dev.emortal.tnt.core.world.BlockSelector;
import dev.emortal.tnt.core.world.WorldSaver;
import dev.emortal.tnt.util.NoopWorldAccess;
import dev.emortal.tnt.schematic.Schematic;
import dev.emortal.tnt.util.Selection;
import dev.emortal.tnt.util.WorldEditUtil;
import dev.emortal.tnt.util.WorldKey;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.minecraft.resources.Identifier;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.jetbrains.annotations.Nullable;
import org.joml.Vector3i;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


public class CreateFromRegionCommand extends TntCommand {

    private static final Logger LOGGER = LoggerFactory.getLogger(CreateFromRegionCommand.class);

    public CreateFromRegionCommand() {
        super("createfromregion", "Create a tnt world from the selected region");
    }

    private static void createFromRegion(CommandContext<CommandSourceStack> ctx, @Nullable World bukkitWorld, String newWorldName, Vector3i pos1, Vector3i pos2) {
        // newWorldName becomes a file name, so it must not be able to go outside the worlds folder
        if (WorldKey.validatePath(ctx.getSource().getSender(), newWorldName) == null) return;

        if (bukkitWorld == null) {
            ctx.getSource().getSender().sendMessage(Component.text("World does not exist!", NamedTextColor.RED));
            return;
        }

        long chunkSpanX = (Math.abs((long) pos2.x - pos1.x) >> 4) + 1;
        long chunkSpanZ = (Math.abs((long) pos2.z - pos1.z) >> 4) + 1;
        if (chunkSpanX > 1024 || chunkSpanZ > 1024 || chunkSpanX * chunkSpanZ > 16_384) {
            ctx.getSource().getSender().sendMessage(Component.text("Selected region is too large (" + (chunkSpanX * chunkSpanZ) + " chunks, max 16,384)", NamedTextColor.RED));
            return;
        }

        long before = System.nanoTime();

        ctx.getSource().getSender().sendMessage(
                Component.text()
                        .append(Component.text("Creating world '", NamedTextColor.GRAY))
                        .append(Component.text(newWorldName, NamedTextColor.GRAY))
                        .append(Component.text("' from selected region...", NamedTextColor.GRAY))
        );

        BlockSelector.RegionBlockSelector blockSelector = BlockSelector.RegionBlockSelector.fromCorners(pos1, pos2);

        Vector3i schemOffset = new Vector3i();
        // Being ran from console
        if (ctx.getSource().getSender() instanceof Player player) {
            schemOffset = player.getLocation().toVector().toVector3i();
        }
        Vector3i finalSchemOffset = schemOffset;

        // TODO: option to center the world

        Config config = Config.readFromConfig(TntPlugin.getPlugin().getConfig(), newWorldName);
        TntSource source = Tnt.getDefaultSource(newWorldName, config);
        WorldSaver.save(
                source, bukkitWorld, new NoopWorldAccess(TntPlugin.getPlugin()),
                config,
                blockSelector, true,
                WorldUserData.writeSchematicOffset(finalSchemOffset)
        ).whenComplete((_, e) -> {
            if (e != null) {
                String errorMsg = String.format("Failed to create '%s'. Check the console for details.", newWorldName);
                LOGGER.error(errorMsg, e);
                ctx.getSource().getSender().sendMessage(Component.text(errorMsg, NamedTextColor.RED));
                return;
            }

            int ms = (int) ((System.nanoTime() - before) / 1_000_000);
            ctx.getSource().getSender().sendMessage(
                    Component.text()
                            .append(Component.text("Converted '", NamedTextColor.AQUA))
                            .append(Component.text(newWorldName, NamedTextColor.AQUA))
                            .append(Component.text("' in ", NamedTextColor.AQUA))
                            .append(Component.text(ms, NamedTextColor.AQUA))
                            .append(Component.text("ms. ", NamedTextColor.AQUA))
                            .append(Component.text("\nUse ", NamedTextColor.AQUA))
                            .append(
                                    Component.text()
                                            .append(Component.text("/tnt paste ", NamedTextColor.WHITE))
                                            .append(Component.text(newWorldName, NamedTextColor.WHITE))
                                            .clickEvent(ClickEvent.runCommand("/tnt paste " + newWorldName))
                                            .hoverEvent(HoverEvent.showText(Component.text("Click to run")))
                                            .decorate(TextDecoration.UNDERLINED))
                            .append(Component.text(" to paste it now", NamedTextColor.AQUA))
                            .append(Component.text("\nUse ", NamedTextColor.AQUA))
                            .append(
                                    Component.text()
                                            .append(Component.text("/tnt load ", NamedTextColor.WHITE))
                                            .append(Component.text(newWorldName, NamedTextColor.WHITE))
                                            .clickEvent(ClickEvent.runCommand("/tnt load " + newWorldName))
                                            .hoverEvent(HoverEvent.showText(Component.text("Click to run")))
                                            .decorate(TextDecoration.UNDERLINED))
                            .append(Component.text(" to load it now", NamedTextColor.AQUA))
            );
        });
    }

    private static int run(CommandContext<CommandSourceStack> ctx) {
        CommandSender sender = ctx.getSource().getSender();
        // Being ran from console
        if (!(sender instanceof Player player)) return Command.SINGLE_SUCCESS;

        World bukkitWorld = player.getWorld();

        String newWorldName = ctx.getArgument("new world name", String.class);

        Selection selection = getPlayerSelection(player);
        if (selection == null) {
            player.sendMessage(Component.text("You need to select two corners with the tnt wand!", NamedTextColor.RED));
            return Command.SINGLE_SUCCESS;
        }

        createFromRegion(ctx, bukkitWorld, newWorldName, selection.pos1(), selection.pos2());
        return Command.SINGLE_SUCCESS;
    }

    private static @Nullable Selection getPlayerSelection(Player player) {
        // Check tnt wand
        PersistentDataContainer data = player.getPersistentDataContainer();
        int[] pos1Array = data.get(Schematic.POS_1_KEY, PersistentDataType.INTEGER_ARRAY);
        int[] pos2Array = data.get(Schematic.POS_2_KEY, PersistentDataType.INTEGER_ARRAY);
        if (pos1Array == null || pos2Array == null) {
            // Check worldedit if present
            if (!isWorldEditPresent()) return null;
            return WorldEditUtil.getPlayerSelection(player);
        }
        Vector3i pos1 = new Vector3i(pos1Array);
        Vector3i pos2 = new Vector3i(pos2Array);
        return new Selection(pos1, pos2);
    }

    private static boolean isWorldEditPresent() {
        return Bukkit.getPluginManager().isPluginEnabled("WorldEdit");
    }

    @Override
    protected int executeDefault(CommandContext<CommandSourceStack> ctx) {
        ctx.getSource().getSender().sendMessage(
                Component.text()
                        .append(Component.text("Usage: /tnt createfromregion <new worldname> (While in a world) to create a new tnt world from the selected region", NamedTextColor.RED))
                        .appendNewline()
                        .append(Component.text("or: /tnt createfromregion <new worldname> <world name> <pos1> <pos2> to create a new tnt world from the specified region", NamedTextColor.RED))
        );
        return Command.SINGLE_SUCCESS;
    }

    @Override
    protected void addToBuilder(LiteralArgumentBuilder<CommandSourceStack> builder) {
        builder.then(Commands.argument("new world name", StringArgumentType.string())
                .executes(CreateFromRegionCommand::run)
                .then(createWorldNameArgument(false)
                        .then(Commands.argument("x1", IntegerArgumentType.integer())
                                .then(Commands.argument("y1", IntegerArgumentType.integer())
                                        .then(Commands.argument("z1", IntegerArgumentType.integer())
                                                .then(Commands.argument("x2", IntegerArgumentType.integer())
                                                        .then(Commands.argument("y2", IntegerArgumentType.integer())
                                                                .then(Commands.argument("z2", IntegerArgumentType.integer())
                                                                        .executes(ctx -> {
                                                                            Identifier worldId = ctx.getArgument("world name", Identifier.class);
                                                                            String newWorldName = ctx.getArgument("new world name", String.class);

                                                                            Vector3i pos1 = new Vector3i(
                                                                                    ctx.getArgument("x1", Integer.class),
                                                                                    ctx.getArgument("y1", Integer.class),
                                                                                    ctx.getArgument("z1", Integer.class)
                                                                            );
                                                                            Vector3i pos2 = new Vector3i(
                                                                                    ctx.getArgument("x2", Integer.class),
                                                                                    ctx.getArgument("y2", Integer.class),
                                                                                    ctx.getArgument("z2", Integer.class)
                                                                            );

                                                                            World bukkitWorld = WorldKey.getWorld(worldId);

                                                                            createFromRegion(ctx, bukkitWorld, newWorldName, pos1, pos2);
                                                                            return Command.SINGLE_SUCCESS;
                                                                        })))))))));
    }

}
