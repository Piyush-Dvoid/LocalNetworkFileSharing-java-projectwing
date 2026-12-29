package com.fileshare.transfer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fileshare.contracts.config.AppConfig;
import com.fileshare.contracts.model.FileMetadata;
import com.fileshare.contracts.model.Peer;
import com.fileshare.contracts.model.TransferSession;
import com.fileshare.contracts.model.TransferStatus;
import com.fileshare.contracts.port.ApprovalDecision;
import com.fileshare.contracts.port.FileService;
import com.fileshare.contracts.port.PeerConnection;
import com.fileshare.contracts.port.TaskRunner;
import com.fileshare.contracts.port.TransferTransport;
import com.fileshare.contracts.protocol.ProtocolMessage;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** Sender and receiver engines in one JVM, connected through real loopback sockets. */
@Timeout(20)
class NetworkTransferEngineTest {

    @TempDir
    Path dir;

    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final InMemoryTransferStore sendStore = new InMemoryTransferStore();
    private final InMemoryTransferStore receiveStore = new InMemoryTransferStore();
    private final SocketTransport receiverTransport = new SocketTransport();
    private NetworkTransferEngine sender;
    private NetworkTransferEngine receiver;
    private Path source;
    private Peer peer;
    private byte[] data;
    /** When set, the sender's describe() waits for this. */
    private volatile CountDownLatch describeGate;
    /** When set, the sender's file reader waits for this after its first chunk. */
    private volatile CountDownLatch readGate;
    private volatile int pauseAtRead = 1;
    private volatile int closedChunkReaders;
    private final AtomicInteger openedChunkReaders = new AtomicInteger();
    private final AtomicInteger outstandingTransferWorkers = new AtomicInteger();
    private final Set<Socket> trackedSockets = ConcurrentHashMap.newKeySet();
    private volatile int receiverSoTimeoutMs;
    /** When set, polling never sees the sender, so only the last check before answering can. */
    private volatile boolean blindPolling;

    @BeforeEach
    void setUp() throws Exception {
        data = new byte[200_000];
        new Random(28).nextBytes(data);
        source = Files.write(dir.resolve("source.bin"), data);
        sender = engine(sendStore, new SocketTransport(), 5_000);
        receiver = engine(receiveStore, receiverTransport, 5_000);
        receiver.start();
        peer = Peer.manual("127.0.0.1", receiverTransport.boundPort(), "receiver");
    }

    @AfterEach
    void tearDown() {
        sender.stop();
        receiver.stop();
        pool.shutdownNow();
    }

    @Test
    void transfersFileEndToEnd() throws Exception {
        receiver.setIncomingRequestHandler((file, from) -> ApprovalDecision.accept(dir.resolve("in")));

        TransferSession session = sender.send(peer, source);

        await(session, sendStore);
        TransferSession received = receiveStore.find(session.transferId()).orElseThrow();
        await(received, receiveStore);
        assertEquals(TransferStatus.COMPLETED, session.status());
        assertEquals(TransferStatus.COMPLETED, received.status());
        assertEquals("SHA-256 verified", session.message().orElse(""));
        assertEquals("SHA-256 verified", received.message().orElse(""));
        assertArrayEquals(data, Files.readAllBytes(dir.resolve("in").resolve("source.bin")));
        String expected = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        assertEquals(expected, session.file().sha256());
        assertEquals(expected, received.file().sha256());
        assertEquals(expected, sendStore.find(session.transferId()).orElseThrow().snapshot().file().sha256());
    }

    @Test
    void rejectsRequestExceedingMaxFileSizeBeforeAnyBytesAreSent() throws Exception {
        receiver.stop();
        receiver = engine(receiveStore, receiverTransport, 5_000, data.length - 1L, path -> Long.MAX_VALUE);
        AtomicBoolean handlerCalled = new AtomicBoolean();
        Path target = dir.resolve("in");
        receiver.setIncomingRequestHandler((file, from) -> {
            handlerCalled.set(true);
            return ApprovalDecision.accept(target);
        });
        receiver.start();
        peer = Peer.manual("127.0.0.1", receiverTransport.boundPort(), "receiver");

        TransferSession sent = sender.send(peer, source);

        await(sent, sendStore);
        TransferSession received = receiveStore.find(sent.transferId()).orElseThrow();
        await(received, receiveStore);
        assertEquals(TransferStatus.REJECTED, sent.status());
        assertEquals("file too large", sent.message().orElseThrow());
        assertEquals(TransferStatus.REJECTED, received.status());
        assertEquals("file too large", received.message().orElseThrow());
        assertFalse(handlerCalled.get());
        assertEquals(0, openedChunkReaders.get());
        assertFalse(Files.exists(target));
        assertCancellationResourcesReleased();
    }

