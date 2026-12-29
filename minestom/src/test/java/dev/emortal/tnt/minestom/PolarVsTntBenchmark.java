package dev.emortal.tnt.minestom;

import com.sun.management.ThreadMXBean;
import dev.emortal.tnt.core.format.CompressionType;
import dev.emortal.tnt.core.format.Frames;
import dev.emortal.tnt.core.util.LightArrays;
import net.hollowcube.polar.PolarDataConverter;
import net.hollowcube.polar.PolarLoader;
import net.hollowcube.polar.PolarWorld;
import net.hollowcube.polar.PolarWorldAccess;
import net.kyori.adventure.nbt.CompoundBinaryTag;
import net.minestom.server.MinecraftServer;
import net.minestom.server.instance.Chunk;
import net.minestom.server.instance.InstanceContainer;
import net.minestom.server.instance.block.Block;
import net.minestom.server.world.DimensionType;
import net.minestom.server.world.biome.Biome;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.*;
import java.util.concurrent.CompletableFuture;

/**
 * Head-to-head benchmark comparing TNT Minestom against {@code dev.hollowcube:polar} 1.17.1 across:
 * <ul>
 *     <li>Disk size (Polar default vs TNT ZSTD-7, TNT Lazy, TNT ZSTD-19, TNT ZSTD_DICT)</li>
 *     <li>Full world load (PolarLoader, PolarLoader.streamLoad, TntLoader eager, TntLoader.streamLoad, TntLoader lazy)</li>
 *     <li>Partial / teleport load (21x21 = 441 chunks on 65x65 Overworld: Polar vs TNT Lazy vs TNT Regional)</li>
 *     <li>Full world save (Polar vs TNT ZSTD-7 vs TNT ZSTD-1)</li>
 *     <li>1-block incremental save (Polar vs TNT Lazy single-file vs TNT Regional 32x32)</li>
 *     <li>Multi-arena cloning (8x live InstanceContainer copies of Pirate Bay)</li>
 * </ul>
 */
public final class PolarVsTntBenchmark {
    private static final Path BENCH_WORLDS = Path.of("../build/bench/worlds");
    private static final ThreadMXBean THREAD_MX = (ThreadMXBean) ManagementFactory.getThreadMXBean();

    private record Stats(double medianMs, double minMs, double cpuMs, double allocMB) {
        String fmt() {
            return String.format(Locale.ROOT, "%7.2f ms (min %6.2f | cpu %7.1f ms | alloc %6.1f MB)",
                    medianMs, minMs, cpuMs, allocMB);
        }
    }

