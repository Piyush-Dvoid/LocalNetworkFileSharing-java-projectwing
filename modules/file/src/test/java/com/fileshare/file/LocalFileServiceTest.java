package com.fileshare.file;

import com.fileshare.contracts.config.AppConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.nio.file.StandardOpenOption;

class LocalFileServiceTest {

  @TempDir
  Path dir;

  private LocalFileService createService() {
    AppConfig config = new AppConfig(
        "test-device",
        "Test Device",
        5000, // discoveryPort
        6000, // tcpPort
        1000L,
        5000L,
        8192,
        dir.resolve("downloads"),
        0L);

    return new LocalFileService(config);
  }

  @Test
  void partFileIsCreatedInsideTargetDirectory() throws Exception {
    LocalFileService service = createService();
    Path targetDir = dir.resolve("downloads");

    Path partFile = service.partFileFor(targetDir, "hello.txt");

    assertEquals(targetDir.toRealPath(), partFile.getParent());
    assertTrue(partFile.getFileName().toString().endsWith(".part"));
    assertTrue(Files.isRegularFile(partFile));
    assertEquals(0, Files.size(partFile));
  }

  @Test
  void partFileNamesAreUnique() throws Exception {
    LocalFileService service = createService();
    Path targetDir = dir.resolve("downloads");

    Path first = service.partFileFor(targetDir, "hello.txt");
    Path second = service.partFileFor(targetDir, "hello.txt");

    assertNotEquals(first, second);
  }

  @Test
  void finalizeDownloadMovesPartFileToDestination() throws Exception {
    LocalFileService service = createService();
    Path targetDir = dir.resolve("downloads");

    Path partFile = service.partFileFor(targetDir, "hello.txt");
    Files.writeString(partFile, "hello world", StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);

    Path result = service.finalizeDownload(
        partFile, targetDir, "hello.txt");

    assertEquals("hello.txt", result.getFileName().toString());
    assertEquals("hello world", Files.readString(result));
    assertFalse(Files.exists(partFile));
    service.confirmFinalizedDownload(result);
    try (var files = Files.list(targetDir)) {
      assertEquals(List.of(result), files.toList());
    }
  }

  @Test
  void rollbackFinalizedDownloadDeletesPublishedFile() throws Exception {
    LocalFileService service = createService();
    Path targetDir = dir.resolve("downloads");

    Path partFile = service.partFileFor(targetDir, "hello.txt");
    Files.writeString(
        partFile,
        "hello world",
        StandardOpenOption.WRITE,
        LinkOption.NOFOLLOW_LINKS);

    Path finalizedFile = service.finalizeDownload(
        partFile, targetDir, "hello.txt");

    assertTrue(Files.exists(finalizedFile));

    service.rollbackFinalizedDownload(finalizedFile);

    assertFalse(Files.exists(finalizedFile));

    try (var files = Files.list(targetDir)) {
      assertEquals(0, files.count());
    }
  }

  @Test
  void rollbackFinalizedDownloadPreservesReplacementFile() throws Exception {
    LocalFileService service = createService();
    Path targetDir = dir.resolve("downloads");

    Path partFile = service.partFileFor(targetDir, "hello.txt");
    Files.writeString(
        partFile,
        "original download",
        StandardOpenOption.WRITE,
        LinkOption.NOFOLLOW_LINKS);

    Path finalizedFile = service.finalizeDownload(
        partFile, targetDir, "hello.txt");

    Files.delete(finalizedFile);
    Files.writeString(finalizedFile, "replacement content");

    service.rollbackFinalizedDownload(finalizedFile);

    assertTrue(Files.exists(finalizedFile));
    assertEquals("replacement content", Files.readString(finalizedFile));
  }

