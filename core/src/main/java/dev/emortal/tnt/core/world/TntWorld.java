package dev.emortal.tnt.core.world;

import dev.emortal.tnt.core.util.CoordConversion;
import org.jetbrains.annotations.Nullable;

import java.util.Collection;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** A world held in memory, for pasting it or for creating it several times without reading the file again */
public final class TntWorld {
    private final int minSection;
    private final int maxSection;
    private final int dataVersion;
    private volatile byte[] userData;
    private final Map<Long, TntChunk> chunks = new ConcurrentHashMap<>();

    public TntWorld(int minSection, int maxSection, byte[] userData, Collection<TntChunk> chunks) {
        this(minSection, maxSection, TntDataConverter.currentDataVersion(), userData, chunks);
    }

    /** @param dataVersion the Minecraft version the world was saved on, the chunks are already converted */
    public TntWorld(int minSection, int maxSection, int dataVersion, byte[] userData, Collection<TntChunk> chunks) {
        this.minSection = minSection;
        this.maxSection = maxSection;
        this.dataVersion = dataVersion;
        this.userData = userData;
        for (TntChunk chunk : chunks) setChunk(chunk);
    }

    public int minSection() {
        return minSection;
    }

    public int maxSection() {
        return maxSection;
    }

    public int dataVersion() {
        return dataVersion;
    }

    public byte[] userData() {
        return userData;
    }

    public void userData(byte[] userData) {
        this.userData = userData;
    }

    public Collection<TntChunk> chunks() {
        return chunks.values();
    }

    public @Nullable TntChunk chunkAt(int x, int z) {
        return chunks.get(CoordConversion.chunkIndex(x, z));
    }

    public void setChunk(TntChunk chunk) {
        chunks.put(CoordConversion.chunkIndex(chunk.x(), chunk.z()), chunk);
    }

    public void removeChunkAt(int x, int z) {
        chunks.remove(CoordConversion.chunkIndex(x, z));
    }
}
