package com.fileshare.transfer;

import com.fileshare.contracts.model.FileMetadata;
import com.fileshare.contracts.model.TransferDirection;
import com.fileshare.contracts.model.TransferSession;
import com.fileshare.contracts.model.TransferStatus;
import com.fileshare.contracts.port.FileService;
import com.fileshare.contracts.port.PeerConnection;
import com.fileshare.contracts.protocol.MessageType;
import com.fileshare.contracts.protocol.ProtocolMessage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class DownloadTaskTest {

  @TempDir
  Path dir;

  private static String sha256(byte[] data) throws Exception {
    return HexFormat.of().formatHex(
        MessageDigest.getInstance("SHA-256").digest(data));
  }

  private TransferSession createSession(byte[] data, String hash) {
    FileMetadata metadata = new FileMetadata(
        "download-test",
        "payload.bin",
        data.length,
        hash);

    return new TransferSession(
        metadata,
        null,
        TransferDirection.DOWNLOAD);
  }

  private static class TestConnection implements PeerConnection {

    private final InputStream input;
    private final ProtocolMessage completion;
    private final List<ProtocolMessage> sent = new ArrayList<>();
    private boolean closed;
    private boolean failOnSend;

    TestConnection(byte[] data, String transferId) {
      this(data, ProtocolMessage.complete(transferId));
    }

    TestConnection(byte[] data, ProtocolMessage completion) {
      this.input = new ByteArrayInputStream(data);
      this.completion = completion;
    }

    @Override
    public void send(ProtocolMessage message) throws IOException {
      if (failOnSend) {
        throw new IOException("Simulated acknowledgment failure");
      }

      sent.add(message);
    }

    @Override
    public ProtocolMessage receive() {
      return completion;
    }

    @Override
    public InputStream rawInput() {
      return input;
    }

    @Override
    public OutputStream rawOutput() {
      throw new UnsupportedOperationException();
    }

    @Override
    public String remoteDescription() {
      return "test-peer";
    }

    @Override
    public void close() {
      closed = true;
    }
  }

  private static class TestFileService implements FileService {

    private Path lastPartFile;
    private boolean failFinalize;
    private int confirmationFailuresRemaining;
    private int confirmationAttempts;
    private int rollbackAttempts;

    @Override
    public FileMetadata describe(Path file, String id) throws IOException {
      throw new UnsupportedOperationException();
    }

    @Override
    public Path partFileFor(Path targetDir, String fileName)
        throws IOException {

      lastPartFile = Files.createTempFile(
          targetDir,
          "download-",
          ".part");

      return lastPartFile;
    }

    @Override
    public Path finalizeDownload(
        Path partFile,
        Path targetDir,
        String fileName) throws IOException {
      if (failFinalize) {
        throw new IOException("Simulated finalization failure");
      }

      return Files.move(
          partFile,
          targetDir.resolve(fileName));
    }

    @Override
    public void rollbackFinalizedDownload(Path finalizedFile) throws IOException {
      rollbackAttempts++;
      if (finalizedFile != null) {
        Files.deleteIfExists(finalizedFile);
      }
    }

    @Override
    public void confirmFinalizedDownload(Path finalizedFile) throws IOException {
      confirmationAttempts++;
      if (confirmationFailuresRemaining > 0) {
        confirmationFailuresRemaining--;
        throw new IOException("Simulated ownership cleanup failure");
      }
    }

    @Override
    public void deletePartFile(Path partFile) {
      try {
        Files.deleteIfExists(partFile);
      } catch (IOException ignored) {
        // FileService contract requires cleanup not to throw.
      }
    }
  }

  private void runTask(
      TransferSession session,
      TestConnection connection,
      TestFileService files,
      InMemoryTransferStore store) {
    store.register(session);

    DownloadTask task = new DownloadTask(
        session,
        connection,
        files,
        dir,
        1024,
        store);

    task.run();
  }

  @Test
  void successfulDownloadVerifiesHashAndFinalizesFile() throws Exception {

    byte[] data = "Hello from DownloadTask".getBytes();
    String expectedHash = sha256(data);

    TransferSession session = createSession(data, expectedHash);
    TestConnection connection = new TestConnection(data, session.transferId());
    TestFileService files = new TestFileService();

    runTask(session, connection, files, new InMemoryTransferStore());

    assertEquals(TransferStatus.COMPLETED, session.status());
    assertEquals("SHA-256 verified", session.message().orElse(""));
    assertEquals(data.length, session.progress().transferredBytes());

    Path downloadedFile = dir.resolve("payload.bin");

    assertTrue(Files.exists(downloadedFile));
    assertArrayEquals(data, Files.readAllBytes(downloadedFile));

    assertEquals(1, connection.sent.size());
    assertEquals(MessageType.HASH_RESULT, connection.sent.get(0).type());
    assertEquals("true", connection.sent.get(0).fields().get("ok"));
    assertEquals(expectedHash, connection.sent.get(0).fields().get("calculatedSha256"));

    assertTrue(connection.closed);
    assertFalse(Files.exists(files.lastPartFile));
  }

  @Test
  void confirmationFailureIsReportedAndRetriedWithoutRollingBack() throws Exception {
    byte[] data = "Verified payload".getBytes();
    TransferSession session = createSession(data, sha256(data));
    TestConnection connection = new TestConnection(data, session.transferId());
    TestFileService files = new TestFileService();
    files.confirmationFailuresRemaining = 1;

    runTask(session, connection, files, new InMemoryTransferStore());

    assertEquals(TransferStatus.COMPLETED, session.status());
    assertEquals(2, files.confirmationAttempts);
    assertEquals(0, files.rollbackAttempts);
    assertTrue(session.message().orElseThrow().contains("Simulated ownership cleanup failure"));
    assertTrue(session.message().orElseThrow().contains("retry succeeded"));
    assertArrayEquals(data, Files.readAllBytes(dir.resolve("payload.bin")));
    assertFalse(Files.exists(files.lastPartFile));
    assertEquals(1, connection.sent.size());
    assertEquals("true", connection.sent.get(0).fields().get("ok"));
    assertTrue(connection.closed);
  }

  @Test
  void persistentConfirmationFailureReportsPathAndAllowsLaterRetry() throws Exception {
    byte[] data = "Verified payload".getBytes();
    TransferSession session = createSession(data, sha256(data));
    TestConnection connection = new TestConnection(data, session.transferId());
    TestFileService files = new TestFileService();
    files.confirmationFailuresRemaining = 2;

    runTask(session, connection, files, new InMemoryTransferStore());

    Path finalizedFile = dir.resolve("payload.bin");
    assertEquals(TransferStatus.COMPLETED, session.status());
    assertEquals(2, files.confirmationAttempts);
    assertEquals(0, files.rollbackAttempts);
    assertTrue(session.message().orElseThrow().contains("File cleanup failed"));
    assertTrue(session.message().orElseThrow().contains("Simulated ownership cleanup failure"));
    assertTrue(session.message().orElseThrow().contains(finalizedFile.toString()));
    assertArrayEquals(data, Files.readAllBytes(finalizedFile));
    assertFalse(Files.exists(files.lastPartFile));
    assertEquals(1, connection.sent.size());
    assertEquals("true", connection.sent.get(0).fields().get("ok"));
    assertTrue(connection.closed);

    files.confirmFinalizedDownload(finalizedFile);
    assertEquals(3, files.confirmationAttempts);
    assertArrayEquals(data, Files.readAllBytes(finalizedFile));
  }

  @Test
  void hashMismatchFailsAndDeletesPartFile() throws Exception {

    byte[] data = "Corrupted content".getBytes();
    String actualHash = sha256(data);

    TransferSession session = createSession(data, "0".repeat(64));
    TestConnection connection = new TestConnection(data, session.transferId());
    TestFileService files = new TestFileService();

    runTask(session, connection, files, new InMemoryTransferStore());

    assertEquals(TransferStatus.FAILED, session.status());
    assertEquals("integrity check failed", session.message().orElse(""));

    assertFalse(Files.exists(dir.resolve("payload.bin")));
    assertFalse(Files.exists(files.lastPartFile));

    assertEquals(1, connection.sent.size());
    assertEquals(MessageType.HASH_RESULT, connection.sent.get(0).type());
    assertEquals("false", connection.sent.get(0).fields().get("ok"));
    assertEquals(actualHash, connection.sent.get(0).fields().get("calculatedSha256"));

    assertTrue(connection.closed);
  }

  @Test
  void prematureEndOfStreamFailsAndDeletesPartFile() throws Exception {

    byte[] expectedData = "Expected longer content".getBytes();
    byte[] receivedData = "Short".getBytes();

    TransferSession session = createSession(
        expectedData,
        sha256(expectedData));

    TestConnection connection = new TestConnection(
        receivedData,
        session.transferId());

    TestFileService files = new TestFileService();

    runTask(session, connection, files, new InMemoryTransferStore());

    assertEquals(TransferStatus.FAILED, session.status());

    assertFalse(Files.exists(dir.resolve("payload.bin")));
    assertFalse(Files.exists(files.lastPartFile));

    assertTrue(connection.sent.isEmpty());
    assertTrue(connection.closed);
  }

  @Test
  void invalidCompletionMessageFailsAndDeletesPartFile() throws Exception {
    byte[] data = "Download payload".getBytes();
    TransferSession session = createSession(data, sha256(data));

    TestConnection connection = new TestConnection(
        data,
        ProtocolMessage.of(MessageType.TRANSFER_ACCEPT, session.transferId()));

    TestFileService files = new TestFileService();

    runTask(session, connection, files, new InMemoryTransferStore());

    assertEquals(TransferStatus.FAILED, session.status());
    assertFalse(Files.exists(dir.resolve("payload.bin")));
    assertFalse(Files.exists(files.lastPartFile));
    assertTrue(connection.sent.isEmpty());
    assertTrue(connection.closed);
  }

  @Test
  void cancellationDuringDownloadDeletesPartFile() throws Exception {
    byte[] data = "Download payload".getBytes();
    TransferSession session = createSession(data, sha256(data));

    InputStream cancellingInput = new ByteArrayInputStream(data) {
      @Override
      public synchronized int read(byte[] buffer, int offset, int length) {
        int bytesRead = super.read(buffer, offset, length);

        if (bytesRead > 0) {
          session.setStatus(TransferStatus.CANCELLED);
        }

        return bytesRead;
      }
    };

    TestConnection connection = new TestConnection(data, session.transferId()) {
      @Override
      public InputStream rawInput() {
        return cancellingInput;
      }
    };

    TestFileService files = new TestFileService();

    runTask(session, connection, files, new InMemoryTransferStore());

    assertEquals(TransferStatus.CANCELLED, session.status());
    assertFalse(Files.exists(dir.resolve("payload.bin")));
    assertFalse(Files.exists(files.lastPartFile));
    assertTrue(connection.sent.isEmpty());
    assertTrue(connection.closed);
  }

  @Test
  void finalizationFailureFailsAndDeletesPartFile() throws Exception {
    byte[] data = "Download payload".getBytes();
    TransferSession session = createSession(data, sha256(data));

    TestConnection connection = new TestConnection(data, session.transferId());
    TestFileService files = new TestFileService();
    files.failFinalize = true;

    runTask(session, connection, files, new InMemoryTransferStore());

    assertEquals(TransferStatus.FAILED, session.status());
    assertFalse(Files.exists(dir.resolve("payload.bin")));
    assertFalse(Files.exists(files.lastPartFile));
    assertTrue(connection.sent.isEmpty());
    assertTrue(connection.closed);
  }

  @Test
  void acknowledgmentFailureDoesNotMarkDownloadCompleted() throws Exception {
    byte[] data = "Download payload".getBytes();
    TransferSession session = createSession(data, sha256(data));

    TestConnection connection = new TestConnection(data, session.transferId());
    connection.failOnSend = true;

    TestFileService files = new TestFileService();

    runTask(session, connection, files, new InMemoryTransferStore());

    assertEquals(TransferStatus.FAILED, session.status());

    // Failed acknowledgment must roll back the published file.
    assertFalse(Files.exists(dir.resolve("payload.bin")));

    assertFalse(Files.exists(files.lastPartFile));
    assertTrue(connection.sent.isEmpty());
    assertTrue(connection.closed);
  }

  @Test
  void rejectedCompletionTransitionMarksDownloadFailed() throws Exception {
    byte[] data = "Download payload".getBytes();
    TransferSession session = createSession(data, sha256(data));

    TestConnection connection = new TestConnection(data, session.transferId());
    TestFileService files = new TestFileService();

    InMemoryTransferStore rejectingStore = new InMemoryTransferStore() {
      @Override
      public boolean transition(
          TransferSession transferSession,
          TransferStatus newStatus) {

        if (newStatus == TransferStatus.COMPLETED) {
          return false;
        }

        return super.transition(transferSession, newStatus);
      }
    };

    runTask(session, connection, files, rejectingStore);

    assertEquals(TransferStatus.FAILED, session.status());

    // Rejected completion must roll back the published file.
    assertFalse(Files.exists(dir.resolve("payload.bin")));
    assertEquals(1, connection.sent.size());
    assertEquals(MessageType.HASH_RESULT, connection.sent.get(0).type());
    assertEquals("true", connection.sent.get(0).fields().get("ok"));

    assertTrue(connection.closed);
    assertFalse(Files.exists(files.lastPartFile));
  }

  @Test
  void rejectedStartupTransitionMarksDownloadFailed() throws Exception {
    byte[] data = "Download payload".getBytes();
    TransferSession session = createSession(data, sha256(data));

    TestConnection connection = new TestConnection(data, session.transferId());
    TestFileService files = new TestFileService();

    InMemoryTransferStore rejectingStore = new InMemoryTransferStore() {
      @Override
      public boolean transition(
          TransferSession transferSession,
          TransferStatus newStatus) {

        if (newStatus == TransferStatus.CONNECTING) {
          return false;
        }

        return super.transition(transferSession, newStatus);
      }
    };

    runTask(session, connection, files, rejectingStore);

    assertEquals(TransferStatus.FAILED, session.status());
    assertNull(files.lastPartFile);
    assertTrue(connection.sent.isEmpty());
    assertTrue(connection.closed);
  }

  @Test
  void emptyFileDownloadsSuccessfully() throws Exception {

    byte[] data = new byte[0];

    TransferSession session = createSession(data, sha256(data));
    TestConnection connection = new TestConnection(data, session.transferId());
    TestFileService files = new TestFileService();

    runTask(session, connection, files, new InMemoryTransferStore());

    assertEquals(TransferStatus.COMPLETED, session.status());
    assertEquals("SHA-256 verified", session.message().orElse(""));
    assertEquals(0, session.progress().transferredBytes());
    assertEquals(100.0, session.progress().percentage());

    Path downloadedFile = dir.resolve("payload.bin");

    assertTrue(Files.exists(downloadedFile));
    assertEquals(0, Files.size(downloadedFile));

    assertEquals("true", connection.sent.get(0).fields().get("ok"));
    assertTrue(connection.closed);
  }
}
