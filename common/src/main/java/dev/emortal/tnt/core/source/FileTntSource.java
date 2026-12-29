package dev.emortal.tnt.core.source;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.ReadableByteChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.UUID;

public record FileTntSource(Path path) implements TntSource {
    /** Default fsync setting when saving outside a configured WorldSaver call */
    public static volatile boolean defaultFsync = false;
    private static final ThreadLocal<Boolean> THREAD_FSYNC = new ThreadLocal<>();

    public static void setThreadFsync(boolean fsync) {
        THREAD_FSYNC.set(fsync);
    }

    public static void clearThreadFsync() {
        THREAD_FSYNC.remove();
    }

    public static boolean effectiveFsync() {
        Boolean threadFsync = THREAD_FSYNC.get();
        return threadFsync != null ? threadFsync : defaultFsync;
    }

    @Override
    public ReadableByteChannel read() throws IOException {
        return FileChannel.open(path);
    }

    @Override
    public boolean supportsChannelSave() {
        return true;
    }

    @Override
    public void saveChannel(ChannelWriter writer) throws IOException {
        Path destination = path.toAbsolutePath();
        Files.createDirectories(destination.getParent());
        Path temporary = destination.resolveSibling(".tnt-save-" + UUID.randomUUID() + ".tmp");
        try {
            try (var channel = FileChannel.open(temporary, StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW)) {
                writer.write(channel);
                if (effectiveFsync()) channel.force(true);
            }
            moveAtomically(temporary, destination);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    @Override
    public void save(StreamWriter writer) throws IOException {
        Path destination = path.toAbsolutePath();
        Files.createDirectories(destination.getParent());
        Path temporary = destination.resolveSibling(".tnt-save-" + UUID.randomUUID() + ".tmp");
        try {
            try (var channel = FileChannel.open(temporary, StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW);
                 var output = new BufferedOutputStream(Channels.newOutputStream(channel), 256 << 10)) {
                writer.write(output);
                output.flush();
                if (effectiveFsync()) channel.force(true);
            }
            moveAtomically(temporary, destination);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static void moveAtomically(Path temporary, Path destination) throws IOException {
        try {
            Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    @Override
    public long size() {
        return path.toFile().length();
    }

    @Override
    public void delete() throws Exception {
        Files.deleteIfExists(path);
    }
}
