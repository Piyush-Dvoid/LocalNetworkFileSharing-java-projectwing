package com.fileshare.contracts.port;

import com.fileshare.contracts.model.FileMetadata;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Path;

/**
 * File-system operations needed by the transfer engine. Implementations: stub,
 * local.
 */
public interface FileService {

    /**
     * Builds FileMetadata (name, size, SHA-256) for a local file about to be sent.
     */
    FileMetadata describe(Path file, String transferId) throws IOException;

    /**
     * Reserves an empty temporary .part file for an incoming transfer inside
     * {@code targetDir}. The caller writes to the existing file (without CREATE
     * or CREATE_NEW and without following symbolic links), then finalizes it or
     * calls {@link #deletePartFile(Path)} on failure or cancellation.
     */
    Path partFileFor(Path targetDir, String untrustedFileName) throws IOException;

    /**
     * Moves a verified .part file to its final name without overwriting existing
     * files; returns the final path.
     */
    Path finalizeDownload(Path partFile, Path targetDir, String untrustedFileName) throws IOException;

    /**
     * Deletes a temporary .part file if it exists.
     * Implementations must never throw exceptions.
     */
    void deletePartFile(Path partFile);
        /** Sequential reader over a local file. The caller must close it. */
    
    /** Sequential reader over a local file. The caller must close it. */
    interface ChunkReader extends Closeable {

        /**
         * Reads the next bytes into {@code destination}. Returns the number of
         * bytes read, or -1 at end of file.
         */
        int read(byte[] destination) throws IOException;
    }

    /**
     * Opens {@code file} for reading in chunks of at most {@code bufferSize}
     * bytes. Implementations that support chunk reading must override this.
     *
     * @throws UnsupportedOperationException if chunk reading is not supported
     *     (the default behavior)
     * @throws IOException if the file cannot be opened
     */
    default ChunkReader openChunkReader(Path file, int bufferSize) throws IOException {
        throw new UnsupportedOperationException("Chunk reading is not supported");
    }
}