    @Test
    void allowsRequestAtExactMaxFileSizeLimit() throws Exception {
        receiver.stop();
        receiver = engine(receiveStore, receiverTransport, 5_000, data.length, path -> Long.MAX_VALUE);
        receiver.setIncomingRequestHandler((file, from) -> ApprovalDecision.accept(dir.resolve("in")));
        receiver.start();
        peer = Peer.manual("127.0.0.1", receiverTransport.boundPort(), "receiver");

        TransferSession sent = sender.send(peer, source);

        await(sent, sendStore);
        TransferSession received = receiveStore.find(sent.transferId()).orElseThrow();
        await(received, receiveStore);
        assertEquals(TransferStatus.COMPLETED, sent.status());
        assertEquals(TransferStatus.COMPLETED, received.status());
        assertArrayEquals(data, Files.readAllBytes(dir.resolve("in").resolve("source.bin")));
    }

    @Test
    void zeroMaxFileSizeMeansUnlimited() throws Exception {
        receiver.stop();
        receiver = engine(receiveStore, receiverTransport, 5_000, 0L, path -> Long.MAX_VALUE);
        receiver.setIncomingRequestHandler((file, from) -> ApprovalDecision.accept(dir.resolve("in")));
        receiver.start();
        peer = Peer.manual("127.0.0.1", receiverTransport.boundPort(), "receiver");

        TransferSession sent = sender.send(peer, source);

        await(sent, sendStore);
        TransferSession received = receiveStore.find(sent.transferId()).orElseThrow();
        await(received, receiveStore);
        assertEquals(TransferStatus.COMPLETED, sent.status());
        assertEquals(TransferStatus.COMPLETED, received.status());
        assertArrayEquals(data, Files.readAllBytes(dir.resolve("in").resolve("source.bin")));
    }

    @Test
    void rejectsRequestWhenUsableSpaceIsInsufficientBeforeAnyBytesAreSent() throws Exception {
        receiver.stop();
        AtomicReference<Path> checkedDirectory = new AtomicReference<>();
        receiver = engine(receiveStore, receiverTransport, 5_000, 0L, path -> {
            checkedDirectory.set(path);
            return data.length - 1L;
        });
        Path target = dir.resolve("in");
        receiver.setIncomingRequestHandler((file, from) -> ApprovalDecision.accept(target));
        receiver.start();
        peer = Peer.manual("127.0.0.1", receiverTransport.boundPort(), "receiver");

        TransferSession sent = sender.send(peer, source);

        await(sent, sendStore);
        TransferSession received = receiveStore.find(sent.transferId()).orElseThrow();
        await(received, receiveStore);
        assertEquals(TransferStatus.REJECTED, sent.status());
        assertEquals("not enough disk space", sent.message().orElseThrow());
        assertEquals(TransferStatus.REJECTED, received.status());
        assertEquals("not enough disk space", received.message().orElseThrow());
        assertEquals(target, checkedDirectory.get());
        assertEquals(0, openedChunkReaders.get());
        assertEmpty(target);
        assertCancellationResourcesReleased();
    }

    @Test
    void allowsRequestWhenUsableSpaceExactlyMatchesFileSize() throws Exception {
        receiver.stop();
        receiver = engine(receiveStore, receiverTransport, 5_000, 0L, path -> data.length);
        receiver.setIncomingRequestHandler((file, from) -> ApprovalDecision.accept(dir.resolve("in")));
        receiver.start();
        peer = Peer.manual("127.0.0.1", receiverTransport.boundPort(), "receiver");

        TransferSession sent = sender.send(peer, source);

        await(sent, sendStore);
        TransferSession received = receiveStore.find(sent.transferId()).orElseThrow();
        await(received, receiveStore);
        assertEquals(TransferStatus.COMPLETED, sent.status());
        assertEquals(TransferStatus.COMPLETED, received.status());
        assertArrayEquals(data, Files.readAllBytes(dir.resolve("in").resolve("source.bin")));
    }