    public static void main(String[] args) throws Exception {
        MinecraftServer.init();
        MinecraftServer.process().dispatcher().start();
        Frames.prewarm();
        TntBlockStateCodec.prewarm();
        THREAD_MX.setThreadCpuTimeEnabled(true);
        THREAD_MX.setThreadAllocatedMemoryEnabled(true);

        Path workDir = Files.createTempDirectory("tnt-minestom-bench-");
        try {
            System.out.println("=== TNT Minestom vs hollow-cube/polar 1.17.1 Benchmark ===");
            System.out.println("JVM: " + System.getProperty("java.vm.name") + " " + System.getProperty("java.version")
                    + " | CPUs: " + Runtime.getRuntime().availableProcessors()
                    + " | Max Heap: " + (Runtime.getRuntime().maxMemory() >> 20) + " MB");
            System.out.println();

            // Build fixtures from identical live Minestom instances so both formats store exact same data
            List<WorldFixture> fixtures = new ArrayList<>();
            fixtures.add(buildTinyArenaFixture(workDir));

            Path pirateBayTnt = BENCH_WORLDS.resolve("piratebay_boom.tnt");
            if (Files.isRegularFile(pirateBayTnt)) {
                fixtures.add(buildFixtureFromTnt("Pirate Bay", pirateBayTnt, workDir, Integer.MAX_VALUE));
            }

            Path overworldTnt = BENCH_WORLDS.resolve("bod_ow_r32_eager.tnt");
            if (Files.isRegularFile(overworldTnt)) {
                fixtures.add(buildFixtureFromTnt("Overworld 17x17", overworldTnt, workDir, 8));
                fixtures.add(buildFixtureFromTnt("Overworld 33x33", overworldTnt, workDir, 16));
                fixtures.add(buildFixtureFromTnt("Overworld 65x65", overworldTnt, workDir, Integer.MAX_VALUE));
            }

            // 1. Disk size summary
            System.out.println("--- 1. DISK SIZE ---");
            System.out.printf(Locale.ROOT, "%-18s %7s | %10s | %10s | %10s | %10s | %s%n",
                    "World", "Chunks", "Polar", "TNT L7", "TNT Lazy", "TNT L19", "Ratio (Polar/TNT L7)");
            for (WorldFixture f : fixtures) {
                long polarBytes = Files.size(f.polarFile);
                long tntL7Bytes = Files.size(f.tntEagerFile);
                long tntLazyBytes = Files.size(f.tntLazyFile);
                long tntL19Bytes = Files.size(f.tntL19File);
                String extra = f.tntDictFile != null ? String.format(Locale.ROOT, " (dict: %s)", fmtSize(Files.size(f.tntDictFile))) : "";
                System.out.printf(Locale.ROOT, "%-18s %7d | %10s | %10s | %10s | %10s | %.2fx smaller%s%n",
                        f.name, f.chunkCount, fmtSize(polarBytes), fmtSize(tntL7Bytes),
                        fmtSize(tntLazyBytes), fmtSize(tntL19Bytes), (double) polarBytes / tntL7Bytes, extra);
            }
            System.out.println();

            // 2. Full load benchmarks
            System.out.println("--- 2. FULL WORLD LOAD (Disk -> Loaded Minestom Instance) ---");
            for (WorldFixture f : fixtures) {
                int warmup = f.chunkCount > 2000 ? 1 : (f.chunkCount > 500 ? 2 : 3);
                int iters = f.chunkCount > 2000 ? 3 : 5;
                System.out.printf(Locale.ROOT, "[%s - %d chunks]%n", f.name, f.chunkCount);
                System.out.flush();

                Stats polarLoaderStats = null;
                try {
                    polarLoaderStats = bench(warmup, iters, () -> {
                        InstanceContainer inst = newInstance();
                        try {
                            PolarLoader loader = new PolarLoader(f.polarFile);
                            inst.setChunkLoader(loader);
                            loadCoordsParallel(inst, f.coords);
                            return () -> unregister(inst);
                        } catch (Throwable t) {
                            unregister(inst);
                            throw t;
                        }
                    });
                } catch (OutOfMemoryError oom) {
                    gcSettle();
                }

                Stats polarStreamStats = null;
                try {
                    polarStreamStats = bench(warmup, iters, () -> {
                        InstanceContainer inst = newInstance();
                        try {
                            try (FileChannel ch = FileChannel.open(f.polarFile, StandardOpenOption.READ)) {
                                PolarLoader.streamLoad(inst, ch, ch.size(), PolarDataConverter.NOOP, PolarWorldAccess.DEFAULT, true).join();
                            }
                            return () -> unregister(inst);
                        } catch (Throwable t) {
                            unregister(inst);
                            throw t;
                        }
                    });
                } catch (OutOfMemoryError oom) {
                    gcSettle();
                }

                Stats tntEagerStats = bench(warmup, iters, () -> {
                    InstanceContainer inst = newInstance();
                    TntLoader loader = null;
                    try {
                        loader = TntLoader.eager(f.tntEagerFile);
                        inst.setChunkLoader(loader);
                        loadCoordsParallel(inst, f.coords);
                        TntLoader finalLoader = loader;
                        return () -> {
                            finalLoader.close();
                            unregister(inst);
                        };
                    } catch (Throwable t) {
                        if (loader != null) loader.close();
                        unregister(inst);
                        throw t;
                    }
                });

                Stats tntStreamStats = bench(warmup, iters, () -> {
                    InstanceContainer inst = newInstance();
                    try {
                        TntLoader.streamLoad(inst, f.tntEagerFile).join();
                        return () -> unregister(inst);
                    } catch (Throwable t) {
                        unregister(inst);
                        throw t;
                    }
                });

                Stats tntLazyOpenStats = bench(warmup, iters, () -> {
                    TntLoader loader = TntLoader.lazy(f.tntLazyFile);
                    if (loader.world() != null) throw new AssertionError();
                    return loader::close;
                });

                Stats tntLazyAllStats = bench(warmup, iters, () -> {
                    InstanceContainer inst = newInstance();
                    TntLoader loader = null;
                    try {
                        loader = TntLoader.lazy(f.tntLazyFile);
                        inst.setChunkLoader(loader);
                        loadCoordsParallel(inst, f.coords);
                        TntLoader finalLoader = loader;
                        return () -> {
                            finalLoader.close();
                            unregister(inst);
                        };
                    } catch (Throwable t) {
                        if (loader != null) loader.close();
                        unregister(inst);
                        throw t;
                    }
                });

                if (polarLoaderStats != null) {
                    System.out.println("  Polar (PolarLoader)     : " + polarLoaderStats.fmt());
                } else {
                    System.out.println("  Polar (PolarLoader)     : OOM (> 4 GB heap)");
                }
                if (polarStreamStats != null) {
                    System.out.println("  Polar (streamLoad)      : " + polarStreamStats.fmt());
                } else {
                    System.out.println("  Polar (streamLoad)      : OOM (> 4 GB heap)");
                }
                String vsPolarLoader = polarLoaderStats != null
                        ? String.format(Locale.ROOT, "  [%.2fx vs PolarLoader]", polarLoaderStats.medianMs / tntEagerStats.medianMs)
                        : "  [PolarLoader OOM]";
                String vsPolarStream = polarStreamStats != null
                        ? String.format(Locale.ROOT, "  [%.2fx vs Polar streamLoad]", polarStreamStats.medianMs / tntStreamStats.medianMs)
                        : "  [Polar streamLoad OOM]";
                System.out.println("  TNT   (Eager loader)    : " + tntEagerStats.fmt() + vsPolarLoader);
                System.out.println("  TNT   (streamLoad)      : " + tntStreamStats.fmt() + vsPolarStream);
                System.out.println("  TNT   (Lazy open only)  : " + tntLazyOpenStats.fmt());
                System.out.println("  TNT   (Lazy load all)   : " + tntLazyAllStats.fmt());
                System.out.println();
                System.out.flush();
                gcSettle();
            }

            // 3. Full Save benchmarks
            System.out.println("--- 3. FULL WORLD SAVE (Loaded Minestom Instance -> Disk) ---");
            for (WorldFixture f : fixtures) {
                int warmup = f.chunkCount > 1000 ? 1 : 2;
                int iters = f.chunkCount > 1000 ? 3 : 5;
                System.out.printf(Locale.ROOT, "[%s - %d chunks]%n", f.name, f.chunkCount);

                InstanceContainer live = newInstance();
                TntLoader.streamLoad(live, f.tntEagerFile).join();
                List<Chunk> chunks = new ArrayList<>(live.getChunks());

                Path polarSavePath = workDir.resolve(f.slug + "_save.polar");
                Path tntSaveL7Path = workDir.resolve(f.slug + "_save_l7.tnt");
                Path tntSaveL1Path = workDir.resolve(f.slug + "_save_l1.tnt");

                Stats polarSave = bench(warmup, iters, () -> {
                    Files.deleteIfExists(polarSavePath);
                    // Note: PolarLoader.saveInstance() already invokes saveChunks(inst.getChunks()), so call saveInstance once!
                    PolarLoader saver = new PolarLoader(polarSavePath, new PolarWorld());
                    saver.saveInstance(live);
                    return null;
                });

                Stats tntSaveL7 = bench(warmup, iters, () -> {
                    Files.deleteIfExists(tntSaveL7Path);
                    try (TntLoader saver = new TntLoader(tntSaveL7Path).setCompressionLevel(7)) {
                        saver.saveInstance(live);
                        saver.saveChunks(chunks);
                    }
                    return null;
                });

                Stats tntSaveL1 = bench(warmup, iters, () -> {
                    Files.deleteIfExists(tntSaveL1Path);
                    try (TntLoader saver = new TntLoader(tntSaveL1Path).setCompressionLevel(1)) {
                        saver.saveInstance(live);
                        saver.saveChunks(chunks);
                    }
                    return null;
                });

                System.out.println("  Polar (default ZSTD)    : " + polarSave.fmt());
                System.out.println("  TNT   (ZSTD-7)          : " + tntSaveL7.fmt()
                        + String.format(Locale.ROOT, "  [%.2fx vs Polar]", polarSave.medianMs / tntSaveL7.medianMs));
                System.out.println("  TNT   (ZSTD-1 fast)     : " + tntSaveL1.fmt()
                        + String.format(Locale.ROOT, "  [%.2fx vs Polar | %s]", polarSave.medianMs / tntSaveL1.medianMs, fmtSize(Files.size(tntSaveL1Path))));
                System.out.println();
                System.out.flush();
                unregister(live);
                gcSettle();
            }

            // 4. Teleport (partial 21x21 load) & 1-Block Incremental Save on 33x33 & 65x65 Overworld
            WorldFixture ow33 = fixtures.stream().filter(f -> f.name.equals("Overworld 33x33")).findFirst().orElse(null);
            WorldFixture ow65 = fixtures.stream().filter(f -> f.name.equals("Overworld 65x65")).findFirst().orElse(null);
            for (WorldFixture ow : List.of(ow33, ow65)) {
                if (ow == null) continue;
                System.out.println("--- 4. PARTIAL TELEPORT (21x21 = 441 chunks) & 1-BLOCK INCREMENTAL SAVE (" + ow.name + ") ---");
                List<int[]> tpCoords = new ArrayList<>();
                for (int cx = -10; cx <= 10; cx++) {
                    for (int cz = -10; cz <= 10; cz++) {
                        tpCoords.add(new int[]{cx, cz});
                    }
                }

                Path regDir = workDir.resolve(ow.slug + "_regional");
                {
                    InstanceContainer tmp = newInstance();
                    TntLoader.streamLoad(tmp, ow.tntEagerFile).join();
                    try (TntLoader regSaver = TntLoader.regional(regDir, 5).setCompressionLevel(7)) {
                        regSaver.saveInstance(tmp);
                        regSaver.saveChunks(new ArrayList<>(tmp.getChunks()));
                    }
                    unregister(tmp);
                }

                Stats polarTp = null;
                try {
                    polarTp = bench(2, 5, () -> {
                        InstanceContainer inst = newInstance();
                        try {
                            PolarLoader loader = new PolarLoader(ow.polarFile);
                            inst.setChunkLoader(loader);
                            loadCoordsParallel(inst, tpCoords);
                            return () -> unregister(inst);
                        } catch (Throwable t) {
                            unregister(inst);
                            throw t;
                        }
                    });
                } catch (OutOfMemoryError oom) {
                    gcSettle();
                }

                Stats tntLazyTp = bench(2, 5, () -> {
                    InstanceContainer inst = newInstance();
                    TntLoader loader = TntLoader.lazy(ow.tntLazyFile);
                    inst.setChunkLoader(loader);
                    loadCoordsParallel(inst, tpCoords);
                    return () -> {
                        loader.close();
                        unregister(inst);
                    };
                });

                Stats tntRegTp = bench(2, 5, () -> {
                    InstanceContainer inst = newInstance();
                    TntLoader loader = TntLoader.of(regDir);
                    inst.setChunkLoader(loader);
                    loadCoordsParallel(inst, tpCoords);
                    return () -> {
                        loader.close();
                        unregister(inst);
                    };
                });

                if (polarTp != null) {
                    System.out.println("  Teleport 441ch - Polar (must decode full file): " + polarTp.fmt());
                    System.out.println("  Teleport 441ch - TNT Lazy single-file         : " + tntLazyTp.fmt()
                            + String.format(Locale.ROOT, "  [%.2fx vs Polar]", polarTp.medianMs / tntLazyTp.medianMs));
                    System.out.println("  Teleport 441ch - TNT Regional 32x32           : " + tntRegTp.fmt()
                            + String.format(Locale.ROOT, "  [%.2fx vs Polar]", polarTp.medianMs / tntRegTp.medianMs));
                } else {
                    System.out.println("  Teleport 441ch - Polar (must decode full file): OOM (> 4 GB heap)");
                    System.out.println("  Teleport 441ch - TNT Lazy single-file         : " + tntLazyTp.fmt());
                    System.out.println("  Teleport 441ch - TNT Regional 32x32           : " + tntRegTp.fmt());
                }

                // 1-block incremental save
                Path polarIncFile = workDir.resolve(ow.slug + "_inc.polar");
                Path tntLazyIncFile = workDir.resolve(ow.slug + "_inc_lazy.tnt");
                Files.copy(ow.polarFile, polarIncFile);
                Files.copy(ow.tntLazyFile, tntLazyIncFile);

                int[] toggle = {0};
                Stats polar1Edit = null;
                InstanceContainer polarIncInst = null;
                try {
                    polarIncInst = newInstance();
                    PolarLoader polarIncLoader = new PolarLoader(polarIncFile);
                    polarIncInst.setChunkLoader(polarIncLoader);
                    Chunk polarTarget = polarIncInst.loadChunk(0, 0).join();
                    InstanceContainer finalPolarInst = polarIncInst;
                    polar1Edit = bench(1, 3, () -> {
                        finalPolarInst.setBlock(0, 64, 0, (++toggle[0] & 1) == 0 ? Block.GOLD_BLOCK : Block.DIAMOND_BLOCK);
                        polarIncLoader.saveChunks(List.of(polarTarget));
                        return null;
                    });
                } catch (OutOfMemoryError oom) {
                    MinecraftServer.process().dispatcher().refreshThreads();
                    System.gc();
                } finally {
                    if (polarIncInst != null) unregister(polarIncInst);
                }

                InstanceContainer tntLazyIncInst = newInstance();
                TntLoader tntLazyIncLoader = TntLoader.lazy(tntLazyIncFile);
                tntLazyIncInst.setChunkLoader(tntLazyIncLoader);
                Chunk tntLazyTarget = tntLazyIncInst.loadChunk(0, 0).join();

                InstanceContainer tntRegIncInst = newInstance();
                TntLoader tntRegIncLoader = TntLoader.of(regDir);
                tntRegIncInst.setChunkLoader(tntRegIncLoader);
                Chunk tntRegTarget = tntRegIncInst.loadChunk(0, 0).join();

                Stats tntLazy1Edit = bench(2, 5, () -> {
                    tntLazyIncInst.setBlock(0, 64, 0, (++toggle[0] & 1) == 0 ? Block.GOLD_BLOCK : Block.DIAMOND_BLOCK);
                    tntLazyIncLoader.saveChunk(tntLazyTarget);
                    return null;
                });

                Stats tntReg1Edit = bench(2, 5, () -> {
                    tntRegIncInst.setBlock(0, 64, 0, (++toggle[0] & 1) == 0 ? Block.GOLD_BLOCK : Block.DIAMOND_BLOCK);
                    tntRegIncLoader.saveChunk(tntRegTarget);
                    return null;
                });

                if (polar1Edit != null) {
                    System.out.println("  1-block save - Polar (rewrites full world)    : " + polar1Edit.fmt());
                    System.out.println("  1-block save - TNT Lazy single-file (transfer): " + tntLazy1Edit.fmt()
                            + String.format(Locale.ROOT, "  [%.2fx vs Polar]", polar1Edit.medianMs / tntLazy1Edit.medianMs));
                    System.out.println("  1-block save - TNT Regional 32x32 (1 region)  : " + tntReg1Edit.fmt()
                            + String.format(Locale.ROOT, "  [%.2fx vs Polar]", polar1Edit.medianMs / tntReg1Edit.medianMs));
                } else {
                    System.out.println("  1-block save - Polar (rewrites full world)    : OOM (> 4 GB heap)");
                    System.out.println("  1-block save - TNT Lazy single-file (transfer): " + tntLazy1Edit.fmt());
                    System.out.println("  1-block save - TNT Regional 32x32 (1 region)  : " + tntReg1Edit.fmt());
                }

                tntLazyIncLoader.close();
                tntRegIncLoader.close();
                unregister(tntLazyIncInst);
                unregister(tntRegIncInst);
                System.out.println();
                System.out.flush();
                gcSettle();
            }

            // 5. Multi-Arena Cloning (8x copies of Pirate Bay)
            WorldFixture pirate = fixtures.stream().filter(f -> f.name.equals("Pirate Bay")).findFirst().orElse(null);
            if (pirate != null) {
                System.out.println("--- 5. MULTI-ARENA CLONING (8x live InstanceContainer copies of Pirate Bay) ---");
                PolarWorld polarTemplate = new PolarLoader(pirate.polarFile).world();
                TntWorld tntTemplate = MinestomTntReader.read(pirate.tntEagerFile);

                Stats polarClone = bench(2, 5, () -> {
                    List<InstanceContainer> arenas = new ArrayList<>(8);
                    for (int i = 0; i < 8; i++) {
                        InstanceContainer inst = newInstance();
                        inst.setChunkLoader(new PolarLoader(polarTemplate));
                        loadCoordsParallel(inst, pirate.coords);
                        arenas.add(inst);
                    }
                    return () -> arenas.forEach(PolarVsTntBenchmark::unregister);
                });

                Stats tntClone = bench(2, 5, () -> {
                    List<InstanceContainer> arenas = new ArrayList<>(8);
                    for (int i = 0; i < 8; i++) {
                        InstanceContainer inst = newInstance();
                        try (TntLoader loader = new TntLoader(tntTemplate)) {
                            loader.loadAll(inst).join();
                        }
                        arenas.add(inst);
                    }
                    return () -> arenas.forEach(PolarVsTntBenchmark::unregister);
                });

                // Measure live retained heap of template + 8 loaded instances
                long polarHeap = measureRetainedHeap(() -> {
                    PolarWorld tpl = new PolarLoader(pirate.polarFile).world();
                    List<InstanceContainer> arenas = new ArrayList<>(8);
                    for (int i = 0; i < 8; i++) {
                        InstanceContainer inst = newInstance();
                        inst.setChunkLoader(new PolarLoader(tpl));
                        loadCoordsParallel(inst, pirate.coords);
                        arenas.add(inst);
                    }
                    return new Object[]{tpl, arenas};
                }, obj -> {
                    @SuppressWarnings("unchecked")
                    List<InstanceContainer> arenas = (List<InstanceContainer>) ((Object[]) obj)[1];
                    arenas.forEach(PolarVsTntBenchmark::unregister);
                });

                long tntHeap = measureRetainedHeap(() -> {
                    TntWorld tpl = MinestomTntReader.read(pirate.tntEagerFile);
                    List<InstanceContainer> arenas = new ArrayList<>(8);
                    for (int i = 0; i < 8; i++) {
                        InstanceContainer inst = newInstance();
                        try (TntLoader loader = new TntLoader(tpl)) {
                            loader.loadAll(inst).join();
                        }
                        arenas.add(inst);
                    }
                    return new Object[]{tpl, arenas};
                }, obj -> {
                    @SuppressWarnings("unchecked")
                    List<InstanceContainer> arenas = (List<InstanceContainer>) ((Object[]) obj)[1];
                    arenas.forEach(PolarVsTntBenchmark::unregister);
                });

                System.out.println("  Polar 8x clone : " + polarClone.fmt()
                        + String.format(Locale.ROOT, " | live heap %.1f MB", polarHeap / (1024.0 * 1024.0)));
                System.out.println("  TNT   8x clone : " + tntClone.fmt()
                        + String.format(Locale.ROOT, " | live heap %.1f MB  [%.2fx faster]",
                        tntHeap / (1024.0 * 1024.0), polarClone.medianMs / tntClone.medianMs));
            }
        } finally {
            MinecraftServer.process().dispatcher().shutdown();
            deleteRecursive(workDir);
        }
    }

