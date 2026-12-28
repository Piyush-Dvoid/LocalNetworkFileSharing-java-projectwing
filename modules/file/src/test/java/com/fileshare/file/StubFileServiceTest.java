package com.fileshare.file;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fileshare.contracts.model.FileMetadata;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StubFileServiceTest {

    @TempDir
    Path dir;

    @Test
    void describesNameAndSize() throws Exception {
        Path f = dir.resolve("hello.txt");
        Files.writeString(f, "hello");
        FileMetadata meta = new StubFileService().describe(f, "t-1");
        assertEquals("hello.txt", meta.fileName());
        assertEquals(5, meta.sizeBytes());
    }

    @Test
    void missingFileIsRejected() {
        assertThrows(IOException.class, () -> new StubFileService().describe(dir.resolve("nope"), "t-1"));
    }

    @Test
    void openChunkReaderReadsInChunks() throws IOException {
        Path source = dir.resolve("chunks.bin");
        Files.write(source, new byte[] {1, 2, 3, 4, 5});

        try (var reader = new StubFileService().openChunkReader(source, 2)) {
            byte[] buffer = new byte[8];
            assertEquals(2, reader.read(buffer));
            assertEquals(2, reader.read(buffer));
            assertEquals(1, reader.read(buffer));
            assertEquals(-1, reader.read(buffer));
        }
    }
}