    @Test
    void cancellingCompletedTransferIsANoOp() throws Exception {
        receiver.setIncomingRequestHandler((file, from) -> ApprovalDecision.accept(dir.resolve("in")));

        TransferSession sent = sender.send(peer, source);
        await(sent, sendStore);
        TransferSession received = receiveStore.all().get(0);
        await(received, receiveStore);
        assertEquals(TransferStatus.COMPLETED, sent.status());
        assertEquals(TransferStatus.COMPLETED, received.status());
        Path receivedFile = dir.resolve("in").resolve("source.bin");
        assertArrayEquals(data, Files.readAllBytes(receivedFile));

        sender.cancel(sent.transferId());
        receiver.cancel(received.transferId());

        assertEquals(TransferStatus.COMPLETED, sent.status());
        assertEquals(TransferStatus.COMPLETED, received.status());
        assertTrue(Files.exists(receivedFile));
        assertArrayEquals(data, Files.readAllBytes(receivedFile));
    }

    @Test
    void rejectionReachesTheSenderWithItsReason() throws Exception {
        receiver.setIncomingRequestHandler((file, from) -> ApprovalDecision.reject("No thanks"));

        TransferSession session = sender.send(peer, source);

        await(session, sendStore);
        assertEquals(TransferStatus.REJECTED, session.status());
        assertEquals("No thanks", session.message().orElseThrow());
    }

    @Test
    void unansweredRequestTimesOutAsRejected() throws Exception {
        receiver.stop();
        receiver = engine(receiveStore, receiverTransport, 200);
        receiver.setIncomingRequestHandler((file, from) -> {
            sleep(10_000);
            return ApprovalDecision.accept(dir);
        });
        receiver.start();
        peer = Peer.manual("127.0.0.1", receiverTransport.boundPort(), "receiver");

        TransferSession session = sender.send(peer, source);

        await(session, sendStore);
        assertEquals(TransferStatus.REJECTED, session.status());
    }

    @Test
    void cancelWhileAwaitingApprovalCancelsBothSides() throws Exception {
        CountDownLatch asked = new CountDownLatch(1);
        receiver.setIncomingRequestHandler((file, from) -> {
            asked.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return ApprovalDecision.accept(dir.resolve("in"));
        });
        TransferSession session = sender.send(peer, source);
        asked.await();

        sender.cancel(session.transferId());

        // The user never answers: the receiver has to notice the CANCEL by itself.
        TransferSession received = receiveStore.all().get(0);
        await(received, receiveStore);
        assertEquals(TransferStatus.CANCELLED, session.status());
        assertEquals(TransferStatus.CANCELLED, received.status());
    }

    @Test
    void unreachablePeerFails() throws Exception {
        receiver.stop();

        TransferSession session = sender.send(peer, source);

        await(session, sendStore);
        assertEquals(TransferStatus.FAILED, session.status());
        assertCancellationResourcesReleased();
    }

    @Test
    void sendReturnsBeforeTheFileIsHashed() throws Exception {
        receiver.setIncomingRequestHandler((file, from) -> ApprovalDecision.accept(dir.resolve("in")));
        describeGate = new CountDownLatch(1);
        AtomicReference<String> hashingMessage = new AtomicReference<>();
        CountDownLatch hashingStarted = new CountDownLatch(1);
        sendStore.addListener(changed -> {
            if (changed.status() == TransferStatus.CONNECTING) {
                hashingMessage.compareAndSet(null, changed.message().orElse(null));
                hashingStarted.countDown();
            }
        });

        TransferSession session = sender.send(peer, source);
        boolean finishedEarly;
        try {
            finishedEarly = session.status().isTerminal();
            assertTrue(hashingStarted.await(5, TimeUnit.SECONDS));
            assertEquals("Preparing/Hashing", hashingMessage.get());
            assertEquals(TransferStatus.CONNECTING, session.status());
        } finally {
            describeGate.countDown();
        }

        await(session, sendStore);
        assertFalse(finishedEarly);
        assertEquals(TransferStatus.COMPLETED, session.status());
        assertEquals("SHA-256 verified", session.message().orElse(""));
    }

