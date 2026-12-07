package com.fileshare.file;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ValidationUtilsTest {

    @TempDir
    Path dir;

    @Test
    void stripsDirectoryComponents() {
        assertEquals("report.txt", ValidationUtils.sanitizeFileName("folder/subfolder/report.txt"));
        assertEquals("report.txt", ValidationUtils.sanitizeFileName("folder\\subfolder\\report.txt"));
    }

    @Test
    void rejectsTraversalAndDrivePaths() {
        assertThrows(IllegalArgumentException.class,
                () -> ValidationUtils.sanitizeFileName("../../etc/passwd"));
        assertThrows(IllegalArgumentException.class,
                () -> ValidationUtils.sanitizeFileName("..\\..\\x"));
        assertThrows(IllegalArgumentException.class,
                () -> ValidationUtils.sanitizeFileName("C:\\Windows\\a"));
        assertThrows(IllegalArgumentException.class,
                () -> ValidationUtils.sanitizeFileName("C:secret.txt"));
    }

    @Test
    void rejectsEmptyControlAndUnsafeNames() {
        assertThrows(IllegalArgumentException.class, () -> ValidationUtils.sanitizeFileName(null));
        assertThrows(IllegalArgumentException.class, () -> ValidationUtils.sanitizeFileName(""));
        assertThrows(IllegalArgumentException.class,
                () -> ValidationUtils.sanitizeFileName("bad" + (char) 0xD800));
        assertThrows(IllegalArgumentException.class, () -> ValidationUtils.sanitizeFileName("   "));
        assertThrows(IllegalArgumentException.class, () -> ValidationUtils.sanitizeFileName("a\u0000b"));
        assertThrows(IllegalArgumentException.class,
                () -> ValidationUtils.sanitizeFileName("folder/\u0001bad.txt"));
        assertThrows(IllegalArgumentException.class,
                () -> ValidationUtils.sanitizeFileName("bad\u202Etxt.exe"));
        assertThrows(IllegalArgumentException.class, () -> ValidationUtils.sanitizeFileName("name."));
        assertThrows(IllegalArgumentException.class, () -> ValidationUtils.sanitizeFileName("name "));
    }

    @Test
    void rejectsReservedWindowsDeviceNames() {
        for (String name : new String[] {
                "CON", "con.txt", "PRN", "AUX.log", "NUL",
                "COM1.txt", "LPT9", "CON .txt", "NUL .log",
                "COM1 .txt", "LPT9 .data"
        }) {
            assertThrows(IllegalArgumentException.class,
                    () -> ValidationUtils.sanitizeFileName(name), name);
        }
    }

    @Test
    void acceptsUnicodeAndNormalizesCompatibilityCharacters() {
        assertEquals("r\u00E9sum\u00E9.txt",
                ValidationUtils.sanitizeFileName("r\u00E9sum\u00E9.txt"));
        assertEquals("ABC.txt",
                ValidationUtils.sanitizeFileName("\uFF21\uFF22\uFF23.txt"));
        assertEquals("file.txt", ValidationUtils.sanitizeFileName("file.txt"));
    }

    @Test
    void rejectsMisleadingUnicodeSeparators() {
        assertThrows(IllegalArgumentException.class,
                () -> ValidationUtils.sanitizeFileName("folder\u2215file.txt"));
        assertThrows(IllegalArgumentException.class,
                () -> ValidationUtils.sanitizeFileName("folder\u2044file.txt"));
        assertThrows(IllegalArgumentException.class,
                () -> ValidationUtils.sanitizeFileName("folder\u29F8file.txt"));
    }

    @Test
    void acceptsValidSupplementaryUnicodeCharacters() {
        String name = "report-\uD83D\uDE00.txt";
        assertEquals(name, ValidationUtils.sanitizeFileName(name));
    }

    @Test
    void rejectsNamesLongerThan255Utf8Bytes() {
        String tooLong = "\u00E9".repeat(128);
        assertTrue(tooLong.getBytes(StandardCharsets.UTF_8).length > 255);
        assertThrows(IllegalArgumentException.class,
                () -> ValidationUtils.sanitizeFileName(tooLong));
    }

    @Test
    void acceptsNamesAt255Utf8Bytes() {
        String exactLimit = "a".repeat(255);
        assertEquals(exactLimit, ValidationUtils.sanitizeFileName(exactLimit));
    }

    @Test
    void validatesFileSizes() {
        ValidationUtils.validateSize(0, 100);
        ValidationUtils.validateSize(100, 100);
        assertThrows(IllegalArgumentException.class, () -> ValidationUtils.validateSize(-1, 100));
        assertThrows(IllegalArgumentException.class, () -> ValidationUtils.validateSize(101, 100));
        assertThrows(IllegalArgumentException.class, () -> ValidationUtils.validateSize(0, -1));
    }

    @Test
    void acceptsPathsInsideDirectory() throws IOException {
        Path nested = Files.createDirectories(dir.resolve("nested"));
        Path candidate = nested.resolve("new-file.txt");
        assertEquals(dir.toRealPath().resolve("nested").resolve("new-file.txt"),
                ValidationUtils.requireInside(dir, candidate));
    }

    @Test
    void rejectsPathsOutsideDirectory() {
        Path outside = dir.getParent().resolve("outside.txt");
        assertThrows(IllegalArgumentException.class,
                () -> ValidationUtils.requireInside(dir, outside));
        assertThrows(IllegalArgumentException.class,
                () -> ValidationUtils.requireInside(dir, dir.resolve("../outside.txt")));
        assertThrows(IllegalArgumentException.class,
                () -> ValidationUtils.requireInside(dir, dir));
    }

    @Test
    void rejectsSymbolicLinkEscapingDirectory() throws IOException {
        Path outside = Files.createTempDirectory(dir.getParent(), "validation-outside-");
        Path link = dir.resolve("escape");

        try {
            try {
                Files.createSymbolicLink(link, outside);
            } catch (UnsupportedOperationException | IOException | SecurityException exception) {
                assumeTrue(false, "Symbolic links are unavailable: " + exception.getMessage());
            }

            assertThrows(IllegalArgumentException.class,
                    () -> ValidationUtils.requireInside(dir, link.resolve("file.txt")));
        } finally {
            Files.deleteIfExists(link);
            Files.deleteIfExists(outside);
        }
    }
}