  @Test
  void confirmFinalizedDownloadKeepsPublishedFile() throws Exception {
    LocalFileService service = createService();
    Path targetDir = dir.resolve("downloads");

    Path partFile = service.partFileFor(targetDir, "hello.txt");
    Files.writeString(
        partFile,
        "verified download",
        StandardOpenOption.WRITE,
        LinkOption.NOFOLLOW_LINKS);

    Path finalizedFile = service.finalizeDownload(
        partFile, targetDir, "hello.txt");

    service.confirmFinalizedDownload(finalizedFile);

    assertTrue(Files.exists(finalizedFile));
    assertEquals("verified download", Files.readString(finalizedFile));

    try (var files = Files.list(targetDir)) {
      assertEquals(List.of(finalizedFile), files.toList());
    }
  }

  @Test
  void confirmationFailureRetainsCleanupTrackingForRetry() throws Exception {
    LocalFileService service = createService();
    Path targetDir = dir.resolve("downloads");
    Path partFile = service.partFileFor(targetDir, "hello.txt");
    Files.writeString(partFile, "verified download", StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);

    Path finalizedFile = service.finalizeDownload(partFile, targetDir, "hello.txt");

    // A nonempty private directory reliably causes directory deletion to fail,
    // even on Windows and when tests run with elevated filesystem permissions.
    Path ownershipDir;
    try (var files = Files.list(targetDir)) {
      ownershipDir = files.filter(Files::isDirectory).findFirst().orElseThrow();
    }
    Path blocker = Files.writeString(ownershipDir.resolve("blocker"), "unrelated data");

    IOException failure = assertThrows(IOException.class,
        () -> service.confirmFinalizedDownload(finalizedFile));
    assertTrue(failure.getMessage().contains("Unable to release finalized download ownership"));
    assertEquals("verified download", Files.readString(finalizedFile));
    assertEquals("unrelated data", Files.readString(blocker));
    assertFalse(Files.exists(ownershipDir.resolve("original")));
    assertTrue(Files.isDirectory(ownershipDir));

    Files.delete(blocker);
    service.confirmFinalizedDownload(finalizedFile);
    service.confirmFinalizedDownload(finalizedFile); // Idempotent after cleanup.

    assertFalse(Files.exists(ownershipDir));
    assertFalse(Files.exists(partFile));
    assertEquals("verified download", Files.readString(finalizedFile));
    try (var files = Files.list(targetDir)) {
      assertEquals(List.of(finalizedFile), files.toList());
    }
  }

