package com.fileshare.app;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fileshare.contracts.config.AppConfig;
import com.fileshare.contracts.model.Peer;
import com.fileshare.contracts.model.PeerStatus;
import com.fileshare.contracts.model.TransferDirection;
import com.fileshare.contracts.model.TransferSession;
import com.fileshare.contracts.model.TransferStatus;
import com.fileshare.contracts.port.ApprovalDecision;
import com.fileshare.discovery.UdpDiscoveryService;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Properties;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * End-to-end edge-case tests over the real discovery, TCP, file, and transfer
 * pipeline.
 */
@Timeout(30)
class EdgeCaseIntegrationTest {

  private static final int CHUNK_SIZE = AppConfig.DEFAULT_BUFFER_SIZE;
  private static final String VERIFIED = "SHA-256 verified";

  @TempDir
  Path tempDir;

  private final InetAddress loopback = InetAddress.getLoopbackAddress();

  @Test
  void transfersEmptyFile() throws Exception {
    assertBoundaryTransfer("empty.bin", 0, 101L);
  }

  @Test
  void transfersOneByteFile() throws Exception {
    assertBoundaryTransfer("one-byte.bin", 1, 102L);
  }

  @Test
  void transfersChunkMinusOneFile() throws Exception {
    assertBoundaryTransfer("chunk-minus-one.bin", CHUNK_SIZE - 1, 103L);
  }

  @Test
  void transfersExactOneChunkFile() throws Exception {
    assertBoundaryTransfer("exact-chunk.bin", CHUNK_SIZE, 104L);
  }

  @Test
  void transfersChunkPlusOneFile() throws Exception {
    assertBoundaryTransfer("chunk-plus-one.bin", CHUNK_SIZE + 1, 105L);
  }

  @Test
  void renamesDuplicateFileNamesWithoutOverwriting() throws Exception {
    byte[] firstBytes = data(10_000, 201L);
    byte[] secondBytes = data(12_000, 202L);
    byte[] thirdBytes = data(8_000, 203L);

    Path first = Files.write(Files.createDirectory(tempDir.resolve("src1")).resolve("duplicate.txt"), firstBytes);
    Path second = Files.write(Files.createDirectory(tempDir.resolve("src2")).resolve("duplicate.txt"), secondBytes);
    Path third = Files.write(Files.createDirectory(tempDir.resolve("src3")).resolve("duplicate.txt"), thirdBytes);

    try (Apps apps = startApps(0)) {
      Path downloadDir = apps.receiver.config().downloadDir();
      apps.receiver.engine().setIncomingRequestHandler((file, from) -> ApprovalDecision.accept(downloadDir));
      Peer peer = awaitPeer(apps.sender, apps.receiver.config().deviceId());

      sendAndAssertVerified(apps, peer, first, firstBytes, downloadDir.resolve("duplicate.txt"));
      sendAndAssertVerified(apps, peer, second, secondBytes, downloadDir.resolve("duplicate (1).txt"));
      sendAndAssertVerified(apps, peer, third, thirdBytes, downloadDir.resolve("duplicate (2).txt"));

      // Earlier files must remain untouched.
      assertArrayEquals(firstBytes, Files.readAllBytes(downloadDir.resolve("duplicate.txt")));
      assertArrayEquals(secondBytes, Files.readAllBytes(downloadDir.resolve("duplicate (1).txt")));
      assertTrue(hasNoIncompleteDownloadFiles(downloadDir));
    }
  }

  @Test
  void transfersFileNameWithSpacesAndUnicode() throws Exception {
    // "my report résumé 日本語.txt" written with Unicode escapes to stay independent
    // of source encoding.
    String fileName = "my report r\u00e9sum\u00e9 \u65e5\u672c\u8a9e.txt";
    byte[] content = data(20_000, 301L);
    Path source = Files.write(tempDir.resolve(fileName), content);

    try (Apps apps = startApps(0)) {
      Path downloadDir = apps.receiver.config().downloadDir();
      apps.receiver.engine().setIncomingRequestHandler((file, from) -> ApprovalDecision.accept(downloadDir));
      Peer peer = awaitPeer(apps.sender, apps.receiver.config().deviceId());

      sendAndAssertVerified(apps, peer, source, content, downloadDir.resolve(fileName));
      assertTrue(hasNoIncompleteDownloadFiles(downloadDir));
    }
  }

