package dev.emortal.tnt.core.format;

import dev.hallock.zstd.Zstd;
import dev.hallock.zstd.ZstdCompressionContext;
import dev.hallock.zstd.ZstdCompressionDictionary;
import dev.hallock.zstd.ZstdCompressionParameter;
import dev.hallock.zstd.ZstdDecompressionContext;
import dev.hallock.zstd.ZstdDecompressionDictionary;
import dev.hallock.zstd.ZstdResetDirective;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.ref.Cleaner;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/** Compresses and decompresses the separate frames of a file. Every compressed frame carries a checksum */
public final class Frames {
    private static final Cleaner CLEANER = Cleaner.create();

    private static volatile @Nullable MemorySegment DICT_SEGMENT;
    private static volatile @Nullable ZstdDecompressionDictionary DDICT;
    private static final ConcurrentHashMap<Integer, ZstdCompressionDictionary> CDICTS = new ConcurrentHashMap<>();

    private static final int MAX_RETAINED_NATIVE_BYTES = 4 << 20; // 4 MiB cap
    private static final int MAX_POOL_SIZE = 16;

    /** Per-platform-thread reusable native compressor state; cleaned automatically when codec threads time out after 10s */
    private static final ThreadLocal<CachedCompressor> THREAD_COMPRESSOR = ThreadLocal.withInitial(CachedCompressor::new);
    /** Bounded pool used by virtual threads so throwaway virtual threads never leak native ZSTD contexts in ThreadLocals */
    private static final ConcurrentLinkedQueue<CachedCompressor> VIRTUAL_COMPRESSOR_POOL = new ConcurrentLinkedQueue<>();
    private static final AtomicInteger VIRTUAL_COMPRESSOR_COUNT = new AtomicInteger();

    /** Per-platform-thread reusable ZSTD decompressor state for fast lazy decodeGroup / readFrame */
    private static final ThreadLocal<CachedDecompressor> THREAD_DECOMPRESSOR = ThreadLocal.withInitial(CachedDecompressor::new);
    private static final ConcurrentLinkedQueue<CachedDecompressor> VIRTUAL_DECOMPRESSOR_POOL = new ConcurrentLinkedQueue<>();
    private static final AtomicInteger VIRTUAL_DECOMPRESSOR_COUNT = new AtomicInteger();

    public static final class CachedDecompressor {
        final ZstdDecompressionContext context;
        private @Nullable CompressionType lastType;

        CachedDecompressor() {
            this.context = Zstd.zstd().createDecompressionContext();
            ZstdDecompressionContext ctx = this.context;
            CLEANER.register(this, ctx::close);
        }

        public ZstdDecompressionContext prepare(CompressionType type) {
            if (lastType != type) {
                context.reset(ZstdResetDirective.SESSION_AND_PARAMETERS);
                if (type == CompressionType.ZSTD_DICT) {
                    context.refDictionary(decompressionDictionary());
                }
                lastType = type;
            }
            return context;
        }
    }

    public static CachedDecompressor borrowDecompressor() {
        if (Thread.currentThread().isVirtual()) {
            CachedDecompressor c = VIRTUAL_DECOMPRESSOR_POOL.poll();
            if (c != null) {
                VIRTUAL_DECOMPRESSOR_COUNT.decrementAndGet();
                return c;
            }
            return new CachedDecompressor();
        }
        return THREAD_DECOMPRESSOR.get();
    }

    public static void returnDecompressor(CachedDecompressor decompressor) {
        if (Thread.currentThread().isVirtual()) {
            if (VIRTUAL_DECOMPRESSOR_COUNT.get() < MAX_POOL_SIZE) {
                VIRTUAL_DECOMPRESSOR_COUNT.incrementAndGet();
                VIRTUAL_DECOMPRESSOR_POOL.offer(decompressor);
            }
        }
    }

    private static final class CachedCompressor {
        private final ZstdCompressionContext context;
        private @Nullable Arena outputArena;
        private MemorySegment output = MemorySegment.NULL;
        private int lastLevel = Integer.MIN_VALUE;
        private boolean lastDict = false;

        CachedCompressor() {
            this.context = Zstd.zstd().createCompressionContext();
            ZstdCompressionContext ctx = this.context;
            CLEANER.register(this, ctx::close);
        }

        ZstdCompressionContext prepare(int level, boolean useDict) {
            if (lastLevel != level || lastDict != useDict) {
                context.reset(ZstdResetDirective.SESSION_AND_PARAMETERS);
                context.parameter(ZstdCompressionParameter.CHECKSUM_FLAG, 1);
                if (useDict) {
                    context.refDictionary(compressionDictionary(level));
                } else {
                    context.parameter(ZstdCompressionParameter.COMPRESSION_LEVEL, level);
                }
                lastLevel = level;
                lastDict = useDict;
            }
            return context;
        }

        MemorySegment ensureOutput(long size) {
            if (output.byteSize() < size) {
                if (outputArena != null) outputArena.close();
                long alloc = Math.max(size, Math.min(size * 2, TntConstants.MAX_FRAME_SIZE));
                outputArena = Arena.ofShared();
                output = outputArena.allocate(alloc);
            }
            return output;
        }

