package dev.emortal.tnt.minestom;

import dev.emortal.tnt.core.format.CompressionType;
import dev.emortal.tnt.core.source.BytesTntSource;
import dev.emortal.tnt.core.source.DirectoryTntSource;
import dev.emortal.tnt.core.util.LightArrays;
import net.hollowcube.polar.PolarLoader;
import net.hollowcube.polar.PolarWorld;
import net.kyori.adventure.nbt.*;
import net.minestom.server.MinecraftServer;
import net.minestom.server.instance.Chunk;
import net.minestom.server.instance.Instance;
import net.minestom.server.instance.InstanceContainer;
import net.minestom.server.instance.Section;
import net.minestom.server.instance.block.Block;
import net.minestom.server.world.DimensionType;
import net.minestom.server.world.biome.Biome;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;

class TntMinestomTest {
    private static final Path BENCH_WORLDS = Path.of("../build/bench/worlds");

    @BeforeAll
    static void initServer() {
        if (MinecraftServer.process() == null) {
            MinecraftServer.init();
        }
    }

    private static InstanceContainer newInstance() {
        return MinecraftServer.getInstanceManager().createInstanceContainer(DimensionType.OVERWORLD);
    }

    @Test
    void roundTripBlocksBiomesNbtLightHeightmapsAndUserData(@TempDir Path tempDir) throws Exception {
        InstanceContainer src = newInstance();
        int plainsId = MinecraftServer.getBiomeRegistry().getId(Biome.PLAINS);
        int desertId = MinecraftServer.getBiomeRegistry().getId(Biome.DESERT);
        int forestId = MinecraftServer.getBiomeRegistry().getId(Biome.FOREST);

        // Populate 4 chunks with diverse block states, biomes, block entities + rich NBT, and light
        List<Chunk> chunks = new ArrayList<>();
        for (int cx = -1; cx <= 0; cx++) {
            for (int cz = -1; cz <= 0; cz++) {
                Chunk chunk = src.loadChunk(cx, cz).join();
                chunk.lockWriteLock();
                try {
                    for (int x = 0; x < 16; x++) {
                        for (int z = 0; z < 16; z++) {
                            chunk.setBlock(x, -64, z, Block.BEDROCK);
                            chunk.setBlock(x, 0, z, Block.STONE);
                            chunk.setBlock(x, 1, z, Block.OAK_STAIRS
                                    .withProperty("facing", (x & 1) == 0 ? "north" : "east")
                                    .withProperty("half", (z & 1) == 0 ? "bottom" : "top"));
                            chunk.setBiome(x, 0, z, (x < 8) ? Biome.DESERT : Biome.FOREST);
                            chunk.setBiome(x, 64, z, Biome.PLAINS);
                        }
                    }
                    CompoundBinaryTag richNbt = CompoundBinaryTag.builder()
                            .putByte("b", (byte) 42)
                            .putShort("s", (short) -1234)
                            .putInt("i", 987654)
                            .putLong("l", 12345678901234L)
                            .putFloat("f", 3.5f)
                            .putDouble("d", -99.25)
                            .putString("str", "hello-tnt-" + cx + "," + cz)
                            .putByteArray("ba", new byte[]{1, 2, 3, -4})
                            .putIntArray("ia", new int[]{10, -20, 30})
                            .putLongArray("la", new long[]{100L, -200L})
                            .put("nested", CompoundBinaryTag.builder().putString("k", "v").build())
                            .put("list", ListBinaryTag.builder(BinaryTagTypes.STRING)
                                    .add(StringBinaryTag.stringBinaryTag("one"))
                                    .add(StringBinaryTag.stringBinaryTag("two"))
                                    .build())
                            .put("mixed", ListBinaryTag.heterogeneousListBinaryTag()
                                    .add(IntBinaryTag.intBinaryTag(7))
                                    .add(StringBinaryTag.stringBinaryTag("seven"))
                                    .build())
                            .build();
                    chunk.setBlock(3, 2, 5, Block.CHEST
                            .withProperty("facing", "south")
                            .withHandler(MinecraftServer.getBlockManager().getHandlerOrDummy("minecraft:chest"))
                            .withNbt(richNbt));

                    // Custom light pattern
                    byte[] customBlockLight = new byte[LightArrays.LIGHT_LENGTH];
                    for (int i = 0; i < customBlockLight.length; i++) {
                        customBlockLight[i] = (byte) ((i & 0xF) | (((i + 3) & 0xF) << 4));
                    }
                    chunk.getSection(0).setBlockLight(customBlockLight);
                    chunk.getSection(1).setSkyLight(LightArrays.FULL);
                } finally {
                    chunk.unlockWriteLock();
                }
                chunks.add(chunk);
            }
        }

        TntWorldAccess access = new TntWorldAccess() {
            @Override
            public void loadWorldData(Instance instance, byte[] userData) {
                assertEquals("world-meta-v1", new String(userData, StandardCharsets.UTF_8));
            }

            @Override
            public byte[] saveWorldData(Instance instance) {
                return "world-meta-v1".getBytes(StandardCharsets.UTF_8);
            }

            @Override
            public void loadChunkData(Chunk chunk, byte[] userData) {
                assertEquals("chunk:" + chunk.getChunkX() + ":" + chunk.getChunkZ(),
                        new String(userData, StandardCharsets.UTF_8));
            }

            @Override
            public byte[] saveChunkData(Chunk chunk) {
                return ("chunk:" + chunk.getChunkX() + ":" + chunk.getChunkZ()).getBytes(StandardCharsets.UTF_8);
            }
        };

        for (CompressionType comp : CompressionType.values()) {
            Path file = tempDir.resolve("test_" + comp.name().toLowerCase(Locale.ROOT) + ".tnt");
            try (TntLoader saver = new TntLoader(file)
                    .setCompression(comp)
                    .setCompressionLevel(comp == CompressionType.NONE ? 0 : 3)
                    .setWorldAccess(access)) {
                saver.saveInstance(src);
                saver.saveChunks(chunks);
            }

            assertTrue(Files.isRegularFile(file) && Files.size(file) > 0);

            // Verify eager reload
            InstanceContainer dst = newInstance();
            try (TntLoader loader = TntLoader.eager(file).setWorldAccess(access)) {
                dst.setChunkLoader(loader);
                loader.loadInstance(dst);
                for (Chunk expected : chunks) {
                    Chunk actual = dst.loadChunk(expected.getChunkX(), expected.getChunkZ()).join();
                    assertChunksEqual(expected, actual, plainsId, desertId, forestId);
                }
            }
        }
    }

