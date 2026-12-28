package com.fileshare.file;

import com.fileshare.contracts.port.FileService;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Objects;

/** Reads a file in fixed-size chunks (sender side). */
public class FileChunkReader implements FileService.ChunkReader {

    private final FileChannel channel;
    private final int bufferSize;

    public FileChunkReader(Path file, int bufferSize) throws IOException {
        Objects.requireNonNull(file, "file");

        if (bufferSize <= 0) {
            throw new IllegalArgumentException("bufferSize must be positive");
        }

        this.channel = FileChannel.open(file, StandardOpenOption.READ);
        this.bufferSize = bufferSize;
    }

    /** Reads up to the configured chunk size and returns bytes read, or -1 at EOF. */
    @Override
    public int read(byte[] destination) throws IOException {
        Objects.requireNonNull(destination, "destination");

        if (destination.length == 0) {
            return 0;
        }

        ByteBuffer target = ByteBuffer.wrap(
                destination, 0, Math.min(destination.length, bufferSize));
        return channel.read(target);
    }

    /** Moves the current read position forward by up to {@code bytes}. */
    public long skip(long bytes) throws IOException {
        if (bytes <= 0) {
            return 0;
        }

        long current = channel.position();
        long remaining = Math.max(0, channel.size() - current);
        long skipped = Math.min(bytes, remaining);
        channel.position(current + skipped);
        return skipped;
    }

    /** Returns the current file position. */
    public long position() throws IOException {
        return channel.position();
    }

    /** Sets the current file position. */
    public void position(long newPosition) throws IOException {
        if (newPosition < 0) {
            throw new IllegalArgumentException("position must not be negative");
        }
        channel.position(newPosition);
    }

    @Override
    public void close() throws IOException {
        channel.close();
    }
}