    private record WorldFixture(String name, String slug, int chunkCount, List<int[]> coords,
                                Path polarFile, Path tntEagerFile, Path tntLazyFile,
                                Path tntL19File, Path tntDictFile) {
    }

    private static WorldFixture buildTinyArenaFixture(Path workDir) throws Exception {
        InstanceContainer inst = newInstance();
        List<int[]> coords = new ArrayList<>();
        List<Chunk> chunks = new ArrayList<>();
        for (int cx = -2; cx < 2; cx++) {
            for (int cz = -2; cz < 2; cz++) {
                Chunk c = inst.loadChunk(cx, cz).join();
                c.lockWriteLock();
                try {
                    for (int x = 0; x < 16; x++) {
                        for (int z = 0; z < 16; z++) {
                            c.setBlock(x, 60, z, Block.STONE_BRICKS);
                            c.setBlock(x, 61, z, ((x + z) & 1) == 0 ? Block.POLISHED_ANDESITE : Block.SMOOTH_STONE);
                            if (x == 0 || z == 0) {
                                c.setBlock(x, 62, z, Block.OAK_FENCE);
                            }
                            c.setBiome(x, 60, z, Biome.PLAINS);
                        }
                    }
                    if (cx == 0 && cz == 0) {
                        c.setBlock(8, 62, 8, Block.CHEST
                                .withHandler(MinecraftServer.getBlockManager().getHandlerOrDummy("minecraft:chest"))
                                .withNbt(CompoundBinaryTag.builder().putString("CustomName", "\"Arena Chest\"").build()));
                    }
                    c.getSection(4).setSkyLight(LightArrays.FULL);
                } finally {
                    c.unlockWriteLock();
                }
                coords.add(new int[]{cx, cz});
                chunks.add(c);
            }
        }
        WorldFixture f = writeAllFormats("Tiny Arena 4x4", "tiny", inst, chunks, coords, workDir, true);
        unregister(inst);
        return f;
    }