    @Test
    void lazyLoadConcurrentAndIncrementalSave(@TempDir Path tempDir) throws Exception {
        InstanceContainer src = newInstance();
        List<Chunk> chunks = new ArrayList<>();
        for (int cx = 0; cx < 8; cx++) {
            for (int cz = 0; cz < 8; cz++) {
                Chunk c = src.loadChunk(cx, cz).join();
                c.lockWriteLock();
                try {
                    for (int x = 0; x < 16; x++) {
                        for (int z = 0; z < 16; z++) {
                            c.setBlock(x, 0, z, Block.GRASS_BLOCK);
                            c.setBlock(x, -1, z, Block.DIRT);
                        }
                    }
                    c.setBlock(0, 1, 0, ((cx + cz) & 1) == 0 ? Block.OAK_LOG : Block.BIRCH_LOG);
                } finally {
                    c.unlockWriteLock();
                }
                chunks.add(c);
            }
        }

        Path file = tempDir.resolve("lazy_inc.tnt");
        try (TntLoader saver = TntLoader.lazy(file).setGroupSize(16)) {
            saver.saveInstance(src);
            saver.saveChunks(chunks);
        }

        // Load all 64 chunks concurrently in lazy mode
        InstanceContainer lazyInst = newInstance();
        try (TntLoader lazyLoader = TntLoader.lazy(file)) {
            lazyInst.setChunkLoader(lazyLoader);
            List<CompletableFuture<Chunk>> futures = new ArrayList<>();
            for (int cx = 0; cx < 8; cx++) {
                for (int cz = 0; cz < 8; cz++) {
                    futures.add(lazyInst.loadChunk(cx, cz));
                }
            }
            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();

            // Verify blocks
            assertEquals(Block.OAK_LOG, lazyInst.getBlock(0, 1, 0));
            assertEquals(Block.BIRCH_LOG, lazyInst.getBlock(16, 1, 0));
            assertNull(lazyLoader.loadChunk(lazyInst, 99, 99));

            // Edit 1 block in 1 chunk and save incrementally
            lazyInst.setBlock(5, 10, 5, Block.DIAMOND_BLOCK);
            Chunk edited = lazyInst.getChunk(0, 0);
            assertNotNull(edited);
            lazyLoader.saveChunk(edited);
        }

        // Reload fresh and verify both edited chunk and untouched chunks
        InstanceContainer verifyInst = newInstance();
        try (TntLoader verifyLoader = TntLoader.eager(file)) {
            verifyInst.setChunkLoader(verifyLoader);
            verifyInst.loadChunk(0, 0).join();
            verifyInst.loadChunk(7, 7).join();
            assertEquals(Block.DIAMOND_BLOCK, verifyInst.getBlock(5, 10, 5));
            assertEquals(Block.OAK_LOG, verifyInst.getBlock(0, 1, 0));
            assertEquals(Block.OAK_LOG, verifyInst.getBlock(7 * 16, 1, 7 * 16));
            assertEquals(Block.GRASS_BLOCK, verifyInst.getBlock(7 * 16 + 8, 0, 7 * 16 + 8));
        }
    }

