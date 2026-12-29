package dev.emortal.tnt.commands;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import dev.emortal.tnt.TntPlugin;
import dev.emortal.tnt.core.NmsCompats;
import dev.emortal.tnt.core.generator.TntGenerator;
import dev.emortal.tnt.util.WorldFiles;
import net.minecraft.resources.Identifier;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

public abstract class TntCommand {

    private record CachedFiles(List<Path> paths, long timestamp) {
    }

    private static volatile @Nullable CachedFiles CACHED_WORLDS_FOLDER = null;

    private final String name;
    private final String description;
    public TntCommand(String name, String description) {
        this.name = name;
        this.description = description;
    }

    protected abstract int executeDefault(CommandContext<CommandSourceStack> ctx);

    protected abstract void addToBuilder(LiteralArgumentBuilder<CommandSourceStack> builder);

    public void registerCommand(LiteralArgumentBuilder<CommandSourceStack> rootBuilder) {
        LiteralArgumentBuilder<CommandSourceStack> commandArgument = Commands.literal(getName())
                .requires(source -> source.getSender().hasPermission(getPermission()))
                .executes(this::executeDefault);

        addToBuilder(commandArgument);
        rootBuilder.then(commandArgument.build());
    }

    public String getName() {
        return name;
    }

    public String getDescription() {
        return description;
    }

    public String getPermission() {
        return "tnt." + getName();
    }

    public RequiredArgumentBuilder<CommandSourceStack, String> createFileWorldNameArgument(boolean greedy) {
        return Commands.argument("world name", greedy ? StringArgumentType.greedyString() : StringArgumentType.string())
                .suggests((_, s) -> {
                    List<Path> list;
                    try {
                        list = listFilesCached();
                    } catch (IOException e) {
                        throw new RuntimeException(e);
                    }

                    list.forEach(path -> {
                        if (!WorldFiles.isWorld(path)) return;
                        String worldName = path.getFileName().toString();

                        if (!worldName.toLowerCase().startsWith(s.getRemainingLowerCase())) return;

                        s.suggest(worldName);
                    });

                    return s.buildFuture();
                });
    }

    private static List<Path> listFilesCached() throws IOException {
        CachedFiles cached = CACHED_WORLDS_FOLDER;
        long now = System.currentTimeMillis();
        if (cached != null && cached.timestamp() + 10000 > now) return cached.paths();

        Path worldsFolder = TntPlugin.getWorldsPath();
        List<Path> paths;
        try (var filesStream = Files.list(worldsFolder)) {
            paths = filesStream.toList();
        }
        CACHED_WORLDS_FOLDER = new CachedFiles(paths, now);
        return paths;
    }

    public RequiredArgumentBuilder<CommandSourceStack, Identifier> createWorldNameArgument(boolean onlyTnt) {
        return Commands.argument("world name", NmsCompats.get().identifierArgument())
                .suggests((_, s) -> {
                    for (World world : Bukkit.getWorlds()) {
                        if (onlyTnt) {
                            TntGenerator tntGenerator = TntGenerator.fromWorld(world);
                            if (tntGenerator == null) continue;
                        }

                        String worldKey = world.getKey().toString().replace(TntPlugin.getPlugin().namespace() + ":", "");

                        if (!worldKey.toLowerCase().startsWith(s.getRemainingLowerCase())
                            && !world.getKey().getKey().toLowerCase().startsWith(s.getRemainingLowerCase())) continue;

                        s.suggest(worldKey);
                    }
                    return s.buildFuture();
                });
    }
}
