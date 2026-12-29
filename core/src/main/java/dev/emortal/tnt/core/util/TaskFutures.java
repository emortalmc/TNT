package dev.emortal.tnt.core.util;

import net.minecraft.server.MinecraftServer;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.util.concurrent.*;
import java.util.function.Supplier;

public final class TaskFutures {
    public static final Executor VIRTUAL_THREAD_EXECUTOR = CodecExecutors.VIRTUAL_THREAD_EXECUTOR;

    /** Leaves some of the processor to the rest of the server while worlds are read and written */
    public static final int CODEC_THREADS = CodecExecutors.CODEC_THREADS;
    /**
     * For work that is done within a few ticks. Every core usually runs two threads, so using all of them only takes
     * time away from the main thread without being any faster
     */
    public static final int SMALL_TASK_THREADS = CodecExecutors.SMALL_TASK_THREADS;
    public static final Executor CODEC_EXECUTOR = CodecExecutors.CODEC_EXECUTOR;

    private TaskFutures() {
    }

    /** Waits for the future and throws what it failed with, instead of wrapping it */
    public static <T extends @Nullable Object> T join(CompletableFuture<T> future) {
        return CodecExecutors.join(future);
    }

    private static <T extends @Nullable Object> Runnable completing(Plugin plugin, CompletableFuture<T> future, Supplier<T> supplier) {
        return () -> {
            if (!plugin.isEnabled()) {
                future.completeExceptionally(new IllegalStateException(plugin.getName() + " is disabled"));
                return;
            }
            try {
                future.complete(supplier.get());
            } catch (Throwable e) {
                future.completeExceptionally(e);
            }
        };
    }

    /** Runs on the thread that owns the chunk */
    public static <T extends @Nullable Object> CompletableFuture<T> runRegion(Plugin plugin, World world, int chunkX, int chunkZ, Supplier<T> supplier) {
        CompletableFuture<T> future = new CompletableFuture<>();
        Runnable task = completing(plugin, future, supplier);
        if (FoliaUtil.isFolia()) Bukkit.getRegionScheduler().execute(plugin, world, chunkX, chunkZ, task);
        else executeOnMain(plugin, task);
        return future;
    }

    /** Runs on the thread that owns the chunk, also while the server is stopping. Runs immediately if already on it */
    public static <T extends @Nullable Object> CompletableFuture<T> runForSave(Plugin plugin, World world, int chunkX, int chunkZ, Supplier<T> supplier) {
        CompletableFuture<T> future = new CompletableFuture<>();
        Runnable task = () -> {
            try {
                future.complete(supplier.get());
            } catch (Throwable e) {
                future.completeExceptionally(e);
            }
        };
        if (Bukkit.isOwnedByCurrentRegion(world, chunkX, chunkZ)) {
            task.run();
        } else {
            ShutdownExecutor.executeOr(once -> {
                if (FoliaUtil.isFolia()) Bukkit.getRegionScheduler().execute(plugin, world, chunkX, chunkZ, once);
                else executeOnMain(plugin, once);
            }, task);
        }
        return future;
    }

    /** On Folia every region has its own tick thread, and only the global one can add and remove worlds */
    private static boolean isGlobalThread() {
        // Worlds can also be created while the server is starting, before there are any regions
        return Bukkit.isGlobalTickThread() || Thread.currentThread() == MinecraftServer.getServer().getRunningThread();
    }

    /** Runs on the global region, or the main thread on Paper. Runs immediately if already on it */
    public static <T extends @Nullable Object> CompletableFuture<T> runGlobal(Plugin plugin, Supplier<T> supplier) {
        CompletableFuture<T> future = new CompletableFuture<>();
        Runnable task = completing(plugin, future, supplier);
        if (isGlobalThread()) task.run();
        else if (FoliaUtil.isFolia()) Bukkit.getGlobalRegionScheduler().execute(plugin, task);
        else executeOnMain(plugin, task);
        return future;
    }

    /**
     * Queues a task for the main thread. The schedulers only run tasks at the start of a tick, which is up to 50 ms
     * away. The server's own queue is also worked through in the time left until the next tick
     */
    public static void executeOnMain(Plugin plugin, Runnable task) {
        MinecraftServer server = MinecraftServer.getServer();
        // Before the first tick the queue may already run while the server is still starting
        if (server.getTickCount() == 0) Bukkit.getGlobalRegionScheduler().execute(plugin, task);
        else server.scheduleOnMain(task);
    }
}
