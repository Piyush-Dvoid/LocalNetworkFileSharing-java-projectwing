package com.fileshare.app;

import static org.junit.jupiter.api.Assertions.*;

import com.fileshare.concurrency.TaskExecutor;
import com.fileshare.contracts.config.AppConfig;
import com.fileshare.contracts.model.Peer;
import com.fileshare.contracts.model.PeerStatus;
import com.fileshare.contracts.model.TransferSession;
import com.fileshare.contracts.model.TransferStatus;
import com.fileshare.contracts.port.ApprovalDecision;
import com.fileshare.file.LocalFileService;
import com.fileshare.network.TcpTransport;
import com.fileshare.transfer.InMemoryTransferStore;
import com.fileshare.transfer.NetworkTransferEngine;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** Issue #109: the real executor, TCP transport and transfer engine together. */
@Timeout(30)
class ApprovalPoolIntegrationTest {

    private static final long APPROVAL_TIMEOUT_MS = 3_000;

    @TempDir
    Path tempDir;

    @Test
    void promptRunsWhenAcceptLoopAndHandlerFillThePool() throws Exception {
        assertTransferCompletes(new TaskExecutor(2, 10), 0);
    }

    @Test
    void promptRunsWhileOtherWorkersAreBusy() throws Exception {
        assertTransferCompletes(new TaskExecutor(4, 10), 2);
    }

    @Test
    void requestBeyondApprovalCapacityIsRejectedAsBusy() throws Exception {
        CountDownLatch prompted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (Node receiver = new Node(new TaskExecutor(8, 10, 1, 1));
                Node sender = new Node(new TaskExecutor())) {
            receiver.engine.setIncomingRequestHandler((file, from) -> {
                prompted.countDown();
                awaitQuietly(release);
                return ApprovalDecision.reject("test over");
            });
            TransferSession first = send(sender, receiver, "first.bin");
            assertTrue(prompted.await(5, TimeUnit.SECONDS));
            TransferSession second = send(sender, receiver, "second.bin");
            TransferSession third = send(sender, receiver, "third.bin");

            // One of the two waits in the queue and the other finds it full.
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!second.status().isTerminal() && !third.status().isTerminal() && System.nanoTime() < end) {
                Thread.sleep(10);
            }
            TransferSession overflow = second.status().isTerminal() ? second : third;

            assertEquals(TransferStatus.REJECTED, overflow.status());
            assertEquals("Receiver is busy", overflow.message().orElseThrow());
        } finally {
            release.countDown();
        }
    }

    private void assertTransferCompletes(TaskExecutor receiverPool, int busyWorkers) throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        try (Node receiver = new Node(receiverPool); Node sender = new Node(new TaskExecutor())) {
            for (int i = 0; i < busyWorkers; i++) {
                receiverPool.submit(() -> awaitQuietly(release));
            }
            receiver.engine.setIncomingRequestHandler(
                    (file, from) -> ApprovalDecision.accept(tempDir.resolve("downloads")));

            TransferSession sent = send(sender, receiver, "a.bin");
            awaitTerminal(sent);

            assertEquals(TransferStatus.COMPLETED, sent.status(), sent.message().orElse(""));
        } finally {
            release.countDown();
        }
    }

    private TransferSession send(Node sender, Node receiver, String name) throws Exception {
        Path source = Files.write(tempDir.resolve(name), new byte[1024]);
        Peer peer = new Peer("receiver", "receiver", InetAddress.getLoopbackAddress(),
                receiver.transport.boundPort(), Instant.now(), PeerStatus.ONLINE);
        return sender.engine.send(peer, source);
    }

    private static void awaitTerminal(TransferSession session) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!session.status().isTerminal() && System.nanoTime() < end) {
            Thread.sleep(10);
        }
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private final class Node implements AutoCloseable {
        private final TaskExecutor executor;
        private final TcpTransport transport;
        private final NetworkTransferEngine engine;

        private Node(TaskExecutor executor) throws Exception {
            AppConfig d = AppConfig.defaults();
            AppConfig config = new AppConfig(d.deviceId(), d.deviceName(), d.discoveryPort(), freePort(),
                    d.discoveryIntervalMs(), d.peerTimeoutMs(), d.bufferSizeBytes(),
                    tempDir.resolve("downloads"), d.maxFileSizeBytes());
            this.executor = executor;
            this.transport = new TcpTransport(config, executor);
            this.engine = new NetworkTransferEngine(config, executor, new InMemoryTransferStore(),
                    new LocalFileService(config), transport, APPROVAL_TIMEOUT_MS);
            engine.start();
        }

        @Override
        public void close() {
            engine.stop();
            executor.shutdown();
        }
    }
}