  @Test
  void rejectsOversizedFileBeforeHandlerRuns() throws Exception {
    byte[] content = data(1_025, 401L);
    Path source = Files.write(tempDir.resolve("oversized.bin"), content);
    AtomicBoolean handlerCalled = new AtomicBoolean();

    try (Apps apps = startApps(1_024L)) {
      Path downloadDir = apps.receiver.config().downloadDir();
      apps.receiver.engine().setIncomingRequestHandler((file, from) -> {
        handlerCalled.set(true);
        return ApprovalDecision.accept(downloadDir);
      });
      Peer peer = awaitPeer(apps.sender, apps.receiver.config().deviceId());

      TransferSession sent = apps.sender.engine().send(peer, source);
      await(() -> sent.status().isTerminal(), "sender rejection");
      TransferSession received = awaitSession(apps.receiver, sent.transferId());
      await(() -> received.status().isTerminal(), "receiver rejection");

      assertEquals(TransferStatus.REJECTED, sent.status());
      assertEquals("file too large", sent.message().orElseThrow());
      assertEquals(TransferStatus.REJECTED, received.status());
      assertEquals("file too large", received.message().orElseThrow());
      assertFalse(handlerCalled.get());
      assertFalse(Files.exists(downloadDir.resolve("oversized.bin")));
      assertTrue(hasNoIncompleteDownloadFiles(downloadDir));
    }
  }

  @Test
  void failsWhenReceiverIsUnreachable() throws Exception {
    byte[] content = data(8_192, 501L);
    Path source = Files.write(tempDir.resolve("unreachable.bin"), content);
    int unusedPort = tcpPort();

    try (AppContext sender = createApp("sender", udpPort(), tcpPort(),
        tempDir.resolve("sender-downloads"), loopbackAddress(1), loopbackAddress(2), 0)) {
      sender.start();
      Peer offline = Peer.manual("127.0.0.1", unusedPort, "unreachable");

      TransferSession sent = sender.engine().send(offline, source);
      await(() -> sent.status().isTerminal(), "unreachable peer failure");

      assertEquals(TransferStatus.FAILED, sent.status());
      assertTrue(sent.message().isPresent());
    }
  }

  @Test
  void failsAndCleansUpWhenSenderDisappearsMidTransfer() throws Exception {
    byte[] content = data(512 * 1024, 601L);
    Path source = Files.write(tempDir.resolve("dropped.bin"), content);

    try (Apps apps = startApps(0);
        TcpProxy proxy = new TcpProxy(apps.receiver.config().tcpPort(), 128 * 1024)) {
      Path downloadDir = apps.receiver.config().downloadDir();
      apps.receiver.engine().setIncomingRequestHandler((file, from) -> ApprovalDecision.accept(downloadDir));
      Peer viaProxy = Peer.manual("127.0.0.1", proxy.port(), "receiver");

      TransferSession sent = apps.sender.engine().send(viaProxy, source);
      assertTrue(proxy.awaitThreshold(5, TimeUnit.SECONDS), "Proxy did not reach mid-transfer byte threshold");

      TransferSession received = awaitSession(apps.receiver, sent.transferId());
      await(() -> received.direction() == TransferDirection.DOWNLOAD
          && received.status() == TransferStatus.RUNNING
          && received.progress().transferredBytes() > 0
          && hasNonEmptyPartFile(downloadDir), "receiver actively writing .part file");

      // Abruptly sever both directions without sending CANCEL or TRANSFER_COMPLETE.
      proxy.dropConnections();

      await(() -> sent.status().isTerminal(), "sender failure after disconnect");
      await(() -> received.status().isTerminal(), "receiver failure after disconnect");
      await(() -> hasNoIncompleteDownloadFiles(downloadDir), "receiver .part cleanup after disconnect");

      assertEquals(TransferStatus.FAILED, sent.status());
      assertEquals(TransferStatus.FAILED, received.status());
      assertFalse(Files.exists(downloadDir.resolve("dropped.bin")));
    }
  }