    @Test
    void senderCancelDuringDownloadLeavesNoPartFile() throws Exception {
        TransferSession session = startAndPauseMidTransfer();

        sender.cancel(session.transferId());

        TransferSession received = receiveStore.all().get(0);
        await(received, receiveStore);
        assertEquals(TransferStatus.CANCELLED, session.status());
        assertEquals(TransferStatus.FAILED, received.status());
        assertEmpty(dir.resolve("in"));
        assertTrue(closedChunkReaders > 0, "Sender chunk reader was not closed");
        assertCancellationResourcesReleased();
    }

    @Test
    void senderCancelNearCompletionLeavesNoPartFile() throws Exception {
        pauseAtRead = 3;
        TransferSession session = startAndPauseMidTransfer();
        TransferSession received = receiveStore.all().get(0);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (received.progress().transferredBytes() < 3L * 64 * 1024
                && System.nanoTime() < deadline) {
            sleep(10);
        }
        assertTrue(received.progress().transferredBytes() >= 3L * 64 * 1024);
        sender.cancel(session.transferId());
        await(received, receiveStore);
        assertEquals(TransferStatus.CANCELLED, session.status());
        assertEquals(TransferStatus.FAILED, received.status());
        assertEmpty(dir.resolve("in"));
        assertTrue(closedChunkReaders > 0, "Sender chunk reader was not closed");
        assertCancellationResourcesReleased();
    }

    @Test
    void receiverCancelDuringDownloadLeavesNoPartFile() throws Exception {
        TransferSession session = startAndPauseMidTransfer();
        TransferSession received = receiveStore.all().get(0);

        receiver.cancel(received.transferId());
        assertEmpty(dir.resolve("in"));
        readGate.countDown();

        await(session, sendStore);
        assertEquals(TransferStatus.CANCELLED, received.status());
        assertEquals(TransferStatus.FAILED, session.status());
        assertCancellationResourcesReleased();
    }

    @Test
    void senderDisconnectWhileAwaitingApprovalFails() throws Exception {
        CountDownLatch asked = new CountDownLatch(1);
        receiver.setIncomingRequestHandler((file, from) -> {
            asked.countDown();
            sleep(10_000);
            return ApprovalDecision.accept(dir.resolve("in"));
        });
        Socket socket = new Socket(peer.address(), peer.tcpPort());
        new UploadDownloadLoopbackTest.SocketConnection(socket)
                .send(ProtocolMessage.request(new FileMetadata("gone", "a.bin", 10, "a".repeat(64))));
        asked.await();

        socket.close();

        TransferSession received = receiveStore.all().get(0);
        await(received, receiveStore);
        assertEquals(TransferStatus.FAILED, received.status());
    }

    @Test
    void slowApprovalSurvivesSocketReadTimeouts() throws Exception {
        receiverSoTimeoutMs = 100;
        receiver.setIncomingRequestHandler((file, from) -> {
            sleep(500);
            return ApprovalDecision.accept(dir.resolve("in"));
        });

        TransferSession session = sender.send(peer, source);

        await(session, sendStore);
        assertEquals(TransferStatus.COMPLETED, session.status());
        assertArrayEquals(data, Files.readAllBytes(dir.resolve("in").resolve("source.bin")));
    }

    @Test
    void transfersEmptyFile() throws Exception {
        receiver.setIncomingRequestHandler((file, from) -> ApprovalDecision.accept(dir.resolve("in")));
        Path empty = Files.createFile(dir.resolve("empty.bin"));

        TransferSession session = sender.send(peer, empty);

        await(session, sendStore);
        assertEquals(TransferStatus.COMPLETED, session.status());
        assertEquals(0, Files.size(dir.resolve("in").resolve("empty.bin")));
    }

    @Test
    void senderCancelOfEmptyFileWhileAwaitingApprovalCancels() throws Exception {
        CountDownLatch asked = new CountDownLatch(1);
        receiver.setIncomingRequestHandler((file, from) -> {
            asked.countDown();
            sleep(10_000);
            return ApprovalDecision.accept(dir.resolve("in"));
        });
        TransferSession session = sender.send(peer, Files.createFile(dir.resolve("empty.bin")));
        asked.await();

        sender.cancel(session.transferId());

        TransferSession received = receiveStore.all().get(0);
        await(received, receiveStore);
        assertEquals(TransferStatus.CANCELLED, received.status());
    }