    @Test
    void regionalDirectorySaveAndPartialRegionUpdate(@TempDir Path tempDir) throws Exception {
        Path worldDir = tempDir.resolve("regional_world");
        InstanceContainer src = newInstance();
        List<Chunk> chunks = new ArrayList<>();
        // Span 4 regions with regionShift=4 (16x16 chunks per region)
        int[][] coords = {{0, 0}, {1, 2}, {16, 0}, {0, 16}, {-1, -1}};
        for (int[] xy : coords) {
            Chunk c = src.loadChunk(xy[0], xy[1]).join();
            src.setBlock(xy[0] * 16 + 4, 64, xy[1] * 16 + 4, Block.EMERALD_BLOCK);
            chunks.add(c);
        }

        try (TntLoader reg = TntLoader.regional(worldDir, 4)) {
            reg.saveInstance(src);
            reg.saveChunks(chunks);
        }

        assertTrue(DirectoryTntSource.isRegionalWorld(worldDir));
        assertTrue(Files.isRegularFile(worldDir.resolve("r.0.0.tnt")));
        assertTrue(Files.isRegularFile(worldDir.resolve("r.1.0.tnt")));
        assertTrue(Files.isRegularFile(worldDir.resolve("r.0.1.tnt")));
        assertTrue(Files.isRegularFile(worldDir.resolve("r.-1.-1.tnt")));

        long untouchedBefore = Files.getLastModifiedTime(worldDir.resolve("r.1.0.tnt")).toMillis();

        // Auto-detect regional directory via TntLoader.of(Path)
        InstanceContainer loaded = newInstance();
        try (TntLoader reg = TntLoader.of(worldDir)) {
            assertTrue(reg.isRegional());
            loaded.setChunkLoader(reg);
            for (int[] xy : coords) {
                loaded.loadChunk(xy[0], xy[1]).join();
                assertEquals(Block.EMERALD_BLOCK, loaded.getBlock(xy[0] * 16 + 4, 64, xy[1] * 16 + 4));
            }
            // Modify only chunk (0, 0) in region (0, 0)
            loaded.setBlock(4, 65, 4, Block.GOLD_BLOCK);
            Chunk c00 = loaded.getChunk(0, 0);
            assertNotNull(c00);
            reg.saveChunk(c00);
        }

        assertEquals(untouchedBefore, Files.getLastModifiedTime(worldDir.resolve("r.1.0.tnt")).toMillis());

        // Reload and verify
        InstanceContainer verify = newInstance();
        try (TntLoader reg = TntLoader.of(worldDir)) {
            verify.setChunkLoader(reg);
            verify.loadChunk(0, 0).join();
            verify.loadChunk(16, 0).join();
            verify.loadChunk(-1, -1).join();
            assertEquals(Block.GOLD_BLOCK, verify.getBlock(4, 65, 4));
            assertEquals(Block.EMERALD_BLOCK, verify.getBlock(16 * 16 + 4, 64, 4));
            assertEquals(Block.EMERALD_BLOCK, verify.getBlock(-16 + 4, 64, -16 + 4));
        }
    }