  @Test
  void cancelsAtEarlyStageWhileAwaitingApproval() throws Exception {
    byte[] content = data(CHUNK_SIZE, 701L);
    Path source = Files.write(tempDir.resolve("early-cancel.bin"), content);
    CountDownLatch requestReceived = new CountDownLatch(1);
    CountDownLatch releaseHandler = new CountDownLatch(1);

    try (Apps apps = startApps(0)) {
      Path downloadDir = apps.receiver.config().downloadDir();
      apps.receiver.engine().setIncomingRequestHandler((file, from) -> {
        requestReceived.countDown();
        try {
          releaseHandler.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        return ApprovalDecision.accept(downloadDir);
      });
      try {
        Peer peer = awaitPeer(apps.sender, apps.receiver.config().deviceId());
        TransferSession sent = apps.sender.engine().send(peer, source);

        assertTrue(requestReceived.await(5, TimeUnit.SECONDS), "Receiver did not receive request");
        TransferSession received = awaitSession(apps.receiver, sent.transferId());

        apps.sender.engine().cancel(sent.transferId());

        // Receiver must detect the framed CANCEL without waiting for the approval
        // handler.
        await(() -> sent.status() == TransferStatus.CANCELLED, "sender early cancel");
        await(() -> received.status() == TransferStatus.CANCELLED, "receiver early cancel");

        assertEquals(TransferStatus.CANCELLED, sent.status());
        assertEquals(TransferStatus.CANCELLED, received.status());
        assertFalse(Files.exists(downloadDir.resolve("early-cancel.bin")));
        assertTrue(hasNoIncompleteDownloadFiles(downloadDir));
      } finally {
        releaseHandler.countDown();
      }
    }
  }

  @Test
  void cancelsAtLateStageNearCompletion() throws Exception {
    long size = 64L * 1024 * 1024;
    long holdAfterBytes = 50L * 1024 * 1024;
    long minReceivedBytes = 48L * 1024 * 1024;
    Path source = tempDir.resolve("late-cancel.bin");
    writeFile(source, size, 702L);

    try (Apps apps = startApps(0);
        TcpProxy proxy = new TcpProxy(apps.receiver.config().tcpPort(), holdAfterBytes)) {
      Path downloadDir = apps.receiver.config().downloadDir();
      apps.receiver.engine().setIncomingRequestHandler((file, from) -> ApprovalDecision.accept(downloadDir));
      Peer viaProxy = Peer.manual("127.0.0.1", proxy.port(), "receiver");

      TransferSession sent = apps.sender.engine().send(viaProxy, source);
      assertTrue(proxy.awaitThreshold(15, TimeUnit.SECONDS), "Proxy did not reach late-transfer byte threshold");

      TransferSession received = awaitSession(apps.receiver, sent.transferId());
      await(() -> received.status() == TransferStatus.RUNNING
          && received.progress().transferredBytes() >= minReceivedBytes,
          "receiver reaching >= 75% progress");
      assertTrue(received.progress().transferredBytes() < size, "Transfer finished before late cancel");

      apps.sender.engine().cancel(sent.transferId());
      await(() -> sent.status() == TransferStatus.CANCELLED, "sender late cancel");
      // Resume forwarding without dropping the socket so cancellation propagates
      // naturally from the sender.
      proxy.release();

      await(() -> received.status() == TransferStatus.FAILED, "receiver failure on late cancel");
      await(() -> hasNoIncompleteDownloadFiles(downloadDir), "receiver .part cleanup after late cancel");

      assertEquals(TransferStatus.CANCELLED, sent.status());
      assertEquals(TransferStatus.FAILED, received.status());
      assertFalse(Files.exists(downloadDir.resolve("late-cancel.bin")));
    }
  }

  private void assertBoundaryTransfer(String fileName, int size, long seed) throws Exception {
    byte[] content = data(size, seed);
    Path source = Files.write(tempDir.resolve(fileName), content);

    try (Apps apps = startApps(0)) {
      Path downloadDir = apps.receiver.config().downloadDir();
      apps.receiver.engine().setIncomingRequestHandler((file, from) -> ApprovalDecision.accept(downloadDir));
      Peer peer = awaitPeer(apps.sender, apps.receiver.config().deviceId());

      sendAndAssertVerified(apps, peer, source, content, downloadDir.resolve(fileName));
      assertTrue(hasNoIncompleteDownloadFiles(downloadDir));
    }
  }

  private static void sendAndAssertVerified(
      Apps apps, Peer peer, Path source, byte[] expectedBytes, Path expectedDest) throws Exception {
    String expectedHash = sha256(expectedBytes);
    TransferSession sent = apps.sender.engine().send(peer, source);

    await(() -> sent.status().isTerminal(), "sender completion for " + source.getFileName());
    TransferSession received = awaitSession(apps.receiver, sent.transferId());
    await(() -> received.status().isTerminal(), "receiver completion for " + source.getFileName());

    assertEquals(TransferStatus.COMPLETED, sent.status());
    assertEquals(TransferStatus.COMPLETED, received.status());
    assertEquals(VERIFIED, sent.message().orElse(""));
    assertEquals(VERIFIED, received.message().orElse(""));
    assertEquals(expectedHash, sent.file().sha256());
    assertEquals(expectedHash, received.file().sha256());
    assertTrue(Files.exists(expectedDest), "Expected file missing: " + expectedDest);
    assertArrayEquals(expectedBytes, Files.readAllBytes(expectedDest));
    await(() -> hasNoIncompleteDownloadFiles(expectedDest.toAbsolutePath().getParent()),
        "receiver incomplete-file cleanup for " + expectedDest.getFileName());
  }

  private Apps startApps(long receiverMaxFileSizeBytes) throws Exception {
    int discoveryUdp = udpPort();
    int senderTcp = tcpPort();
    int receiverTcp = tcpPort();
    while (senderTcp == receiverTcp) {
      receiverTcp = tcpPort();
    }

    InetAddress senderAddress = loopbackAddress(1);
    InetAddress receiverAddress = loopbackAddress(2);

    AppContext sender = createApp("sender", discoveryUdp, senderTcp,
        tempDir.resolve("sender-downloads"), senderAddress, receiverAddress, 0);
    AppContext receiver = createApp("receiver", discoveryUdp, receiverTcp,
        tempDir.resolve("receiver-downloads"), receiverAddress, senderAddress, receiverMaxFileSizeBytes);

    try {
      receiver.start();
      sender.start();
      return new Apps(sender, receiver);
    } catch (Exception failure) {
      sender.close();
      receiver.close();
      throw failure;
    }
  }

  private AppContext createApp(String id, int udp, int tcp, Path downloads,
      InetAddress bindAddress, InetAddress targetAddress, long maxFileSizeBytes) {
    AppConfig config = new AppConfig(
        id + "-" + UUID.randomUUID(),
        id,
        udp,
        tcp,
        50,
        3_000,
        CHUNK_SIZE,
        downloads,
        maxFileSizeBytes);

    Properties options = new Properties();
    options.setProperty("backend.discovery", "udp");
    options.setProperty("backend.transport", "tcp");
    options.setProperty("backend.files", "local");
    options.setProperty("backend.engine", "network");

    return PipelineFactory.create(config, options, backend -> new UdpDiscoveryService(
        backend.config(),
        backend.peers(),
        backend.executor(),
        bindAddress,
        List.of(targetAddress)));
  }

  private static Peer awaitPeer(AppContext app, String id) throws InterruptedException {
    await(() -> app.peers().find(id)
        .map(peer -> peer.status() == PeerStatus.ONLINE)
        .orElse(false), "peer discovery: " + id);
    return app.peers().find(id).orElseThrow();
  }

  private static TransferSession awaitSession(AppContext app, String transferId) throws InterruptedException {
    await(() -> app.transfers().find(transferId).isPresent(), "session registration: " + transferId);
    return app.transfers().find(transferId).orElseThrow();
  }

  private static void await(BooleanSupplier condition, String description) throws InterruptedException {
    long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
      Thread.sleep(10);
    }
    assertTrue(condition.getAsBoolean(), "Timed out waiting for " + description);
  }

