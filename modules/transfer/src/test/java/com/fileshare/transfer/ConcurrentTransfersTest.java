package com.fileshare.transfer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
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
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** Several simultaneous transfers between engines in one JVM, over real loopback sockets. */
@Timeout(30)
class ConcurrentTransfersTest {

    private static final int[] SIZES = {0, 1_000, 70_000, 300_000, 1_000_000};

    @TempDir
    Path dir;

    private final List<ExecutorService> pools = new ArrayList<>();
    private final List<NetworkTransferEngine> engines = new ArrayList<>();
    /** While closed, files whose name starts with "slow" pause after their first chunk. */
    private final CountDownLatch gate = new CountDownLatch(1);

    /** While true, files whose name starts with "paced" are read slowly, so they stay active. */
    private volatile boolean paced = true;

    @AfterEach
    void tearDown() {
        gate.countDown();
        engines.forEach(NetworkTransferEngine::stop);
        pools.forEach(ExecutorService::shutdownNow);
    }

    @Test
    void simultaneousTransfersToTwoPeersArriveIntact() throws Exception {
        Node sender = node(cached());
        Node first = node(cached());
        Node second = node(cached());
        List<Path> sources = new ArrayList<>();
        List<TransferSession> sessions = new ArrayList<>();

        for (int i = 0; i < SIZES.length; i++) {
            Path source = source("file" + i + ".bin", SIZES[i], i);
            sources.add(source);
            sessions.add(sender.engine.send((i % 2 == 0 ? first : second).peer(), source));
        }

        sessions.forEach(ConcurrentTransfersTest::awaitEnd);
        for (int i = 0; i < SIZES.length; i++) {
            TransferSession session = sessions.get(i);
            Node receiver = i % 2 == 0 ? first : second;
            assertEquals(TransferStatus.COMPLETED, session.status());
            assertArrayEquals(Files.readAllBytes(sources.get(i)),
                    Files.readAllBytes(receiver.inbox.resolve("file" + i + ".bin")));
            assertEquals(sha256(sources.get(i)), session.file().sha256());
            assertEquals(SIZES[i], session.progress().transferredBytes());
            assertEquals(SIZES[i], session.progress().totalBytes());
        }
    }

    @Test
    void progressOfAStalledTransferIsNotAffectedByOthers() throws Exception {
        Node sender = node(cached());
        Node receiver = node(cached());
        TransferSession slow = sender.engine.send(receiver.peer(), source("slow.bin", 300_000, 1));
        await(() -> slow.progress().transferredBytes() > 0);
        long before = slow.progress().transferredBytes();

        TransferSession fast = sender.engine.send(receiver.peer(), source("fast.bin", 1_000_000, 2));
        awaitEnd(fast);

        assertEquals(TransferStatus.COMPLETED, fast.status());
        assertEquals(TransferStatus.RUNNING, slow.status());
        assertEquals(before, slow.progress().transferredBytes());
        assertEquals(300_000, slow.progress().totalBytes());
        assertEquals(0, fast.progress().etaSeconds());
        gate.countDown();
        awaitEnd(slow);
        assertEquals(TransferStatus.COMPLETED, slow.status());
    }

    @Test
    void speedAndEtaArePerSessionWhileBothTransfersAreActive() throws Exception {
        Node sender = node(cached());
        Node receiver = node(cached());
        TransferSession stalled = sender.engine.send(receiver.peer(), source("slow.bin", 300_000, 1));
        TransferSession moving = sender.engine.send(receiver.peer(), source("paced.bin", 10_000_000, 2));

        // The speed window is five seconds, so the stalled transfer drops to zero while the other keeps moving.
        await(() -> stalled.progress().transferredBytes() > 0
                && stalled.progress().bytesPerSecond() == 0
                && moving.progress().bytesPerSecond() > 0);

        assertEquals(TransferStatus.RUNNING, stalled.status());
        assertEquals(TransferStatus.RUNNING, moving.status());
        assertEquals(-1, stalled.progress().etaSeconds());
        assertTrue(moving.progress().etaSeconds() > 0);

        paced = false;
        gate.countDown();
        awaitEnd(stalled);
        awaitEnd(moving);
        assertEquals(TransferStatus.COMPLETED, stalled.status());
        assertEquals(TransferStatus.COMPLETED, moving.status());
    }

