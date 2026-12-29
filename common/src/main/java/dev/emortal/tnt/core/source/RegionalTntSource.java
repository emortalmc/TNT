package dev.emortal.tnt.core.source;

import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.channels.ReadableByteChannel;
import java.util.List;

/**
 * A multi-file TNT world source that stores chunks across independent per-region TNT v2 files
 * ({@code r.<rx>.<rz>.tnt}) inside a directory, ideal for large or frequently saved worlds.
 */
public interface RegionalTntSource extends TntSource {
    /** World-level metadata shared across all region files */
    record Metadata(int regionShift, int minSection, int maxSection, long seed, byte[] userData) {
    }

    /** Power-of-two shift defining region width in chunks (5 = 32x32 chunks, 6 = 64x64 chunks) */
    int regionShift();

    /** Region width in chunks ({@code 1 << regionShift()}) */
    default int regionSize() {
        return 1 << regionShift();
    }

    /** Whether world metadata already exists on this source */
    boolean exists();

    /** Reads world-level metadata, or null if this regional world has not been saved yet */
    @Nullable Metadata readMetadata() throws IOException;

    /** Atomically saves world-level metadata */
    void writeMetadata(Metadata metadata) throws IOException;

    /** Returns the {@link TntSource} for a single region coordinate {@code (regionX, regionZ)} */
    TntSource regionSource(int regionX, int regionZ);

    /** Whether a saved region file exists for {@code (regionX, regionZ)} */
    boolean regionExists(int regionX, int regionZ);

    /** Lists all existing region coordinates as packed longs ({@code CoordConversion.chunkIndex(rx, rz)}) */
    List<Long> listRegions() throws IOException;

    /** Reads survival sidecar data ({@code data.tnt}), or empty array if absent */
    default byte[] readSidecarData() throws IOException {
        return new byte[0];
    }

    /** Atomically writes survival sidecar data ({@code data.tnt}), or removes it if empty */
    default void writeSidecarData(byte[] data) throws IOException {
    }

    @Override
    default ReadableByteChannel read() {
        throw new UnsupportedOperationException("RegionalTntSource stores chunks in per-region files; use regionSource(rx, rz)");
    }

    @Override
    default void save(StreamWriter writer) {
        throw new UnsupportedOperationException("RegionalTntSource stores chunks in per-region files; use regionSource(rx, rz)");
    }
}
