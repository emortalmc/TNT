package dev.emortal.tnt.core.source;

import dev.emortal.tnt.core.format.CorruptWorldException;
import dev.emortal.tnt.core.format.TntConstants;
import dev.emortal.tnt.core.util.CoordConversion;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Directory-backed regional TNT world storing {@code world.tntmeta} alongside standard standalone TNT v2 region files
 * ({@code r.<rx>.<rz>.tnt}). Designed for large or frequently saved worlds so autosaves only rewrite touched regions.
 */
public final class DirectoryTntSource implements RegionalTntSource {
    public static final String META_FILE = "world.tntmeta";
    public static final String DATA_FILE = "data.tnt";
    private static final String REGION_PREFIX = "r.";
    private static final String REGION_SUFFIX = ".tnt";
    private static final int META_HEADER_SIZE = 20; // magic(4) + ver(1) + shift(1) + minSec(1) + maxSec(1) + seed(8) + userLen(4)

    private final Path directory;
    private volatile int regionShift;

    public DirectoryTntSource(Path directory, int regionShift) {
        if (regionShift < 4 || regionShift > 8) {
            throw new IllegalArgumentException("regionShift must be between 4 (16x16) and 8 (256x256), got " + regionShift);
        }
        this.directory = directory.toAbsolutePath().normalize();
        this.regionShift = regionShift;
    }

    /** Opens an existing regional world directory, reading its configured region shift from {@code world.tntmeta} */
    public static DirectoryTntSource openExisting(Path directory) throws IOException {
        DirectoryTntSource src = new DirectoryTntSource(directory, 5);
        Metadata meta = src.readMetadata();
        if (meta != null) src.regionShift = meta.regionShift();
        return src;
    }

    public static boolean isRegionalWorld(Path path) {
        return Files.isDirectory(path) && Files.isRegularFile(path.resolve(META_FILE));
    }

    public Path directory() {
        return directory;
    }

    @Override
    public int regionShift() {
        return regionShift;
    }

    @Override
    public boolean exists() {
        return Files.isRegularFile(directory.resolve(META_FILE));
    }

    @Override
    public @Nullable Metadata readMetadata() throws IOException {
        Path metaPath = directory.resolve(META_FILE);
        if (!Files.isRegularFile(metaPath)) return null;
        byte[] bytes = Files.readAllBytes(metaPath);
        if (bytes.length < META_HEADER_SIZE) throw new CorruptWorldException("Truncated " + META_FILE);
        ByteBuffer buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int magic = Integer.reverseBytes(buf.getInt(0));
        if (magic != TntConstants.REGION_META_MAGIC) throw new CorruptWorldException("Invalid " + META_FILE + " magic");
        byte version = buf.get(4);
        if (version != TntConstants.VERSION) throw new CorruptWorldException("Unsupported regional TNT version " + version);
        int shift = buf.get(5) & 0xFF;
        if (shift < 4 || shift > 8) throw new CorruptWorldException("Invalid regionShift " + shift);
        int minSection = buf.get(6);
        int maxSection = buf.get(7);
        long seed = buf.getLong(8);
        int userLen = buf.getInt(16);
        if (userLen < 0 || META_HEADER_SIZE + userLen != bytes.length) {
            throw new CorruptWorldException("Invalid userData length in " + META_FILE);
        }
        byte[] userData = new byte[userLen];
        if (userLen > 0) System.arraycopy(bytes, META_HEADER_SIZE, userData, 0, userLen);
        this.regionShift = shift;
        return new Metadata(shift, minSection, maxSection, seed, userData);
    }

    @Override
    public void writeMetadata(Metadata metadata) throws IOException {
        Files.createDirectories(directory);
        this.regionShift = metadata.regionShift();
        byte[] userData = metadata.userData();
        ByteBuffer buf = ByteBuffer.allocate(META_HEADER_SIZE + userData.length).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(Integer.reverseBytes(TntConstants.REGION_META_MAGIC));
        buf.put(TntConstants.VERSION);
        buf.put((byte) metadata.regionShift());
        buf.put((byte) metadata.minSection());
        buf.put((byte) metadata.maxSection());
        buf.putLong(metadata.seed());
        buf.putInt(userData.length);
        buf.put(userData);
        buf.flip();

        Path destination = directory.resolve(META_FILE);
        Path temporary = directory.resolve(".tntmeta-" + UUID.randomUUID() + ".tmp");
        try {
            try (FileChannel ch = FileChannel.open(temporary, StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW)) {
                while (buf.hasRemaining()) ch.write(buf);
                if (FileTntSource.effectiveFsync()) ch.force(true);
            }
            try {
                Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    @Override
    public byte[] readSidecarData() throws IOException {
        Path dataPath = directory.resolve(DATA_FILE);
        if (!Files.isRegularFile(dataPath)) return new byte[0];
        return Files.readAllBytes(dataPath);
    }

    @Override
    public void writeSidecarData(byte[] data) throws IOException {
        Path dataPath = directory.resolve(DATA_FILE);
        if (data == null || data.length == 0) {
            Files.deleteIfExists(dataPath);
            return;
        }
        Files.createDirectories(directory);
        Path temporary = directory.resolve(".tntdata-" + UUID.randomUUID() + ".tmp");
        try {
            ByteBuffer buf = ByteBuffer.wrap(data);
            try (FileChannel ch = FileChannel.open(temporary, StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW)) {
                while (buf.hasRemaining()) ch.write(buf);
                if (FileTntSource.effectiveFsync()) ch.force(true);
            }
            try {
                Files.move(temporary, dataPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, dataPath, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    @Override
    public TntSource regionSource(int regionX, int regionZ) {
        return new FileTntSource(regionPath(regionX, regionZ));
    }

    @Override
    public boolean regionExists(int regionX, int regionZ) {
        return Files.isRegularFile(regionPath(regionX, regionZ));
    }

    private Path regionPath(int regionX, int regionZ) {
        return directory.resolve(REGION_PREFIX + regionX + "." + regionZ + REGION_SUFFIX);
    }

    @Override
    public List<Long> listRegions() throws IOException {
        List<Long> regions = new ArrayList<>();
        if (!Files.isDirectory(directory)) return regions;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory, "r.*.tnt")) {
            for (Path p : stream) {
                if (!Files.isRegularFile(p)) continue;
                String name = p.getFileName().toString();
                // Parse r.<rx>.<rz>.tnt
                String mid = name.substring(REGION_PREFIX.length(), name.length() - REGION_SUFFIX.length());
                int dot = mid.indexOf('.');
                if (dot <= 0 || dot == mid.length() - 1) continue;
                try {
                    int rx = Integer.parseInt(mid.substring(0, dot));
                    int rz = Integer.parseInt(mid.substring(dot + 1));
                    regions.add(CoordConversion.chunkIndex(rx, rz));
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return regions;
    }

    @Override
    public long size() {
        if (!Files.isDirectory(directory)) return 0L;
        long total = 0L;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory)) {
            for (Path p : stream) {
                if (Files.isRegularFile(p)) total += Files.size(p);
            }
        } catch (IOException ignored) {
        }
        return total;
    }

    @Override
    public void delete() throws Exception {
        if (!Files.exists(directory)) return;
        try (var walk = Files.walk(directory)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        }
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof DirectoryTntSource other && directory.equals(other.directory);
    }

    @Override
    public int hashCode() {
        return Objects.hash(directory);
    }

    @Override
    public String toString() {
        return "DirectoryTntSource[" + directory + ", regionSize=" + (1 << regionShift) + "]";
    }
}