  private static boolean hasNonEmptyPartFile(Path directory) {
    if (!Files.exists(directory)) {
      return false;
    }
    try (var files = Files.list(directory)) {
      return files.anyMatch(path -> path.getFileName().toString().endsWith(".part")
          && Files.isRegularFile(path)
          && fileHasContent(path));
    } catch (IOException e) {
      return false;
    }
  }

  private static boolean hasNoIncompleteDownloadFiles(Path directory) {
    if (!Files.exists(directory)) {
      return true;
    }
    try (var files = Files.list(directory)) {
      return files.noneMatch(path -> path.getFileName().toString().endsWith(".part")
          || path.getFileName().toString().startsWith(".fileshare-owner-"));
    } catch (IOException e) {
      return false;
    }
  }

  private static boolean fileHasContent(Path path) {
    try {
      return Files.size(path) > 0;
    } catch (IOException e) {
      return false;
    }
  }

  private int udpPort() throws IOException {
    try (DatagramSocket socket = new DatagramSocket(0, loopback)) {
      return socket.getLocalPort();
    }
  }

  private int tcpPort() throws IOException {
    try (ServerSocket socket = new ServerSocket(0, 50, loopback)) {
      return socket.getLocalPort();
    }
  }

  private static InetAddress loopbackAddress(int lastOctet) {
    try {
      return InetAddress.getByAddress(new byte[] { 127, 0, 0, (byte) lastOctet });
    } catch (java.net.UnknownHostException e) {
      throw new AssertionError(e);
    }
  }

  private static byte[] data(int size, long seed) {
    byte[] bytes = new byte[size];
    if (size > 0) {
      new Random(seed).nextBytes(bytes);
    }
    return bytes;
  }