    @Test
    void cancelForAnotherTransferIsAProtocolViolation() throws Exception {
        CountDownLatch asked = new CountDownLatch(1);
        receiver.setIncomingRequestHandler((file, from) -> {
            asked.countDown();
            sleep(10_000);
            return ApprovalDecision.accept(dir.resolve("in"));
        });
        try (Socket socket = new Socket(peer.address(), peer.tcpPort())) {
            PeerConnection raw = new UploadDownloadLoopbackTest.SocketConnection(socket);
            raw.send(ProtocolMessage.request(new FileMetadata("mine", "a.bin", 10, "a".repeat(64))));
            asked.await();

            raw.send(ProtocolMessage.cancel("someone-else", "nope"));

            TransferSession received = receiveStore.all().get(0);
            await(received, receiveStore);
            assertEquals(TransferStatus.FAILED, received.status());
        }
    }

    @Test
    void cancelArrivingAsTheUserAcceptsStillCancels() throws Exception {
        blindPolling = true;
        try (Socket socket = new Socket(peer.address(), peer.tcpPort())) {
            PeerConnection raw = new UploadDownloadLoopbackTest.SocketConnection(socket);
            receiver.setIncomingRequestHandler((file, from) -> {
                try {
                    raw.send(ProtocolMessage.cancel("late", "changed my mind"));
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
                return ApprovalDecision.accept(dir.resolve("in"));
            });

            raw.send(ProtocolMessage.request(new FileMetadata("late", "a.bin", 10, "a".repeat(64))));

            socket.setSoTimeout(5_000);
            assertEquals(-1, socket.getInputStream().read(), "no ACCEPT may be sent");
            assertEquals(TransferStatus.CANCELLED, receiveStore.all().get(0).status());
        }
    }

    @Test
    void truncatedMessageWhileAwaitingApprovalFails() throws Exception {
        CountDownLatch asked = new CountDownLatch(1);
        receiver.setIncomingRequestHandler((file, from) -> {
            asked.countDown();
            sleep(10_000);
            return ApprovalDecision.accept(dir.resolve("in"));
        });
        try (Socket socket = new Socket(peer.address(), peer.tcpPort())) {
            new UploadDownloadLoopbackTest.SocketConnection(socket)
                    .send(ProtocolMessage.request(new FileMetadata("cut", "a.bin", 10, "a".repeat(64))));
            asked.await();

            socket.getOutputStream().write(new byte[] {0, 6});
            socket.shutdownOutput();

            TransferSession received = receiveStore.all().get(0);
            await(received, receiveStore);
            assertEquals(TransferStatus.FAILED, received.status());
        }
    }

    private TransferSession startAndPauseMidTransfer() throws Exception {
        receiver.setIncomingRequestHandler((file, from) -> ApprovalDecision.accept(dir.resolve("in")));
        readGate = new CountDownLatch(1);
        TransferSession session = sender.send(peer, source);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while ((receiveStore.all().isEmpty() || receiveStore.all().get(0).progress().transferredBytes() == 0)
                && System.nanoTime() < deadline) {
            sleep(10);
        }
        assertTrue(receiveStore.all().get(0).progress().transferredBytes() > 0);
        return session;
    }

    private static void assertEmpty(Path directory) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        String[] left = directory.toFile().list();
        while (left.length > 0 && System.nanoTime() < deadline) {
            sleep(10);
            left = directory.toFile().list();
        }
        assertEquals(0, left.length);
    }

    private static void pass(CountDownLatch gate) throws IOException {
        try {
            if (gate != null) {
                gate.await();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new java.io.InterruptedIOException();
        }
    }

    private NetworkTransferEngine engine(InMemoryTransferStore store, TransferTransport transport, long timeoutMs) {
        AppConfig config = AppConfig.defaults();
        return engine(store, transport, timeoutMs, config.maxFileSizeBytes(), path -> Long.MAX_VALUE);
    }

    private NetworkTransferEngine engine(InMemoryTransferStore store, TransferTransport transport, long timeoutMs,
                                         long maxFileSizeBytes,
                                         NetworkTransferEngine.FreeSpaceSupplier freeSpaceSupplier) {
        AppConfig config = AppConfig.defaults();
        TaskRunner runner = new TaskRunner() {
            @Override public Future<?> submit(Runnable task) {
                outstandingTransferWorkers.incrementAndGet();
                try {
                    return pool.submit(() -> { try { task.run(); } finally { outstandingTransferWorkers.decrementAndGet(); } });
                } catch (RuntimeException e) {
                    outstandingTransferWorkers.decrementAndGet();
                    throw e;
                }
            }
            @Override public ScheduledFuture<?> scheduleAtFixedRate(Runnable task, long delay, long period) {
                throw new UnsupportedOperationException();
            }
            @Override public void shutdown() { pool.shutdownNow(); }
        };
        return new NetworkTransferEngine(config, runner, store, new TestFiles(), transport, timeoutMs,
                maxFileSizeBytes, freeSpaceSupplier);
    }

    private void assertCancellationResourcesReleased() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while ((outstandingTransferWorkers.get() != 0 || trackedSockets.stream().anyMatch(socket -> !socket.isClosed())) && System.nanoTime() < deadline) { sleep(10); }
        assertEquals(0, outstandingTransferWorkers.get(), "Transfer workers remain active");
        assertTrue(trackedSockets.stream().allMatch(Socket::isClosed), "Accepted sockets remain open");
    }

