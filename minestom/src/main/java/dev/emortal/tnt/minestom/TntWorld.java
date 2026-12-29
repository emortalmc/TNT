package dev.emortal.tnt.minestom;

import dev.emortal.tnt.core.util.CoordConversion;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minestom.server.MinecraftServer;
import net.minestom.server.world.DimensionType;
import org.jetbrains.annotations.Nullable;

import java.util.Collection;
import java.util.Collections;
import java.util.List;

/**
 * In-memory TNT world holding decoded chunks. Can be constructed programmatically, read via
 * {@link MinestomTntReader#read}, saved via {@link MinestomTntWriter#write}, or shared across multiple
 * {@link TntLoader} instances for fast multi-arena cloning.
 */
public final class TntWorld {
    private final int minSection;
    private final int maxSection;
    private final int dataVersion;
    private volatile long seed;
    private volatile byte[] userData;
    private volatile byte[] sidecarData;
    private volatile Long2ObjectOpenHashMap<TntChunk> chunks;
    private final Object writeLock = new Object();

    public TntWorld(DimensionType dimensionType) {
        this(dimensionType.minY() / 16, dimensionType.maxY() / 16 - 1, MinecraftServer.DATA_VERSION, 0L, new byte[0], new byte[0], List.of());
    }

    public TntWorld(int minSection, int maxSection) {
        this(minSection, maxSection, MinecraftServer.DATA_VERSION, 0L, new byte[0], new byte[0], List.of());
    }

    public TntWorld(int minSection, int maxSection, int dataVersion, byte[] userData, Collection<TntChunk> chunks) {
        this(minSection, maxSection, dataVersion, 0L, userData, new byte[0], chunks);
    }

    public TntWorld(int minSection, int maxSection, int dataVersion, long seed,
                    byte[] userData, byte[] sidecarData, Collection<TntChunk> chunks) {
        this.minSection = minSection;
        this.maxSection = maxSection;
        this.dataVersion = dataVersion;
        this.seed = seed;
        this.userData = userData == null ? new byte[0] : userData;
        this.sidecarData = sidecarData == null ? new byte[0] : sidecarData;
        Long2ObjectOpenHashMap<TntChunk> map = new Long2ObjectOpenHashMap<>(Math.max(16, chunks.size()));
        for (TntChunk chunk : chunks) {
            map.put(CoordConversion.chunkIndex(chunk.x(), chunk.z()), chunk);
        }
        this.chunks = map;
    }

    public int minSection() {
        return minSection;
    }

    public int maxSection() {
        return maxSection;
    }

    public int sectionCount() {
        return maxSection - minSection + 1;
    }

    public int dataVersion() {
        return dataVersion;
    }

    public long seed() {
        return seed;
    }

    public void seed(long seed) {
        this.seed = seed;
    }

    public byte[] userData() {
        return userData;
    }

    public void userData(byte[] userData) {
        this.userData = userData == null ? new byte[0] : userData;
    }

    public byte[] sidecarData() {
        return sidecarData;
    }

    public void sidecarData(byte[] sidecarData) {
        this.sidecarData = sidecarData == null ? new byte[0] : sidecarData;
    }

    public @Nullable TntChunk chunkAt(int chunkX, int chunkZ) {
        return chunks.get(CoordConversion.chunkIndex(chunkX, chunkZ));
    }

    public void updateChunkAt(int chunkX, int chunkZ, TntChunk chunk) {
        synchronized (writeLock) {
            Long2ObjectOpenHashMap<TntChunk> copy = chunks.clone();
            copy.put(CoordConversion.chunkIndex(chunkX, chunkZ), chunk);
            this.chunks = copy;
        }
    }

    public void updateChunks(Collection<TntChunk> updated) {
        if (updated.isEmpty()) return;
        synchronized (writeLock) {
            Long2ObjectOpenHashMap<TntChunk> copy = chunks.clone();
            for (TntChunk chunk : updated) {
                copy.put(CoordConversion.chunkIndex(chunk.x(), chunk.z()), chunk);
            }
            this.chunks = copy;
        }
    }

    public void removeChunkAt(int chunkX, int chunkZ) {
        synchronized (writeLock) {
            Long2ObjectOpenHashMap<TntChunk> copy = chunks.clone();
            copy.remove(CoordConversion.chunkIndex(chunkX, chunkZ));
            this.chunks = copy;
        }
    }

    public Collection<TntChunk> chunks() {
        return Collections.unmodifiableList(List.copyOf(chunks.values()));
    }

    public int chunkCount() {
        return chunks.size();
    }
}
