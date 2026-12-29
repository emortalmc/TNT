package dev.emortal.tnt.core.util;

import org.jetbrains.annotations.Nullable;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Platform-independent codec executors and Morton Z-order helpers shared by Paper and Minestom. */
public final class CodecExecutors {
    public static final Executor VIRTUAL_THREAD_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

    /** Leaves some of the processor to the rest of the server while worlds are read and written */
    public static final int CODEC_THREADS = Math.clamp(Runtime.getRuntime().availableProcessors() / 2, 1, 8);
    /**
     * For work that is done within a few ticks. Every core usually runs two threads, so using all of them only takes
     * time away from the main thread without being any faster
     */
    public static final int SMALL_TASK_THREADS = Math.min(CODEC_THREADS, 4);
    public static final Executor CODEC_EXECUTOR = createCodecExecutor();

    private CodecExecutors() {
    }

    private static Executor createCodecExecutor() {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                CODEC_THREADS, CODEC_THREADS, 10, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
                Thread.ofPlatform().name("tnt-codec-", 0).daemon().factory());
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    /** Waits for the future and throws what it failed with, instead of wrapping it */
    public static <T extends @Nullable Object> T join(CompletableFuture<T> future) {
        try {
            return future.join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof RuntimeException cause) throw cause;
            if (e.getCause() instanceof Error cause) throw cause;
            throw e;
        }
    }

    /** Maps chunk (x, z) to a 2D Morton Z-order key keeping 4x4 and 8x8 tiles contiguous */
    public static long mortonOrderKey(int x, int z) {
        long ux = (long) x + (1L << 30);
        long uz = (long) z + (1L << 30);
        return spreadBits(ux) | (spreadBits(uz) << 1);
    }

    private static long spreadBits(long v) {
        v &= 0xFFFFFFFFL;
        v = (v | (v << 16)) & 0x0000FFFF0000FFFFL;
        v = (v | (v << 8)) & 0x00FF00FF00FF00FFL;
        v = (v | (v << 4)) & 0x0F0F0F0F0F0F0F0FL;
        v = (v | (v << 2)) & 0x3333333333333333L;
        v = (v | (v << 1)) & 0x5555555555555555L;
        return v;
    }

    public static int paeth(int a, int b, int c) {
        int p = a + b - c;
        int pa = Math.abs(p - a);
        int pb = Math.abs(p - b);
        int pc = Math.abs(p - c);
        if (pa <= pb && pa <= pc) return a;
        return pb <= pc ? b : c;
    }
}