    private static void await(TransferSession session, InMemoryTransferStore store) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!session.status().isTerminal() && System.nanoTime() < deadline) {
            sleep(10);
        }
        assertTrue(session.status().isTerminal(), "Transfer did not reach a terminal state before timeout");
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Same behaviour as the shared test file service, plus describe(). */
    private final class TestFiles implements FileService {
        private final FileService shared = new UploadDownloadLoopbackTest.LocalFiles();

        @Override public FileMetadata describe(Path file, String id) throws IOException {
            pass(describeGate);
            try {
                byte[] bytes = Files.readAllBytes(file);
                String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
                return new FileMetadata(id, file.getFileName().toString(), bytes.length, hash);
            } catch (java.security.NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override public ChunkReader openChunkReader(Path file, int size) throws IOException {
            openedChunkReaders.incrementAndGet();
            ChunkReader reader = shared.openChunkReader(file, size);
            return new ChunkReader() {
                private int reads;

                @Override public int read(byte[] destination) throws IOException {
                    if (reads++ == pauseAtRead) {
                        pass(readGate);
                    }
                    return reader.read(destination);
                }

                @Override public void close() throws IOException {
                    try {
                        reader.close();
                    } finally {
                        closedChunkReaders++;
                    }
                }
            };
        }

        @Override public Path partFileFor(Path dir, String name) throws IOException {
            return shared.partFileFor(dir, name);
        }

        @Override public Path finalizeDownload(Path part, Path dir, String name) throws IOException {
            return shared.finalizeDownload(part, dir, name);
        }

        @Override public void confirmFinalizedDownload(Path file) throws IOException {
            shared.confirmFinalizedDownload(file);
        }

        @Override public void rollbackFinalizedDownload(Path file) throws IOException {
            shared.rollbackFinalizedDownload(file);
        }

        @Override public void deletePartFile(Path part) {
            shared.deletePartFile(part);
        }
    }

    /** Test-only transport; transfer must not depend on the network module. */
    private final class SocketTransport implements TransferTransport {
        private volatile ServerSocket server;

        @Override public void start(Consumer<PeerConnection> handler) throws IOException {
            ServerSocket opened = new ServerSocket(0, 10, InetAddress.getLoopbackAddress());
            server = opened;
            pool.submit(() -> {
                while (!opened.isClosed()) {
                    try {
                        Socket socket = opened.accept();
                        socket.setSoTimeout(receiverSoTimeoutMs);
                        trackedSockets.add(socket);
                        pool.submit(() -> handler.accept(new UploadDownloadLoopbackTest.SocketConnection(socket) {
                            @Override public boolean awaitIncoming(int timeoutMs) throws IOException {
                                return !(blindPolling && timeoutMs > 1) && super.awaitIncoming(timeoutMs);
                            }
                        }));
                    } catch (IOException e) {
                        return;
                    }
                }
            });
        }

        @Override public void stop() {
            try {
                if (server != null) {
                    server.close();
                }
            } catch (IOException ignored) {
                // test teardown
            }
        }

        @Override public PeerConnection connect(InetAddress address, int port, int timeoutMs) throws IOException {
            Socket socket = new Socket(address, port);
            trackedSockets.add(socket);
            return new UploadDownloadLoopbackTest.SocketConnection(socket);
        }

        @Override public int boundPort() { return server.getLocalPort(); }
    }
}