        void trimIfLarge() {
            if (outputArena != null && output.byteSize() > MAX_RETAINED_NATIVE_BYTES) {
                outputArena.close();
                outputArena = null;
                output = MemorySegment.NULL;
            }
        }
    }

    private static CachedCompressor borrowCompressor() {
        if (Thread.currentThread().isVirtual()) {
            CachedCompressor c = VIRTUAL_COMPRESSOR_POOL.poll();
            if (c != null) {
                VIRTUAL_COMPRESSOR_COUNT.decrementAndGet();
                return c;
            }
            return new CachedCompressor();
        }
        return THREAD_COMPRESSOR.get();
    }

    private static void returnCompressor(CachedCompressor c) {
        c.trimIfLarge();
        if (Thread.currentThread().isVirtual()) {
            if (VIRTUAL_COMPRESSOR_COUNT.get() < MAX_POOL_SIZE) {
                VIRTUAL_COMPRESSOR_COUNT.incrementAndGet();
                VIRTUAL_COMPRESSOR_POOL.offer(c);
            }
        }
    }

    private Frames() {
    }

    /** Pre-warms Zstd native library and built-in dictionary (used by prewarmOnStartup) */
    public static void prewarm() {
        Zstd.zstd();
        decompressionDictionary();
    }

    private static MemorySegment dictSegment() {
        MemorySegment seg = DICT_SEGMENT;
        if (seg != null) return seg;
        synchronized (Frames.class) {
            seg = DICT_SEGMENT;
            if (seg != null) return seg;
            try (InputStream in = Frames.class.getResourceAsStream("/tnt.dict")) {
                if (in == null) throw new IllegalStateException("Missing built-in dictionary /tnt.dict");
                byte[] bytes = in.readAllBytes();
                seg = Arena.global().allocate(bytes.length);
                seg.copyFrom(MemorySegment.ofArray(bytes));
                DICT_SEGMENT = seg;
                return seg;
            } catch (IOException e) {
                throw new IllegalStateException("Failed to load /tnt.dict", e);
            }
        }
    }

    private static ZstdDecompressionDictionary decompressionDictionary() {
        ZstdDecompressionDictionary dict = DDICT;
        if (dict != null) return dict;
        synchronized (Frames.class) {
            dict = DDICT;
            if (dict != null) return dict;
            MemorySegment seg = dictSegment();
            dict = Zstd.zstd().createDecompressionDictionary(seg, seg.byteSize());
            DDICT = dict;
            return dict;
        }
    }

    private static ZstdCompressionDictionary compressionDictionary(int level) {
        return CDICTS.computeIfAbsent(level, lvl -> {
            MemorySegment seg = dictSegment();
            return Zstd.zstd().createCompressionDictionary(seg, seg.byteSize(), lvl);
        });
    }

    /** Compresses frames, reusing contexts and scratch buffers across calls */
    public static final class Compressor implements AutoCloseable {
        private final CompressionType type;
        private final int level;
        private final @Nullable CachedCompressor cached;

        public Compressor(CompressionType type, int level) {
            this.type = type;
            this.level = level;
            this.cached = type == CompressionType.NONE ? null : borrowCompressor();
        }

        /** @param data has to be native memory */
        public byte[] compress(MemorySegment data) {
            if (type == CompressionType.NONE) return data.toArray(ValueLayout.JAVA_BYTE);

            boolean useDict = type == CompressionType.ZSTD_DICT;
            long bound = Zstd.zstd().compressBound(data.byteSize());
            ZstdCompressionContext ctx = cached.prepare(level, useDict);
            MemorySegment output = cached.ensureOutput(bound);
            long size = ctx.compress(output, bound, data, data.byteSize());
            return output.asSlice(0, size).toArray(ValueLayout.JAVA_BYTE);
        }

        @Override
        public void close() {
            if (cached != null) returnCompressor(cached);
        }
    }

    /** Both segments have to be native memory */
    public static void decompress(MemorySegment input, MemorySegment output, CompressionType type, ZstdDecompressionContext context) {
        if (type == CompressionType.NONE) {
            if (input.byteSize() != output.byteSize()) throw new CorruptWorldException("Uncompressed frame has the wrong size");
            output.copyFrom(input);
            return;
        }
        long size;
        try {
            size = context.decompress(output, output.byteSize(), input, input.byteSize());
        } catch (RuntimeException e) {
            throw new CorruptWorldException("Failed to decompress", e);
        }
        if (size != output.byteSize()) throw new CorruptWorldException("Frame holds " + size + " bytes instead of " + output.byteSize());
    }

    /** Checked before allocating anything of that size */
    public static void checkSize(MemorySegment input, long rawSize, CompressionType type) {
        long actual;
        if (type == CompressionType.NONE) {
            actual = input.byteSize();
        } else {
            try {
                actual = Zstd.zstd().frameContentSize(input, input.byteSize());
            } catch (RuntimeException e) {
                throw new CorruptWorldException("Invalid frame", e);
            }
        }
        if (actual != rawSize) throw new CorruptWorldException("Frame holds " + actual + " bytes instead of " + rawSize);
    }
}