  private static void writeFile(Path path, long size, long seed) throws IOException {
    byte[] chunk = data(CHUNK_SIZE, seed);
    try (OutputStream out = Files.newOutputStream(path)) {
      long remaining = size;
      while (remaining > 0) {
        int count = (int) Math.min(chunk.length, remaining);
        out.write(chunk, 0, count);
        remaining -= count;
      }
    }
  }

  private static String sha256(byte[] bytes) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
  }

  private record Apps(AppContext sender, AppContext receiver) implements AutoCloseable {
    @Override
    public void close() {
      sender.close();
      receiver.close();
    }
  }

  /**
   * Minimal loopback TCP relay that pauses sender-to-receiver forwarding once
   * {@code holdAfterBytes}
   * have crossed the wire, allowing deterministic mid-transfer drops and
   * late-stage cancels.
   */
  private static final class TcpProxy implements AutoCloseable {
    private final ServerSocket server;
    private final int targetPort;
    private final long holdAfterBytes;
    private final ExecutorService executor = Executors.newCachedThreadPool(runnable -> {
      Thread thread = new Thread(runnable, "edge-case-proxy");
      thread.setDaemon(true);
      return thread;
    });
    private final CountDownLatch thresholdReached = new CountDownLatch(1);
    private final CountDownLatch releaseGate = new CountDownLatch(1);
    private final AtomicLong forwarded = new AtomicLong();
    private volatile boolean dropped;
    private volatile Socket clientSocket;
    private volatile Socket upstreamSocket;

    private TcpProxy(int targetPort, long holdAfterBytes) throws IOException {
      this.targetPort = targetPort;
      this.holdAfterBytes = holdAfterBytes;
      this.server = new ServerSocket(0, 5, InetAddress.getLoopbackAddress());
      executor.submit(this::acceptOne);
    }

    int port() {
      return server.getLocalPort();
    }

    boolean awaitThreshold(long timeout, TimeUnit unit) throws InterruptedException {
      return thresholdReached.await(timeout, unit);
    }

    void release() {
      releaseGate.countDown();
    }

    void dropConnections() {
      dropped = true;
      releaseGate.countDown();
      abortSocket(clientSocket);
      abortSocket(upstreamSocket);
    }

    private void acceptOne() {
      try {
        Socket client = server.accept();
        Socket upstream = new Socket(InetAddress.getLoopbackAddress(), targetPort);
        this.clientSocket = client;
        this.upstreamSocket = upstream;
        if (dropped) {
          abortSocket(client);
          abortSocket(upstream);
          return;
        }
        executor.submit(() -> forwardSenderToReceiver(client, upstream));
        executor.submit(() -> forwardAll(upstream, client));
      } catch (IOException ignored) {
        // Closed during teardown.
      }
    }

    private void forwardSenderToReceiver(Socket from, Socket to) {
      byte[] buffer = new byte[CHUNK_SIZE];
      try (InputStream in = from.getInputStream(); OutputStream out = to.getOutputStream()) {
        while (!dropped && forwarded.get() < holdAfterBytes) {
          int maxRead = (int) Math.min(buffer.length, holdAfterBytes - forwarded.get());
          int read = in.read(buffer, 0, maxRead);
          if (read == -1) {
            return;
          }
          out.write(buffer, 0, read);
          out.flush();
          forwarded.addAndGet(read);
        }
        if (forwarded.get() >= holdAfterBytes) {
          thresholdReached.countDown();
          releaseGate.await(10, TimeUnit.SECONDS);
        }
        if (dropped) {
          return;
        }
        int read;
        while ((read = in.read(buffer)) != -1) {
          out.write(buffer, 0, read);
          out.flush();
        }
      } catch (IOException | InterruptedException ignored) {
        if (Thread.currentThread().isInterrupted()) {
          Thread.currentThread().interrupt();
        }
      }
    }

    private static void forwardAll(Socket from, Socket to) {
      byte[] buffer = new byte[CHUNK_SIZE];
      try (InputStream in = from.getInputStream(); OutputStream out = to.getOutputStream()) {
        int read;
        while ((read = in.read(buffer)) != -1) {
          out.write(buffer, 0, read);
          out.flush();
        }
      } catch (IOException ignored) {
        // Expected when sockets are dropped or closed.
      }
    }

    private static void abortSocket(Socket socket) {
      if (socket == null) {
        return;
      }
      try {
        socket.setSoLinger(true, 0);
      } catch (IOException ignored) {
        // Fall back to regular close below.
      }
      try {
        socket.close();
      } catch (IOException ignored) {
        // Best-effort cleanup.
      }
    }

    @Override
    public void close() {
      dropConnections();
      try {
        server.close();
      } catch (IOException ignored) {
        // Best-effort cleanup.
      }
      executor.shutdownNow();
    }
  }
}
