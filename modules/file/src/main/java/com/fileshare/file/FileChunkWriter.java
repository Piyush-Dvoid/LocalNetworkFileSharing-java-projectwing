package com.fileshare.file;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Objects;

 /** Writes received chunks into a .part file (receiver side). */
public class FileChunkWriter implements AutoCloseable {

    private static final int MAX_ZERO_WRITE_ATTEMPTS = 16;

    private final FileChannel channel;
    private long bytesWritten;
    private boolean closed;

    public FileChunkWriter(Path partFile) throws IOException {
        Objects.requireNonNull(partFile, "partFile");
        this.channel = FileChannel.open(
                partFile,
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE);
    }

    public void write(byte[] buffer, int offset, int length) throws IOException {
        Objects.requireNonNull(buffer, "buffer");

        if (closed) {
            throw new IOException("Writer is already closed");
        }

        Objects.checkFromIndexSize(offset, length, buffer.length);

        ByteBuffer source = ByteBuffer.wrap(buffer, offset, length);
        int zeroWriteAttempts = 0;

        while (source.hasRemaining()) {
            int written = channel.write(source);

            if (written == 0) {
                zeroWriteAttempts++;
                if (zeroWriteAttempts >= MAX_ZERO_WRITE_ATTEMPTS) {
                    throw new IOException("File write made no progress after repeated attempts");
                }
                Thread.yield();
                continue;
            }

            zeroWriteAttempts = 0;
            bytesWritten += written;
        }
    }

    /** Returns the total number of bytes successfully written. */
    public long bytesWritten() {
        return bytesWritten;
    }

    @Override
    public void close() throws IOException {
        if (!closed) {
            closed = true;
            channel.close();
        }
    }
}