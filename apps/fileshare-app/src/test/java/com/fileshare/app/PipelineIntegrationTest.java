package com.fileshare.app;

import static org.junit.jupiter.api.Assertions.*;

import com.fileshare.contracts.config.AppConfig;
import com.fileshare.contracts.model.Peer;
import com.fileshare.contracts.model.PeerStatus;
import com.fileshare.contracts.model.TransferSession;
import com.fileshare.contracts.model.TransferStatus;
import com.fileshare.contracts.port.ApprovalDecision;
import com.fileshare.discovery.UdpDiscoveryService;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(25)
class PipelineIntegrationTest {

    @TempDir
    Path tempDir;

    private final InetAddress loopback = InetAddress.getLoopbackAddress();
    private final InetAddress senderAddress = loopbackAddress(1);
    private final InetAddress receiverAddress = loopbackAddress(2);

    private static InetAddress loopbackAddress(int lastOctet) {
        try {
            return InetAddress.getByAddress(new byte[] {127, 0, 0, (byte) lastOctet});
        } catch (java.net.UnknownHostException e) {
            throw new AssertionError(e);
        }
    }
    @Test
    void discoversPeerAndTransfersFileEndToEnd() throws Exception {
        Path source = Files.write(tempDir.resolve("source.bin"), data(128_000));

        try (Apps apps = startApps()) {
            apps.receiver.engine().setIncomingRequestHandler(
                    (file, from) -> ApprovalDecision.accept(apps.receiver.config().downloadDir()));

            Peer peer = awaitPeer(apps.sender, apps.receiver.config().deviceId());
            TransferSession sent = apps.sender.engine().send(peer, source);

            await(() -> sent.status().isTerminal(), "sender transfer completion");

            assertEquals(TransferStatus.COMPLETED, sent.status());
            assertArrayEquals(Files.readAllBytes(source),
                    Files.readAllBytes(apps.receiver.config().downloadDir().resolve("source.bin")));
        }
    }

    @Test
    void rejectsIncomingTransfer() throws Exception {
        Path source = Files.write(tempDir.resolve("reject.bin"), data(32_000));

        try (Apps apps = startApps()) {
            apps.receiver.engine().setIncomingRequestHandler(
                    (file, from) -> ApprovalDecision.reject("Integration test rejection"));

            Peer peer = awaitPeer(apps.sender, apps.receiver.config().deviceId());
            TransferSession sent = apps.sender.engine().send(peer, source);

            await(() -> sent.status().isTerminal(), "rejected transfer");

            assertEquals(TransferStatus.REJECTED, sent.status());
            assertEquals("Integration test rejection", sent.message().orElseThrow());
        }
    }

