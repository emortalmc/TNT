package dev.emortal.tnt.core.source;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.ReadableByteChannel;

public interface TntSource {
    ReadableByteChannel read() throws IOException;

    void save(StreamWriter writer) throws IOException;

    /** Optional direct FileChannel save path enabling zero-copy {@link FileChannel#transferTo} for verbatim groups */
    default boolean supportsChannelSave() {
        return false;
    }

    default void saveChannel(ChannelWriter writer) throws IOException {
        throw new UnsupportedOperationException();
    }

    interface StreamWriter {
        void write(OutputStream output) throws IOException;
    }

    interface ChannelWriter {
        void write(FileChannel channel) throws IOException;
    }

    static void writeAll(FileChannel channel, byte[] data, int off, int len) throws IOException {
        ByteBuffer buf = ByteBuffer.wrap(data, off, len);
        while (buf.hasRemaining()) channel.write(buf);
    }

    long size();

    default void delete() throws Exception {
        throw new UnsupportedOperationException("This TntSource does not support deletion");
    }

}
