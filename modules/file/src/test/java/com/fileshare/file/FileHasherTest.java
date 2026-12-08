package com.fileshare.file;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FileHasherTest {

    private static final String EMPTY_SHA256 =
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

    @TempDir
    Path dir;

    @Test
    void hashesEmptyFile() throws Exception {
        Path file = dir.resolve("empty.txt");
        Files.createFile(file);

        assertEquals(EMPTY_SHA256, FileHasher.sha256(file));
    }

    @Test
    void hashesAbcFile() throws Exception {
        Path file = dir.resolve("abc.txt");
        Files.writeString(file, "abc");

        assertEquals(
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                FileHasher.sha256(file));
    }

    @Test
    void hashesOneMegabyteOfZeros() throws Exception {
        Path file = dir.resolve("zeros.bin");
        Files.write(file, new byte[1024 * 1024]);

        assertEquals(
                "30e14955ebf1352266dc2ff8067e68104607e750abb9d3b36582b8af909fcb58",
                FileHasher.sha256(file));
    }

    @Test
    void hashesFileLargerThanStreamingBuffer() throws Exception {
        byte[] data = new byte[200 * 1024 + 17];
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) (i % 251);
        }

        Path file = dir.resolve("large.bin");
        Files.write(file, data);

        assertEquals(
                "33c6c7be04a5f0f286b18175aa67fc9b40adeadef7cb6e4a1dc976ea97dcb584",
                FileHasher.sha256(file));
    }

    @Test
    void accumulatorSupportsIncrementalUpdatesAndOffsets() {
        FileHasher.Sha256Accumulator accumulator = new FileHasher.Sha256Accumulator();

        byte[] first = "xax".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] second = "by".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] third = "cz".getBytes(java.nio.charset.StandardCharsets.UTF_8);

        accumulator.update(first, 1, 1);
        accumulator.update(second, 0, 1);
        accumulator.update(third, 0, 1);

        assertEquals(
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                accumulator.hexDigest());
        assertEquals(accumulator.hexDigest(), accumulator.hexDigest());
    }

    @Test
    void accumulatorRejectsUpdatesAfterFinalization() {
        FileHasher.Sha256Accumulator accumulator = new FileHasher.Sha256Accumulator();
        accumulator.hexDigest();

        assertThrows(
                IllegalStateException.class,
                () -> accumulator.update(new byte[] {1}, 0, 1));
    }

    @Test
    void accumulatorRejectsInvalidRanges() {
        FileHasher.Sha256Accumulator accumulator = new FileHasher.Sha256Accumulator();

        assertThrows(
                IndexOutOfBoundsException.class,
                () -> accumulator.update(new byte[2], 1, 2));
    }
}