    @Test
    void multiArenaCloningIsIsolated(@TempDir Path tempDir) throws Exception {
        InstanceContainer src = newInstance();
        Chunk c = src.loadChunk(0, 0).join();
        c.lockWriteLock();
        try {
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    c.setBlock(x, 0, z, Block.STONE);
                }
            }
        } finally {
            c.unlockWriteLock();
        }
        BytesTntSource mem = new BytesTntSource();
        try (TntLoader saver = new TntLoader(mem)) {
            saver.saveChunk(c);
        }

        TntWorld template = MinestomTntReader.read(mem);
        InstanceContainer arena1 = newInstance();
        InstanceContainer arena2 = newInstance();
        try (TntLoader l1 = new TntLoader(template); TntLoader l2 = new TntLoader(template)) {
            l1.loadAll(arena1).join();
            l2.loadAll(arena2).join();
        }

        arena1.setBlock(5, 0, 5, Block.TNT);
        assertEquals(Block.TNT, arena1.getBlock(5, 0, 5));
        assertEquals(Block.STONE, arena2.getBlock(5, 0, 5));
    }

    @Test
    void readsPaperGeneratedTntWorldsAndMatchesPolar(@TempDir Path tempDir) throws Exception {
        Path paperWorld = BENCH_WORLDS.resolve("piratebay_boom.tnt");
        if (!Files.isRegularFile(paperWorld)) return;

        // 1. Stream-load Paper-generated .tnt directly into Minestom
        InstanceContainer tntInst = newInstance();
        int count = TntLoader.streamLoad(tntInst, paperWorld).join();
        assertTrue(count > 100, "Expected Pirate Bay to have >100 chunks, got " + count);

        // 2. Save the exact same Minestom instance to BOTH .tnt and .polar
        Path tntOut = tempDir.resolve("piratebay_minestom.tnt");
        Path polarOut = tempDir.resolve("piratebay_minestom.polar");
        List<Chunk> allChunks = new ArrayList<>(tntInst.getChunks());

        try (TntLoader tntSaver = new TntLoader(tntOut)) {
            tntSaver.saveInstance(tntInst);
            tntSaver.saveChunks(allChunks);
        }

        PolarLoader polarSaver = new PolarLoader(polarOut, new PolarWorld());
        polarSaver.saveInstance(tntInst);
        polarSaver.saveChunks(allChunks);

        assertTrue(Files.size(tntOut) < Files.size(polarOut),
                "Expected TNT (" + Files.size(tntOut) + ") to be smaller than Polar (" + Files.size(polarOut) + ")");

        // 3. Reload BOTH and verify 100% block equality on sampled chunks
        InstanceContainer tntReloaded = newInstance();
        TntLoader.streamLoad(tntReloaded, tntOut).join();

        InstanceContainer polarReloaded = newInstance();
        PolarLoader polarLoader = new PolarLoader(polarOut);
        polarReloaded.setChunkLoader(polarLoader);
        for (Chunk orig : allChunks) {
            Chunk tc = tntReloaded.getChunk(orig.getChunkX(), orig.getChunkZ());
            Chunk pc = polarReloaded.loadChunk(orig.getChunkX(), orig.getChunkZ()).join();
            assertNotNull(tc);
            assertNotNull(pc);
            tc.lockReadLock();
            pc.lockReadLock();
            try {
                for (int y = 0; y < 64; y += 7) {
                    for (int x = 0; x < 16; x += 3) {
                        for (int z = 0; z < 16; z += 3) {
                            assertEquals(pc.getBlock(x, y, z).stateId(), tc.getBlock(x, y, z).stateId(),
                                    "Block mismatch at (" + orig.getChunkX() + "," + orig.getChunkZ() + ") " + x + "," + y + "," + z);
                        }
                    }
                }
            } finally {
                pc.unlockReadLock();
                tc.unlockReadLock();
            }
        }
    }

    private static void assertChunksEqual(Chunk expected, Chunk actual, int plainsId, int desertId, int forestId) {
        assertEquals(expected.getChunkX(), actual.getChunkX());
        assertEquals(expected.getChunkZ(), actual.getChunkZ());

        expected.lockReadLock();
        actual.lockReadLock();
        try {
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    assertEquals(expected.getBlock(x, -64, z), actual.getBlock(x, -64, z));
                    assertEquals(expected.getBlock(x, 0, z), actual.getBlock(x, 0, z));
                    assertEquals(expected.getBlock(x, 1, z), actual.getBlock(x, 1, z));
                    assertEquals(expected.getBiome(x, 0, z), actual.getBiome(x, 0, z));
                    assertEquals(expected.getBiome(x, 64, z), actual.getBiome(x, 64, z));
                }
            }

            Block expChest = expected.getBlock(3, 2, 5);
            Block actChest = actual.getBlock(3, 2, 5);
            assertEquals(expChest.stateId(), actChest.stateId());
            assertEquals(expChest.nbt(), actChest.nbt());

            Section expS0 = expected.getSection(0);
            Section actS0 = actual.getSection(0);
            assertArrayEquals(expS0.blockLight().array(), actS0.blockLight().array());
            assertArrayEquals(expected.getSection(1).skyLight().array(), actual.getSection(1).skyLight().array());

            assertArrayEquals(expected.motionBlockingHeightmap().getNBT(), actual.motionBlockingHeightmap().getNBT());
            assertArrayEquals(expected.worldSurfaceHeightmap().getNBT(), actual.worldSurfaceHeightmap().getNBT());
        } finally {
            actual.unlockReadLock();
            expected.unlockReadLock();
        }
    }

    @Test
    void polarConverterRoundTripAndDirectoryBatch(@TempDir Path tempDir) throws Exception {
        InstanceContainer src = newInstance();
        int plainsId = MinecraftServer.getBiomeRegistry().getId(Biome.PLAINS);
        int desertId = MinecraftServer.getBiomeRegistry().getId(Biome.DESERT);
        int forestId = MinecraftServer.getBiomeRegistry().getId(Biome.FOREST);

        for (int cx = 0; cx < 2; cx++) {
            for (int cz = 0; cz < 2; cz++) {
                Chunk chunk = src.loadChunk(cx, cz).join();
                chunk.lockWriteLock();
                try {
                    for (int x = 0; x < 16; x++) {
                        for (int z = 0; z < 16; z++) {
                            chunk.setBlock(x, -64, z, Block.BEDROCK);
                            chunk.setBlock(x, 0, z, Block.STONE);
                            chunk.setBlock(x, 1, z, Block.OAK_STAIRS
                                    .withProperty("facing", (x & 1) == 0 ? "north" : "east")
                                    .withProperty("half", (z & 1) == 0 ? "bottom" : "top"));
                            chunk.setBiome(x, 0, z, (x < 8) ? Biome.DESERT : Biome.FOREST);
                            chunk.setBiome(x, 64, z, Biome.PLAINS);
                        }
                    }
                    CompoundBinaryTag nbt = CompoundBinaryTag.builder()
                            .putString("CustomName", "PolarChest-" + cx + "," + cz)
                            .putInt("Count", 42)
                            .build();
                    chunk.setBlock(3, 2, 5, Block.CHEST
                            .withProperty("facing", "south")
                            .withHandler(MinecraftServer.getBlockManager().getHandlerOrDummy("minecraft:chest"))
                            .withNbt(nbt));
                    byte[] bl = new byte[LightArrays.LIGHT_LENGTH];
                    Arrays.fill(bl, (byte) 0x5A);
                    chunk.getSection(0).setBlockLight(bl);
                    chunk.getSection(1).setSkyLight(LightArrays.FULL);
                } finally {
                    chunk.unlockWriteLock();
                }
            }
        }

        // Save with hollow-cube/polar
        Path polarDir = tempDir.resolve("polar_worlds");
        Path tntDir = tempDir.resolve("tnt_worlds");
        Files.createDirectories(polarDir.resolve("sub"));
        Path polarFile = polarDir.resolve("sub/arena.polar");
        PolarLoader polarSaver = new PolarLoader(polarFile);
        src.setChunkLoader(polarSaver);
        src.saveInstance().join();
        src.saveChunksToStorage().join();

        // Convert entire directory with PolarConverter
        var batch = dev.emortal.tnt.core.format.PolarConverter.convertDirectory(
                polarDir, tntDir, CompressionType.ZSTD, 7, dev.emortal.tnt.core.format.TntConstants.GROUP_CHUNKS, false);
        assertEquals(1, batch.converted());
        assertEquals(0, batch.failed(), "Errors: " + batch.errors());
        assertEquals(0, batch.skipped());

        Path tntFile = tntDir.resolve("sub/arena.tnt");
        assertTrue(Files.isRegularFile(tntFile));

        // Second pass with overwrite=false should skip
        var batch2 = dev.emortal.tnt.core.format.PolarConverter.convertDirectory(
                polarDir, tntDir, CompressionType.ZSTD, 7, dev.emortal.tnt.core.format.TntConstants.GROUP_CHUNKS, false);
        assertEquals(0, batch2.converted());
        assertEquals(1, batch2.skipped());

        // The skip predicate wins over overwrite=true
        var batch3 = dev.emortal.tnt.core.format.PolarConverter.convertDirectory(
                polarDir, tntDir, CompressionType.ZSTD, 7, dev.emortal.tnt.core.format.TntConstants.GROUP_CHUNKS, true, tntFile::equals);
        assertEquals(0, batch3.converted());
        assertEquals(1, batch3.skipped());

        // Load converted .tnt into Minestom and verify blocks, biomes, NBT, and light
        InstanceContainer loaded = newInstance();
        TntLoader.streamLoad(loaded, tntFile).join();
        for (int cx = 0; cx < 2; cx++) {
            for (int cz = 0; cz < 2; cz++) {
                Chunk exp = src.getChunk(cx, cz);
                Chunk act = loaded.getChunk(cx, cz);
                assertNotNull(act);
                exp.lockReadLock();
                act.lockReadLock();
                try {
                    for (int x = 0; x < 16; x++) {
                        for (int z = 0; z < 16; z++) {
                            assertEquals(exp.getBlock(x, -64, z), act.getBlock(x, -64, z));
                            assertEquals(exp.getBlock(x, 0, z), act.getBlock(x, 0, z));
                            assertEquals(exp.getBlock(x, 1, z), act.getBlock(x, 1, z));
                            assertEquals(exp.getBiome(x, 0, z), act.getBiome(x, 0, z));
                            assertEquals(exp.getBiome(x, 64, z), act.getBiome(x, 64, z));
                        }
                    }
                    Block actChest = act.getBlock(3, 2, 5);
                    assertEquals(exp.getBlock(3, 2, 5).stateId(), actChest.stateId());
                    assertEquals("PolarChest-" + cx + "," + cz, actChest.nbt().getString("CustomName"));
                    assertEquals(42, actChest.nbt().getInt("Count"));
                    assertArrayEquals(exp.getSection(0).blockLight().array(), act.getSection(0).blockLight().array());
                    assertArrayEquals(exp.getSection(1).skyLight().array(), act.getSection(1).skyLight().array());
                } finally {
                    act.unlockReadLock();
                    exp.unlockReadLock();
                }
            }
        }
    }
}