  @Test
  void rollbackFailureRetainsCleanupTrackingAndPreservesReplacementOnRetry() throws Exception {
    LocalFileService service = createService();
    Path targetDir = dir.resolve("downloads");
    Path partFile = service.partFileFor(targetDir, "hello.txt");
    Files.writeString(partFile, "download", StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
    Path finalizedFile = service.finalizeDownload(partFile, targetDir, "hello.txt");

    Path ownershipDir;
    try (var files = Files.list(targetDir)) {
      ownershipDir = files.filter(Files::isDirectory).findFirst().orElseThrow();
    }
    Path blocker = Files.writeString(ownershipDir.resolve("blocker"), "unrelated data");

    assertThrows(IOException.class, () -> service.rollbackFinalizedDownload(finalizedFile));
    assertFalse(Files.exists(finalizedFile));
    assertFalse(Files.exists(ownershipDir.resolve("original")));

    // The name remains reserved while the old cleanup is pending.
    Path nextPartFile = service.partFileFor(targetDir, "hello.txt");
    Files.writeString(nextPartFile, "next download", StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
    Path nextFile = service.finalizeDownload(nextPartFile, targetDir, "hello.txt");
    assertNotEquals(finalizedFile, nextFile);
    service.confirmFinalizedDownload(nextFile);

    Files.writeString(finalizedFile, "replacement", StandardOpenOption.CREATE_NEW);
    Files.delete(blocker);
    service.rollbackFinalizedDownload(finalizedFile);

    assertFalse(Files.exists(ownershipDir));
    assertEquals("replacement", Files.readString(finalizedFile));
    assertEquals("next download", Files.readString(nextFile));
    try (var files = Files.list(targetDir)) {
      assertEquals(Set.of(finalizedFile, nextFile), new HashSet<>(files.toList()));
    }
  }

  @Test
  void concurrentFinalizationsDoNotOverwriteFiles() throws Exception {
    LocalFileService service = createService();

    Path targetDir = dir.resolve("concurrent-downloads");
    int downloadCount = 10;

    ExecutorService executor = Executors.newFixedThreadPool(downloadCount);
    CountDownLatch ready = new CountDownLatch(downloadCount);
    CountDownLatch start = new CountDownLatch(1);

    List<Future<Path>> futures = new ArrayList<>();

    try {
      for (int i = 0; i < downloadCount; i++) {
        final String content = "download-content-" + i;

        futures.add(executor.submit(() -> {
          Path partFile = service.partFileFor(targetDir, "report.txt");

          Files.writeString(
              partFile,
              content,
              StandardOpenOption.WRITE,
              LinkOption.NOFOLLOW_LINKS);

          ready.countDown();

          if (!start.await(10, TimeUnit.SECONDS)) {
            throw new IllegalStateException("Timed out waiting to start");
          }

          return service.finalizeDownload(
              partFile,
              targetDir,
              "report.txt");
        }));
      }

      assertTrue(ready.await(10, TimeUnit.SECONDS));
      start.countDown();

      Set<Path> finalizedFiles = new HashSet<>();

      for (Future<Path> future : futures) {
        finalizedFiles.add(future.get(15, TimeUnit.SECONDS));
      }

      assertEquals(downloadCount, finalizedFiles.size());

      Set<String> actualContents = new HashSet<>();

      for (Path file : finalizedFiles) {
        assertTrue(Files.exists(file));
        actualContents.add(Files.readString(file));
        service.confirmFinalizedDownload(file);
      }

      assertEquals(downloadCount, actualContents.size());
      try (var files = Files.list(targetDir)) {
        assertEquals(finalizedFiles, new HashSet<>(files.toList()));
      }

      for (int i = 0; i < downloadCount; i++) {
        assertTrue(actualContents.contains("download-content-" + i));
      }

    } finally {
      start.countDown();
      executor.shutdownNow();
    }
  }

  @Test
  void finalizeDownloadDoesNotOverwriteExistingFile() throws Exception {
    LocalFileService service = createService();
    Path targetDir = dir.resolve("downloads");

    Files.createDirectories(targetDir);

    Path existingFile = targetDir.resolve("hello.txt");
    Files.writeString(existingFile, "original content");

    Path partFile = service.partFileFor(targetDir, "hello.txt");
    Files.writeString(partFile, "new content", StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);

    Path result = service.finalizeDownload(
        partFile, targetDir, "hello.txt");

    assertNotEquals(existingFile, result);
    assertEquals("original content", Files.readString(existingFile));
    assertEquals("new content", Files.readString(result));
    service.confirmFinalizedDownload(result);
    try (var files = Files.list(targetDir)) {
      assertEquals(2, files.count());
    }
  }

  @Test
  void deletePartFileDoesNotDeleteUnownedPartFile() throws Exception {
    LocalFileService service = createService();

    Path unrelatedDir = dir.resolve("unrelated");
    Files.createDirectories(unrelatedDir);

    Path unrelatedPartFile = unrelatedDir.resolve("someone-elses-file.part");
    Files.writeString(unrelatedPartFile, "important data");

    service.deletePartFile(unrelatedPartFile);

    assertTrue(Files.exists(unrelatedPartFile));
    assertEquals("important data", Files.readString(unrelatedPartFile));
  }

  @Test
  void replacementPartFileIsNotDeletedOrFinalized() throws Exception {
    LocalFileService service = createService();
    Path targetDir = dir.resolve("downloads");
    Path partFile = service.partFileFor(targetDir, "report.txt");
    Files.writeString(partFile, "download data", StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);

    Path original = targetDir.resolve("original.part");
    Files.move(partFile, original);
    Files.writeString(partFile, "unrelated data", StandardOpenOption.CREATE_NEW);

    assertThrows(IOException.class,
        () -> service.finalizeDownload(partFile, targetDir, "report.txt"));
    service.deletePartFile(partFile);

    assertEquals("unrelated data", Files.readString(partFile));
    assertEquals("download data", Files.readString(original));
    assertFalse(Files.exists(targetDir.resolve("report.txt")));
  }

  @Test
  void cleanupPreservesReplacementWithoutFinalization() throws Exception {
    LocalFileService service = createService();
    Path targetDir = dir.resolve("downloads");
    Path partFile = service.partFileFor(targetDir, "report.txt");
    Files.delete(partFile);
    Files.writeString(partFile, "replacement", StandardOpenOption.CREATE_NEW);

    service.deletePartFile(partFile);
    service.deletePartFile(partFile);

    assertEquals("replacement", Files.readString(partFile));
    try (var files = Files.list(targetDir)) {
      assertEquals(List.of(partFile), files.toList());
    }
  }

  @Test
  void fileChunkWriterDoesNotOverwriteExistingPartFile() throws Exception {
    LocalFileService service = createService();

    Path targetDir = dir.resolve("safe-part-files");
    Path partFile = service.partFileFor(targetDir, "report.txt");

    Files.writeString(partFile, "original content", StandardOpenOption.WRITE,
        LinkOption.NOFOLLOW_LINKS);

    assertThrows(
        FileAlreadyExistsException.class,
        () -> new FileChunkWriter(partFile));

    assertEquals("original content", Files.readString(partFile));
  }

  @Test
  void describeRejectsUnreadableFile() throws Exception {
    LocalFileService service = createService();

    Path source = dir.resolve("unreadable.txt");
    Files.writeString(source, "secret content");

    try {
      source.toFile().setReadable(false, false);

      // Some Windows environments may still report the file as readable.
      // Skip this test if the OS does not allow us to make the file unreadable.
      assumeFalse(Files.isReadable(source),
          "Could not make the file unreadable in this environment.");

      assertThrows(
          IOException.class,
          () -> service.describe(source, "transfer-123"));

    } finally {
      source.toFile().setReadable(true, false);
    }
  }

  @Test
  void deletePartFileDeletesExistingFile() throws Exception {
    LocalFileService service = createService();
    Path targetDir = dir.resolve("downloads");
    Path partFile = service.partFileFor(targetDir, "test.txt");

    Files.writeString(partFile, "temporary data", StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);

    service.deletePartFile(partFile);

    assertFalse(Files.exists(partFile));
    try (var files = Files.list(targetDir)) {
      assertEquals(0, files.count());
    }
  }

  @Test
  void finalizeDownloadCreatesMissingDestinationDirectory() throws Exception {
    LocalFileService service = createService();
    Path targetDir = dir.resolve("new-downloads");

    Path partFile = service.partFileFor(targetDir, "hello.txt");
    Files.writeString(partFile, "hello world", StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);

    Path result = service.finalizeDownload(
        partFile, targetDir, "hello.txt");

    assertTrue(Files.isDirectory(targetDir));
    assertTrue(Files.exists(result));
    assertEquals("hello world", Files.readString(result));
    service.confirmFinalizedDownload(result);
    try (var files = Files.list(targetDir)) {
      assertEquals(List.of(result), files.toList());
    }
  }

  @Test
  void deletePartFileHandlesMissingFile() {
    LocalFileService service = createService();
    Path missingFile = dir.resolve("missing.part");

    assertDoesNotThrow(() -> service.deletePartFile(missingFile));
  }

  @Test
  void deletePartFileHandlesNullPath() {
    LocalFileService service = createService();

    assertDoesNotThrow(() -> service.deletePartFile(null));
  }

  @Test
  void finalizeDownloadRejectsPartFileOutsideTargetDirectory() throws Exception {
    LocalFileService service = createService();
    Path targetDir = dir.resolve("downloads");

    Files.createDirectories(targetDir);

    Path outsidePartFile = dir.resolve("outside.part");
    Files.writeString(outsidePartFile, "some content");

    assertThrows(
        IOException.class,
        () -> service.finalizeDownload(
            outsidePartFile, targetDir, "hello.txt"));

    assertTrue(Files.exists(outsidePartFile));
  }

  @Test
  void finalizeDownloadCreatesNumberedNamesForMultipleDuplicates() throws Exception {
    LocalFileService service = createService();
    Path targetDir = dir.resolve("downloads");

    Files.createDirectories(targetDir);

    Files.writeString(targetDir.resolve("hello.txt"), "original");

    Path firstPart = service.partFileFor(targetDir, "hello.txt");
    Files.writeString(firstPart, "first download", StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);

    Path firstResult = service.finalizeDownload(
        firstPart, targetDir, "hello.txt");

    Path secondPart = service.partFileFor(targetDir, "hello.txt");
    Files.writeString(secondPart, "second download", StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);

    Path secondResult = service.finalizeDownload(
        secondPart, targetDir, "hello.txt");

    assertEquals("hello (1).txt", firstResult.getFileName().toString());
    assertEquals("hello (2).txt", secondResult.getFileName().toString());

    assertEquals("original", Files.readString(targetDir.resolve("hello.txt")));
    assertEquals("first download", Files.readString(firstResult));
    assertEquals("second download", Files.readString(secondResult));
    service.confirmFinalizedDownload(firstResult);
    service.confirmFinalizedDownload(secondResult);
    try (var files = Files.list(targetDir)) {
      assertEquals(3, files.count());
    }
  }

  @Test
  void describeReturnsCorrectMetadataAndSha256() throws Exception {
    LocalFileService service = createService();

    Path source = dir.resolve("hello.txt");
    Files.writeString(source, "hello");

    var metadata = service.describe(source, "transfer-123");

    assertEquals("transfer-123", metadata.transferId());
    assertEquals("hello.txt", metadata.fileName());
    assertEquals(5, metadata.sizeBytes());
    assertEquals(
        "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824",
        metadata.sha256());
  }

  @Test
  void describeRejectsMissingFile() {
    LocalFileService service = createService();

    assertThrows(
        IOException.class,
        () -> service.describe(dir.resolve("missing.txt"), "transfer-123"));
  }

  @Test
  void finalizeDownloadRejectsPathTraversalFilename() throws Exception {
    LocalFileService service = createService();
    Path targetDir = dir.resolve("downloads");

    Path partFile = service.partFileFor(targetDir, "hello.txt");
    Files.writeString(partFile, "some content", StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);

    assertThrows(
        IllegalArgumentException.class,
        () -> service.finalizeDownload(
            partFile, targetDir, "../outside.txt"));

    assertTrue(Files.exists(partFile));
    assertFalse(Files.exists(dir.resolve("outside.txt")));
  }

  @Test
  void finalizeDownloadRejectsSymbolicLinkPartFile() throws Exception {
    LocalFileService service = createService();
    Path targetDir = dir.resolve("downloads");

    Files.createDirectories(targetDir);

    Path originalFile = dir.resolve("original.txt");
    Files.writeString(originalFile, "original content");

    Path link = targetDir.resolve("linked.part");

    try {
      Files.createSymbolicLink(link, originalFile);
    } catch (UnsupportedOperationException | IOException | SecurityException exception) {
      assumeTrue(false,
          "Symbolic links unavailable: " + exception.getMessage());
      return;
    }

    assertThrows(
        IOException.class,
        () -> service.finalizeDownload(link, targetDir, "hello.txt"));

    assertEquals("original content", Files.readString(originalFile));
  }

  @Test
  void deletePartFileDeletesFileFromCustomDestinationDirectory() throws Exception {
    LocalFileService service = createService();

    Path customDir = dir.resolve("custom-downloads");
    Path partFile = service.partFileFor(customDir, "custom.txt");

    Files.writeString(partFile, "temporary data", StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);

    service.deletePartFile(partFile);

    assertFalse(Files.exists(partFile));
  }

  @Test
  void deletePartFileDoesNotDeleteNonPartFile() throws Exception {
    LocalFileService service = createService();
    Path targetDir = dir.resolve("downloads");
    Files.createDirectories(targetDir);

    Path ordinaryFile = targetDir.resolve("important.txt");
    Files.writeString(ordinaryFile, "important data");

    service.deletePartFile(ordinaryFile);

    assertTrue(Files.exists(ordinaryFile));
  }

  @Test
  void finalizeDownloadDoesNotOverwriteExistingNumberedDuplicate() throws Exception {
    LocalFileService service = createService();
    Path targetDir = dir.resolve("downloads");
    Files.createDirectories(targetDir);

    Files.writeString(targetDir.resolve("hello.txt"), "original");
    Files.writeString(targetDir.resolve("hello (1).txt"), "first duplicate");

    Path partFile = service.partFileFor(targetDir, "hello.txt");
    Files.writeString(partFile, "new content", StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);

    Path result = service.finalizeDownload(partFile, targetDir, "hello.txt");

    assertEquals("hello (2).txt", result.getFileName().toString());
    assertEquals("original", Files.readString(targetDir.resolve("hello.txt")));
    assertEquals("first duplicate", Files.readString(targetDir.resolve("hello (1).txt")));
    assertEquals("new content", Files.readString(result));
    service.confirmFinalizedDownload(result);
    try (var files = Files.list(targetDir)) {
      assertEquals(3, files.count());
    }
  }

  @Test
  void describeRejectsOversizedFile() throws Exception {
    AppConfig config = new AppConfig(
        "test-device",
        "Test Device",
        5000,
        6000,
        1000L,
        5000L,
        8192,
        dir.resolve("downloads"),
        4L);

    LocalFileService service = new LocalFileService(config);

    Path source = dir.resolve("large.txt");
    Files.writeString(source, "hello");

    assertThrows(
        IOException.class,
        () -> service.describe(source, "transfer-123"));
  }

  @Test
  void finalizeDownloadKeepsDuplicateFilenameWithin255Bytes() throws Exception {
    LocalFileService service = createService();
    Path targetDir = dir.resolve("downloads");

    Files.createDirectories(targetDir);

    String longName = "a".repeat(251) + ".txt";

    Path existingFile = targetDir.resolve(longName);
    Files.writeString(existingFile, "original");

    Path partFile = service.partFileFor(targetDir, longName);
    Files.writeString(partFile, "new content", StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);

    Path result = service.finalizeDownload(
        partFile, targetDir, longName);

    int filenameBytes = result.getFileName().toString()
        .getBytes(java.nio.charset.StandardCharsets.UTF_8).length;

    assertTrue(filenameBytes <= 255);
    assertEquals("original", Files.readString(existingFile));
    assertEquals("new content", Files.readString(result));
    service.confirmFinalizedDownload(result);
    try (var files = Files.list(targetDir)) {
      assertEquals(2, files.count());
    }
  }

  @Test
  void partFileRejectsInvalidFileName() {
    LocalFileService service = createService();

    assertThrows(
        IllegalArgumentException.class,
        () -> service.partFileFor(dir.resolve("downloads"), ".."));
  }

  
  @Test
  void openChunkReaderReadsFileInChunks() throws Exception {
    LocalFileService service = createService();
    Path source = dir.resolve("chunks.bin");
    Files.write(source, new byte[] {1, 2, 3, 4, 5});

    try (var reader = service.openChunkReader(source, 2)) {
      byte[] buffer = new byte[8];

      assertEquals(2, reader.read(buffer));
      assertArrayEquals(new byte[] {1, 2}, java.util.Arrays.copyOf(buffer, 2));
      assertEquals(2, reader.read(buffer));
      assertArrayEquals(new byte[] {3, 4}, java.util.Arrays.copyOf(buffer, 2));
      assertEquals(1, reader.read(buffer));
      assertEquals(5, buffer[0]);
      assertEquals(-1, reader.read(buffer));
    }
  }
}