    @Test
    void cancellationReachesReceiver() throws Exception {
        Path source = Files.write(tempDir.resolve("cancel.bin"), data(64 * 1024 * 1024));
        CountDownLatch requestReceived = new CountDownLatch(1);
        CountDownLatch releaseHandler = new CountDownLatch(1);

        try (Apps apps = startApps()) {
            apps.receiver.engine().setIncomingRequestHandler((file, from) -> {
                requestReceived.countDown();
                try {
                    if (!releaseHandler.await(5, TimeUnit.SECONDS)) {
                        return ApprovalDecision.reject("Test approval timed out");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return ApprovalDecision.reject("Test approval interrupted");
                }
                return ApprovalDecision.accept(apps.receiver.config().downloadDir());
            });

            try {
                Peer peer = awaitPeer(apps.sender, apps.receiver.config().deviceId());
                TransferSession sent = apps.sender.engine().send(peer, source);

                assertTrue(requestReceived.await(5, TimeUnit.SECONDS),
                        "Receiver did not receive the incoming request");
                releaseHandler.countDown();

                Path downloadDir = apps.receiver.config().downloadDir();
                await(() -> apps.receiver.transfers().all().stream()
                                .anyMatch(session -> session.direction()
                                        == com.fileshare.contracts.model.TransferDirection.DOWNLOAD
                                        && session.transferId().equals(sent.transferId())
                                        && session.status() == TransferStatus.RUNNING)
                                && Files.exists(downloadDir)
                                && hasNonEmptyPartFile(downloadDir),
                        "receiver writing a partial download");

                apps.sender.engine().cancel(sent.transferId());

                await(() -> sent.status() == TransferStatus.CANCELLED,
                        "sender cancellation");
                await(() -> apps.receiver.transfers().find(sent.transferId())
                                .map(session -> session.status() == TransferStatus.FAILED)
                                .orElse(false),
                        "receiver detects cancelled connection as FAILED");

                assertEquals(TransferStatus.CANCELLED, sent.status());
                assertEquals(TransferStatus.FAILED,
                        apps.receiver.transfers().find(sent.transferId()).orElseThrow().status());

                await(() -> hasNoIncompleteDownloadFiles(downloadDir),
                        "receiver incomplete-file cleanup");
                assertFalse(Files.exists(downloadDir.resolve("cancel.bin")),
                        "Cancelled download must not be published");
            } finally {
                releaseHandler.countDown();
            }
        }
    }

    private static boolean hasNonEmptyPartFile(Path directory) {
        try (var files = Files.list(directory)) {
            return files.anyMatch(path -> path.getFileName().toString().endsWith(".part")
                    && Files.isRegularFile(path)
                    && fileHasContent(path));
        } catch (java.io.IOException e) {
            return false;
        }
    }

    private static boolean hasNoIncompleteDownloadFiles(Path directory) {
        try (var files = Files.list(directory)) {
            return files.noneMatch(path ->
                    path.getFileName().toString().endsWith(".part")
                            || path.getFileName().toString().startsWith(".fileshare-owner-"));
        } catch (java.io.IOException e) {
            return false;
        }
    }

    private static boolean fileHasContent(Path path) {
        try {
            return Files.size(path) > 0;
        } catch (java.io.IOException e) {
            return false;
        }
    }

    @Test
    void failsWhenFileChangesAfterTransferOffer() throws Exception {
        Path source = Files.write(tempDir.resolve("corrupt.bin"), data(64_000));
        try (Apps apps = startApps()) {
            apps.receiver.engine().setIncomingRequestHandler((file, from) -> {
                try {
                    byte[] changed = Files.readAllBytes(source);
                    changed[0] ^= 1;
                    Files.write(source, changed);
                } catch (java.io.IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
                return ApprovalDecision.accept(apps.receiver.config().downloadDir());
            });
            Peer peer = awaitPeer(apps.sender, apps.receiver.config().deviceId());
            TransferSession sent = apps.sender.engine().send(peer, source);
            await(() -> sent.status().isTerminal(), "corrupted transfer failure");
            assertEquals(TransferStatus.FAILED, sent.status());
            assertFalse(Files.exists(apps.receiver.config().downloadDir().resolve("corrupt.bin")));
        }
    }
    @Test
    void completesTwoConcurrentTransfers() throws Exception {
        Path first = Files.write(tempDir.resolve("first.bin"), data(96_000));
        Path second = Files.write(tempDir.resolve("second.bin"), data(112_000));

        try (Apps apps = startApps()) {
            apps.receiver.engine().setIncomingRequestHandler(
                    (file, from) -> ApprovalDecision.accept(apps.receiver.config().downloadDir()));

            Peer peer = awaitPeer(apps.sender, apps.receiver.config().deviceId());
            TransferSession firstSession = apps.sender.engine().send(peer, first);
            TransferSession secondSession = apps.sender.engine().send(peer, second);

            await(() -> firstSession.status().isTerminal()
                    && secondSession.status().isTerminal(), "concurrent transfers");

            assertEquals(TransferStatus.COMPLETED, firstSession.status());
            assertEquals(TransferStatus.COMPLETED, secondSession.status());
            assertArrayEquals(Files.readAllBytes(first),
                    Files.readAllBytes(apps.receiver.config().downloadDir().resolve("first.bin")));
            assertArrayEquals(Files.readAllBytes(second),
                    Files.readAllBytes(apps.receiver.config().downloadDir().resolve("second.bin")));
        }
    }

    private Apps startApps() throws Exception {
        int discoveryUdp = udpPort();
        int senderTcp = tcpPort();
        int receiverTcp = tcpPort();
        while (senderTcp == receiverTcp) {
            receiverTcp = tcpPort();
        }

        InetAddress senderAddress = loopbackAddress(1);
        InetAddress receiverAddress = loopbackAddress(2);

        AppContext sender = createApp("sender", discoveryUdp, senderTcp,
                tempDir.resolve("sender-downloads"), senderAddress, receiverAddress);
        AppContext receiver = createApp("receiver", discoveryUdp, receiverTcp,
                tempDir.resolve("receiver-downloads"), receiverAddress, senderAddress);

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
            InetAddress bindAddress, InetAddress targetAddress) {
        AppConfig config = new AppConfig(
                id + "-" + UUID.randomUUID(),
                id,
                udp,
                tcp,
                50,
                3_000,
                16 * 1024,
                downloads,
                0);

        Properties options = new Properties();
        options.setProperty("backend.discovery", "udp");
        options.setProperty("backend.transport", "tcp");
        options.setProperty("backend.files", "local");
        options.setProperty("backend.engine", "network");

        return PipelineFactory.create(config, options, backend ->
                new UdpDiscoveryService(
                        backend.config(),
                        backend.peers(),
                        backend.executor(),
                        bindAddress,
                        List.of(targetAddress)));
    }

    private Peer awaitPeer(AppContext app, String id) throws InterruptedException {
        await(() -> app.peers().find(id)
                .map(peer -> peer.status() == PeerStatus.ONLINE)
                .orElse(false), "peer discovery: " + id);
        return app.peers().find(id).orElseThrow();
    }

    private static void await(BooleanSupplier condition, String description)
            throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(condition.getAsBoolean(), "Timed out waiting for " + description);
    }

    private int udpPort() throws Exception {
        try (DatagramSocket socket = new DatagramSocket(0, loopback)) {
            return socket.getLocalPort();
        }
    }

    private int tcpPort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0, 50, loopback)) {
            return socket.getLocalPort();
        }
    }

    private static byte[] data(int size) {
        byte[] bytes = new byte[size];
        new java.util.Random(42).nextBytes(bytes);
        return bytes;
    }

    private record Apps(AppContext sender, AppContext receiver) implements AutoCloseable {
        @Override
        public void close() {
            sender.close();
            receiver.close();
        }
    }
}