    @Test
    void transferBeyondAFullPoolAndQueueFailsWithoutAffectingOthers() throws Exception {
        // Same shape as TaskExecutor: fixed pool, bounded queue, AbortPolicy.
        Node sender = node(new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(1), new ThreadPoolExecutor.AbortPolicy()));
        Node receiver = node(cached());
        List<TransferSession> sessions = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            sessions.add(sender.engine.send(receiver.peer(), source("slow" + i + ".bin", 200_000, i)));
        }
        TransferSession excess = sessions.get(3);

        assertEquals(TransferStatus.FAILED, excess.status());
        assertTrue(excess.message().orElseThrow().startsWith("Could not start transfer"));
        await(() -> count(sessions, TransferStatus.RUNNING) == 2);
        assertEquals(1, count(sessions, TransferStatus.PENDING));
        gate.countDown();

        sessions.forEach(ConcurrentTransfersTest::awaitEnd);
        assertEquals(3, count(sessions, TransferStatus.COMPLETED));
        assertEquals(TransferStatus.FAILED, excess.status());
    }

    @Test
    void extraTransfersStayPendingUntilAWorkerFrees() throws Exception {
        Node sender = node(Executors.newFixedThreadPool(2));
        Node receiver = node(cached());
        List<TransferSession> sessions = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            sessions.add(sender.engine.send(receiver.peer(), source("slow" + i + ".bin", 200_000, i)));
        }

        await(() -> count(sessions, TransferStatus.RUNNING) == 2);
        assertEquals(3, count(sessions, TransferStatus.PENDING));
        gate.countDown();

        sessions.forEach(ConcurrentTransfersTest::awaitEnd);
        assertEquals(5, count(sessions, TransferStatus.COMPLETED));
    }

    @Test
    void failedRejectedAndCancelledTransfersDoNotAffectOthers() throws Exception {
        Node sender = node(cached());
        Node receiver = node(cached());
        receiver.engine.setIncomingRequestHandler((file, from) -> file.fileName().startsWith("no")
                ? ApprovalDecision.reject("No thanks")
                : ApprovalDecision.accept(receiver.inbox));
        Node gone = node(cached());
        Peer unreachable = gone.peer();
        gone.engine.stop();

        TransferSession cancelled = sender.engine.send(receiver.peer(), source("slow.bin", 300_000, 1));
        await(() -> cancelled.progress().transferredBytes() > 0);
        TransferSession failed = sender.engine.send(unreachable, source("lost.bin", 1_000, 2));
        TransferSession rejected = sender.engine.send(receiver.peer(), source("no.bin", 1_000, 3));
        TransferSession good = sender.engine.send(receiver.peer(), source("good.bin", 500_000, 4));
        sender.engine.cancel(cancelled.transferId());
        gate.countDown();

        List.of(cancelled, failed, rejected, good).forEach(ConcurrentTransfersTest::awaitEnd);
        assertEquals(TransferStatus.CANCELLED, cancelled.status());
        assertEquals(TransferStatus.FAILED, failed.status());
        assertEquals(TransferStatus.REJECTED, rejected.status());
        assertEquals(TransferStatus.COMPLETED, good.status());
        assertArrayEquals(Files.readAllBytes(dir.resolve("good.bin")),
                Files.readAllBytes(receiver.inbox.resolve("good.bin")));
    }

    private Path source(String name, int size, long seed) throws IOException {
        byte[] data = new byte[size];
        new Random(seed).nextBytes(data);
        return Files.write(dir.resolve(name), data);
    }

    private ExecutorService cached() {
        return Executors.newCachedThreadPool();
    }

    private Node node(ExecutorService workers) throws IOException {
        ExecutorService network = cached();
        pools.add(workers);
        pools.add(network);
        TaskRunner runner = new TaskRunner() {
            @Override public Future<?> submit(Runnable task) { return workers.submit(task); }
            @Override public ScheduledFuture<?> scheduleAtFixedRate(Runnable task, long delay, long period) {
                throw new UnsupportedOperationException();
            }
            @Override public void shutdown() { workers.shutdownNow(); }
        };
        SocketTransport transport = new SocketTransport(network);
        NetworkTransferEngine engine = new NetworkTransferEngine(
                AppConfig.defaults(), runner, new InMemoryTransferStore(), new TestFiles(), transport, 5_000);
        engines.add(engine);
        Path inbox = dir.resolve("in" + engines.size());
        engine.setIncomingRequestHandler((file, from) -> ApprovalDecision.accept(inbox));
        engine.start();
        return new Node(engine, transport, inbox);
    }

    private record Node(NetworkTransferEngine engine, SocketTransport transport, Path inbox) {
        Peer peer() {
            return Peer.manual("127.0.0.1", transport.boundPort(), "node");
        }
    }

    private static long count(List<TransferSession> sessions, TransferStatus status) {
        return sessions.stream().filter(s -> s.status() == status).count();
    }

    private static void awaitEnd(TransferSession session) {
        await(() -> session.status().isTerminal());
    }

    private static void await(BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
        assertTrue(condition.getAsBoolean(), "Condition not met before timeout");
    }

    private static String sha256(Path file) throws IOException {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private final class TestFiles implements FileService {
        private final FileService shared = new UploadDownloadLoopbackTest.LocalFiles();

        @Override public FileMetadata describe(Path file, String id) throws IOException {
            return new FileMetadata(id, file.getFileName().toString(), Files.size(file), sha256(file));
        }

        @Override public ChunkReader openChunkReader(Path file, int size) throws IOException {
            ChunkReader reader = shared.openChunkReader(file, size);
            boolean slow = file.getFileName().toString().startsWith("slow");
            boolean slowly = file.getFileName().toString().startsWith("paced");
            return new ChunkReader() {
                private int reads;

                @Override public int read(byte[] destination) throws IOException {
                    try {
                        if (slow && reads++ == 1) {
                            gate.await();
                        }
                        if (slowly && paced) {
                            Thread.sleep(100);
                        }
                    } catch (InterruptedException e) {
                        throw new InterruptedIOException();
                    }
                    return reader.read(destination);
                }

                @Override public void close() throws IOException { reader.close(); }
            };
        }

        @Override public Path partFileFor(Path target, String name) throws IOException {
            return shared.partFileFor(target, name);
        }

        @Override public Path finalizeDownload(Path part, Path target, String name) throws IOException {
            return shared.finalizeDownload(part, target, name);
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
    private static final class SocketTransport implements TransferTransport {
        private final ExecutorService threads;
        private ServerSocket server;

        private SocketTransport(ExecutorService threads) {
            this.threads = threads;
        }

        @Override public void start(Consumer<PeerConnection> handler) throws IOException {
            ServerSocket opened = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            server = opened;
            threads.submit(() -> {
                while (!opened.isClosed()) {
                    try {
                        Socket socket = opened.accept();
                        threads.submit(() -> handler.accept(new UploadDownloadLoopbackTest.SocketConnection(socket)));
                    } catch (IOException e) {
                        return;
                    }
                }
            });
        }

        @Override public void stop() {
            try {
                server.close();
            } catch (IOException ignored) {
                // test teardown
            }
        }

        @Override public PeerConnection connect(InetAddress address, int port, int timeoutMs) throws IOException {
            return new UploadDownloadLoopbackTest.SocketConnection(new Socket(address, port));
        }

        @Override public int boundPort() { return server.getLocalPort(); }
    }
}
