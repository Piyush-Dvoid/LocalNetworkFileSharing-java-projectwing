package com.fileshare.file;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Path;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FileChunkReaderWriterTest {

    private static final int CHUNK_SIZE = 64 * 1024;

    @TempDir
    Path dir;

    @Test
    void copiesFilesOfDifferentSizesExactly() throws Exception {
        int[] sizes = {0, 1, CHUNK_SIZE - 1, CHUNK_SIZE, CHUNK_SIZE + 1, 10 * 1024 * 1024};

        for (int size : sizes) {
            Path source = dir.resolve("source-" + size + ".bin");
            Path destination = dir.resolve("destination-" + size + ".part");

            byte[] expected = new byte[size];
            new Random(size).nextBytes(expected);
            Files.write(source, expected);

            try (FileChunkReader reader = new FileChunkReader(source, CHUNK_SIZE);
                    FileChunkWriter writer = new FileChunkWriter(destination)) {
                byte[] buffer = new byte[CHUNK_SIZE];
                int bytesRead;

                while ((bytesRead = reader.read(buffer)) != -1) {
                    writer.write(buffer, 0, bytesRead);
                }

                assertEquals(size, writer.bytesWritten());
            }

            assertArrayEquals(expected, Files.readAllBytes(destination));
        }
    }

    @Test
    void supportsSkipAndPositionForResume() throws Exception {
        Path source = dir.resolve("positions.bin");
        Files.write(source, new byte[] {10, 20, 30, 40, 50});

        try (FileChunkReader reader = new FileChunkReader(source, 3)) {
            assertEquals(2, reader.skip(2));
            assertEquals(2, reader.position());

            byte[] buffer = new byte[5];
            assertEquals(3, reader.read(buffer));
            assertArrayEquals(new byte[] {30, 40, 50, 0, 0}, buffer);

            reader.position(1);
            assertEquals(1, reader.position());
            assertEquals(4, reader.skip(10));
            assertEquals(5, reader.position());
            assertEquals(-1, reader.read(buffer));
        }
    }

    @Test
    void writerDoesNotOverwriteExistingFile() throws Exception {
        Path destination = dir.resolve("existing.part");
        byte[] original = {1, 2, 3};
        Files.write(destination, original);

        assertThrows(FileAlreadyExistsException.class, () -> new FileChunkWriter(destination));
        assertArrayEquals(original, Files.readAllBytes(destination));
    }

    @Test
    void writerTracksBytesAndCloseIsIdempotent() throws Exception {
        Path destination = dir.resolve("count.part");
        FileChunkWriter writer = new FileChunkWriter(destination);

        writer.write(new byte[] {1, 2, 3, 4}, 1, 2);
        assertEquals(2, writer.bytesWritten());

        writer.close();
        writer.close();

        assertArrayEquals(new byte[] {2, 3}, Files.readAllBytes(destination));
        assertThrows(IOException.class, () -> writer.write(new byte[] {5}, 0, 1));
    }

    @Test
    void rejectsInvalidWriterRanges() throws Exception {
        Path destination = dir.resolve("invalid.part");

        try (FileChunkWriter writer = new FileChunkWriter(destination)) {
            assertThrows(IndexOutOfBoundsException.class,
                    () -> writer.write(new byte[] {1, 2}, 1, 2));
            assertThrows(IndexOutOfBoundsException.class,
                    () -> writer.write(new byte[] {1, 2}, -1, 1));
            assertEquals(0, writer.bytesWritten());
        }
    }

    @Test
    void rejectsInvalidReaderBufferSize() {
        Path source = dir.resolve("input.bin");
        assertThrows(IllegalArgumentException.class, () -> new FileChunkReader(source, 0));
        assertThrows(IllegalArgumentException.class, () -> new FileChunkReader(source, -1));
    }

    @Test
    void readerNeverReadsMoreThanConfiguredChunkSize() throws Exception {
        Path source = dir.resolve("chunk-limit.bin");
        Files.write(source, new byte[] {1, 2, 3, 4, 5});

        try (FileChunkReader reader = new FileChunkReader(source, 2)) {
            byte[] buffer = new byte[5];
            assertEquals(2, reader.read(buffer));
            assertEquals(2, reader.read(buffer));
            assertEquals(1, reader.read(buffer));
            assertEquals(-1, reader.read(buffer));
        }
    }

    @Test
    void zeroLengthWriteDoesNotChangeByteCount() throws Exception {
        Path destination = dir.resolve("empty-write.part");

        try (FileChunkWriter writer = new FileChunkWriter(destination)) {
            writer.write(new byte[] {1, 2}, 1, 0);
            assertEquals(0, writer.bytesWritten());
        }

        assertTrue(Files.exists(destination));
        assertEquals(0, Files.size(destination));
    }

    @Test
    void readerRejectsNegativePositionAndSupportsBeyondEof() throws Exception {
        Path source = dir.resolve("reader-edge.bin");
        Files.write(source, new byte[] {1, 2, 3});

        try (FileChunkReader reader = new FileChunkReader(source, 2)) {
            assertThrows(IllegalArgumentException.class, () -> reader.position(-1));

            reader.position(100);
            assertEquals(100, reader.position());
            assertEquals(-1, reader.read(new byte[2]));
        }
    }

    @Test
    void readerOperationsFailAfterClose() throws Exception {
        Path source = dir.resolve("closed-reader.bin");
        Files.write(source, new byte[] {1});

        FileChunkReader reader = new FileChunkReader(source, 2);
        reader.close();

        assertThrows(IOException.class, () -> reader.read(new byte[1]));
        assertThrows(IOException.class, () -> reader.position());
    }

    @Test
    void resourcesAreClosedWhenTransferIsInterrupted() throws Exception {
        Path source = dir.resolve("interrupted-source.bin");
        Path destination = dir.resolve("interrupted.part");
        Files.write(source, new byte[] {1, 2, 3});

        IOException failure = assertThrows(IOException.class, () -> {
            try (FileChunkReader reader = new FileChunkReader(source, 2);
                    FileChunkWriter writer = new FileChunkWriter(destination)) {
                byte[] buffer = new byte[2];
                int count = reader.read(buffer);
                writer.write(buffer, 0, count);
                throw new IOException("Simulated transfer failure");
            }
        });

        assertEquals("Simulated transfer failure", failure.getMessage());

        Files.delete(source);
        Files.delete(destination);
        assertTrue(Files.notExists(source));
        assertTrue(Files.notExists(destination));
    }
}