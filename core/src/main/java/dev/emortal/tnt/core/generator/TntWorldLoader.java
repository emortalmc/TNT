package dev.emortal.tnt.core.generator;

import dev.emortal.tnt.core.config.Config;
import dev.emortal.tnt.core.util.TaskFutures;
import dev.emortal.tnt.core.world.TntChunk;
import dev.emortal.tnt.core.world.TntWorld;
import dev.emortal.tnt.core.world.TntWorldAccess;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.minecraft.server.level.ServerLevel;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;

import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;

/** Creates a world from one in memory, which isn't changed and can be used for any number of worlds */
public class TntWorldLoader extends TntGenerator {
    private final TntWorld tntWorld;

    public TntWorldLoader(Config config, TntWorld tntWorld, TntWorldAccess worldAccess) {
        super(config, null, worldAccess);
        this.tntWorld = tntWorld;
        setUserData(tntWorld.userData());
    }

    public TntWorld getTntWorld() {
        return tntWorld;
    }

    @Override
    public CompletableFuture<Void> load(World world) {
        ServerLevel level = ((CraftWorld) world).getHandle();
        ChunkInserter inserter = new ChunkInserter(level, getWorldAccess());
        Queue<TntChunk> chunks = new ConcurrentLinkedQueue<>(tntWorld.chunks());
        CompletableFuture<?>[] tasks = new CompletableFuture[TaskFutures.CODEC_THREADS];
        for (int i = 0; i < tasks.length; i++) {
            tasks[i] = CompletableFuture.runAsync(() -> {
                TntChunk chunk;
                while ((chunk = chunks.poll()) != null) inserter.add(PreparedChunk.create(level, chunk, getConfig(), getWorldAccess(), true));
            }, TaskFutures.CODEC_EXECUTOR);
        }
        return inserter.finishAfter(CompletableFuture.allOf(tasks));
    }

    @Override
    public void addInfoComponent(World world, TextComponent.Builder builder) {
        builder.append(Component.text(" Stored chunks: ", NamedTextColor.AQUA))
                .append(Component.text(tntWorld.chunks().size(), NamedTextColor.AQUA));
    }
}
