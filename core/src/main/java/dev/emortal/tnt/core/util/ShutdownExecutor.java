package dev.emortal.tnt.core.util;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * The scheduler drops any tasks while shutting down, and Folia requires certain actions to use an entity's scheduler
 * or region scheduler. Region ownership checks are bypassed when shutting down for Folia's own saving logic, so simply
 * run those tasks in the shutdown thread instead
 */
public final class ShutdownExecutor {

    private static final Logger LOGGER = LoggerFactory.getLogger(ShutdownExecutor.class);

    private static final Runnable WAKEUP = () -> {};

    private static final BlockingQueue<Runnable> TASKS = new LinkedBlockingQueue<>();
    private static final Set<Runnable> PENDING = ConcurrentHashMap.newKeySet();
    private static volatile boolean running = false;

    private ShutdownExecutor() {
    }

    public static boolean isRunning() {
        return running;
    }

    public static void start() {
        running = true;
        // Whatever the scheduler didn't get to would never run
        TASKS.addAll(PENDING);
    }

    public static void stop() {
        running = false;

        Runnable task;
        while ((task = TASKS.poll()) != null) {
            run(task);
        }
    }

    public static void execute(Runnable task) {
        TASKS.add(task);
    }

    /**
     * Runs a task exactly once, on the scheduler or while shutting down if the server stops before the scheduler gets
     * to it
     */
    public static void executeOr(Consumer<Runnable> scheduler, Runnable task) {
        AtomicBoolean started = new AtomicBoolean();
        Runnable once = new Runnable() {
            @Override
            public void run() {
                PENDING.remove(this);
                if (started.compareAndSet(false, true)) task.run();
            }
        };
        PENDING.add(once);
        if (!running) scheduler.accept(once);
        if (running) execute(once);
    }

    public static boolean awaitCompletion(CompletableFuture<?> future, long timeout, TimeUnit unit) {
        long deadline = System.nanoTime() + unit.toNanos(timeout);

        // Wake polling thread immediately
        future.whenComplete((_, _) -> TASKS.add(WAKEUP));

        while (!future.isDone()) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) return false;

            Runnable task;
            try {
                task = TASKS.poll(remaining, TimeUnit.NANOSECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }

            if (task != null) run(task);
        }

        return true;
    }

    private static void run(Runnable task) {
        try {
            task.run();
        } catch (Exception e) {
            LOGGER.error("Shutdown task failed: ", e);
        }
    }

}