    private static WorldFixture buildFixtureFromTnt(String name, Path sourceTnt, Path workDir, int maxAbsCoord) throws Exception {
        InstanceContainer inst = newInstance();
        TntLoader.streamLoad(inst, sourceTnt).join();
        List<Chunk> chunks = new ArrayList<>();
        List<int[]> coords = new ArrayList<>();
        List<Chunk> toUnload = new ArrayList<>();
        for (Chunk c : inst.getChunks()) {
            if (Math.abs(c.getChunkX()) <= maxAbsCoord && Math.abs(c.getChunkZ()) <= maxAbsCoord) {
                chunks.add(c);
                coords.add(new int[]{c.getChunkX(), c.getChunkZ()});
            } else {
                toUnload.add(c);
            }
        }
        // Unload chunks outside the slice so PolarLoader.saveInstance() only saves the exact slice!
        for (Chunk c : toUnload) inst.unloadChunk(c);
        String slug = name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "_");
        WorldFixture f = writeAllFormats(name, slug, inst, chunks, coords, workDir, false);
        unregister(inst);
        return f;
    }

    private static WorldFixture writeAllFormats(String name, String slug, InstanceContainer inst,
                                                List<Chunk> chunks, List<int[]> coords,
                                                Path workDir, boolean includeDict) throws Exception {
        Path polarFile = workDir.resolve(slug + ".polar");
        Path tntEager = workDir.resolve(slug + "_l7.tnt");
        Path tntLazy = workDir.resolve(slug + "_lazy.tnt");
        Path tntL19 = workDir.resolve(slug + "_l19.tnt");
        Path tntDict = includeDict ? workDir.resolve(slug + "_dict.tnt") : null;

        PolarLoader polarSaver = new PolarLoader(polarFile, new PolarWorld());
        polarSaver.saveInstance(inst);

        try (TntLoader s = new TntLoader(tntEager).setCompressionLevel(7).setGroupSize(64)) {
            s.saveInstance(inst);
            s.saveChunks(chunks);
        }
        try (TntLoader s = new TntLoader(tntLazy).setCompressionLevel(7).setGroupSize(16)) {
            s.saveInstance(inst);
            s.saveChunks(chunks);
        }
        try (TntLoader s = new TntLoader(tntL19).setCompressionLevel(19).setGroupSize(64)) {
            s.saveInstance(inst);
            s.saveChunks(chunks);
        }
        if (tntDict != null) {
            try (TntLoader s = new TntLoader(tntDict).setCompression(CompressionType.ZSTD_DICT).setCompressionLevel(19).setGroupSize(64)) {
                s.saveInstance(inst);
                s.saveChunks(chunks);
            }
        }
        return new WorldFixture(name, slug, chunks.size(), coords, polarFile, tntEager, tntLazy, tntL19, tntDict);
    }

    private static void loadCoordsParallel(InstanceContainer inst, List<int[]> coords) {
        CompletableFuture<?>[] futures = new CompletableFuture<?>[coords.size()];
        for (int i = 0; i < coords.size(); i++) {
            int[] xy = coords.get(i);
            futures[i] = inst.loadChunk(xy[0], xy[1]);
        }
        CompletableFuture.allOf(futures).join();
    }

    private static InstanceContainer newInstance() {
        return MinecraftServer.getInstanceManager().createInstanceContainer(DimensionType.OVERWORLD);
    }

    private static void unregister(InstanceContainer inst) {
        MinecraftServer.getInstanceManager().unregisterInstance(inst);
        MinecraftServer.process().dispatcher().updateAndAwait(System.currentTimeMillis());
    }

    @FunctionalInterface
    private interface BenchAction {
        Runnable run() throws Exception;
    }

    @FunctionalInterface
    private interface HeapSupplier {
        Object get() throws Exception;
    }

    private static Stats bench(int warmup, int iters, BenchAction action) throws Exception {
        for (int i = 0; i < warmup; i++) {
            Runnable cleanup = action.run();
            if (cleanup != null) cleanup.run();
        }
        double[] wallMs = new double[iters];
        double[] cpuMs = new double[iters];
        double[] allocMB = new double[iters];
        for (int i = 0; i < iters; i++) {
            long cpuBefore = totalThreadCpuNanos();
            long allocBefore = totalThreadAllocBytes();
            long t0 = System.nanoTime();
            Runnable cleanup = action.run();
            long t1 = System.nanoTime();
            long cpuAfter = totalThreadCpuNanos();
            long allocAfter = totalThreadAllocBytes();
            if (cleanup != null) cleanup.run();
            wallMs[i] = (t1 - t0) / 1e6;
            cpuMs[i] = Math.max(0L, cpuAfter - cpuBefore) / 1e6;
            allocMB[i] = Math.max(0L, allocAfter - allocBefore) / (1024.0 * 1024.0);
        }
        Arrays.sort(wallMs);
        Arrays.sort(cpuMs);
        Arrays.sort(allocMB);
        int mid = iters / 2;
        return new Stats(wallMs[mid], wallMs[0], cpuMs[mid], allocMB[mid]);
    }

    private static long measureRetainedHeap(HeapSupplier supplier, java.util.function.Consumer<Object> cleanup) throws Exception {
        gcSettle();
        long before = usedHeap();
        Object held = supplier.get();
        gcSettle();
        long after = usedHeap();
        long delta = Math.max(0L, after - before);
        cleanup.accept(held);
        held = null;
        gcSettle();
        return delta;
    }

    private static void gcSettle() throws InterruptedException {
        for (int i = 0; i < 3; i++) {
            System.gc();
            Thread.sleep(30);
        }
    }

    private static long usedHeap() {
        Runtime rt = Runtime.getRuntime();
        return rt.totalMemory() - rt.freeMemory();
    }

    private static long totalThreadCpuNanos() {
        long sum = 0;
        for (long id : THREAD_MX.getAllThreadIds()) {
            long t = THREAD_MX.getThreadCpuTime(id);
            if (t > 0) sum += t;
        }
        return sum;
    }

    private static long totalThreadAllocBytes() {
        long[] ids = THREAD_MX.getAllThreadIds();
        long[] bytes = THREAD_MX.getThreadAllocatedBytes(ids);
        long sum = 0;
        for (long b : bytes) if (b > 0) sum += b;
        return sum;
    }

    private static String fmtSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        return String.format(Locale.ROOT, "%.2f MB", bytes / (1024.0 * 1024.0));
    }

    private static void deleteRecursive(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        }
    }
}
