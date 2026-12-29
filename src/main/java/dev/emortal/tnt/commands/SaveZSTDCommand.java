package dev.emortal.tnt.commands;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import dev.emortal.tnt.Tnt;
import dev.emortal.tnt.TntPlugin;
import dev.emortal.tnt.core.generator.TntGenerator;
import dev.emortal.tnt.core.config.Config;
import dev.emortal.tnt.core.source.BytesTntSource;
import dev.emortal.tnt.core.world.BlockSelector;
import dev.emortal.tnt.util.WorldKey;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.minecraft.resources.Identifier;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CompletableFuture;

public class SaveZSTDCommand extends TntCommand {

    private static final Logger LOGGER = LoggerFactory.getLogger(SaveZSTDCommand.class);

    public SaveZSTDCommand() {
        super("savezstd", "Save with every levels of ZSTD");
    }

    protected static int run(CommandContext<CommandSourceStack> ctx) {
        Identifier worldId = ctx.getArgument("world name", Identifier.class);

        World bukkitWorld = WorldKey.getWorld(worldId);
        if (bukkitWorld == null) {
            ctx.getSource().getSender().sendMessage(
                    Component.text()
                            .append(Component.text("World '", NamedTextColor.RED))
                            .append(Component.text(worldId.getPath(), NamedTextColor.RED))
                            .append(Component.text("' does not exist!", NamedTextColor.RED))
            );
            return Command.SINGLE_SUCCESS;
        }

        TntGenerator tntGenerator = TntGenerator.fromWorld(bukkitWorld);
        if (tntGenerator == null) {
            ctx.getSource().getSender().sendMessage(
                    Component.text()
                            .append(Component.text("World '", NamedTextColor.RED))
                            .append(Component.text(worldId.getPath(), NamedTextColor.RED))
                            .append(Component.text("' is not a tnt world!", NamedTextColor.RED))
            );
            return Command.SINGLE_SUCCESS;
        }

        ctx.getSource().getSender().sendMessage(
                Component.text()
                        .append(Component.text("Saving '", NamedTextColor.GRAY))
                        .append(Component.text(worldId.getPath(), NamedTextColor.GRAY))
                        .append(Component.text("'...", NamedTextColor.GRAY))
        );



        Bukkit.getGlobalRegionScheduler().execute(TntPlugin.getPlugin(), () -> {
            Tnt.updateConfig(bukkitWorld, bukkitWorld.getKey().getKey()); // config should only be updated synchronously
        });

        // One after another, so they don't slow each other down
        CompletableFuture<Void> previous = CompletableFuture.completedFuture(null);
        for (int i = 0; i <= 22; i++) {
            int level = i;
            previous = previous.thenCompose(_ -> {
                long before = System.nanoTime();
                BytesTntSource source = new BytesTntSource();
                Config config = tntGenerator.getConfig().toBuilder().compressionLevel(level).build();
                return Tnt.saveWorld(bukkitWorld, source, tntGenerator.getWorldAccess(), BlockSelector.ALL, config).thenRun(() -> {
                    double ms = ((int) ((System.nanoTime() - before) / 1_000_0)) / 100.0;
                    LOGGER.info("level: {}, {} bytes, {}ms", level, source.bytes().length, ms);
                });
            });
        }
        previous.exceptionally(e -> {
            String errorMsg = String.format("Failed to save '%s'. Check the console for details.", bukkitWorld.getKey().getKey());
            LOGGER.error(errorMsg, e);
            ctx.getSource().getSender().sendMessage(Component.text(errorMsg, NamedTextColor.RED));
            return null;
        });

        return Command.SINGLE_SUCCESS;
    }

    @Override
    protected int executeDefault(CommandContext<CommandSourceStack> ctx) {
        ctx.getSource().getSender().sendMessage(
                Component.text()
                        .append(Component.text("Usage: /tnt savezstd <worldname>", NamedTextColor.RED))
        );
        return Command.SINGLE_SUCCESS;
    }

    @Override
    protected void addToBuilder(LiteralArgumentBuilder<CommandSourceStack> builder) {
        builder.then(createWorldNameArgument(true)
                .executes(SaveZSTDCommand::run));
    }
}
