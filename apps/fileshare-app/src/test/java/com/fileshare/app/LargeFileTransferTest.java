package com.fileshare.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fileshare.contracts.config.AppConfig;
import com.fileshare.contracts.model.Peer;
import com.fileshare.contracts.model.PeerStatus;
import com.fileshare.contracts.model.TransferSession;
import com.fileshare.contracts.model.TransferStatus;
import com.fileshare.contracts.port.ApprovalDecision;
import com.fileshare.discovery.UdpDiscoveryService;
import java.io.IOException;
import java.io.OutputStream;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Properties;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

/**
 * Opt-in: transfers 2 GiB end-to-end through the real app pipeline with a bounded heap.
 * Needs ~4.2 GiB free disk for source + received copy.
 *
 * <pre>
 * mvn -B -pl apps/fileshare-app -am test -Dtest=LargeFileTransferTest \
 *     -Dsurefire.failIfNoSpecifiedTests=false -DlargeTransfer=true -DargLine=-Xmx64m
 * </pre>
 */
@EnabledIfSystemProperty(named = "largeTransfer", matches = "true")
class LargeFileTransferTest {

    private static final long SIZE = 2L * 1024 * 1024 * 1024;
    private static final int CHUNK_SIZE = AppConfig.DEFAULT_BUFFER_SIZE;
    private static final String VERIFIED = "SHA-256 verified";

    @TempDir
    Path tempDir;

    @Test
    @Timeout(value = 15, unit = TimeUnit.MINUTES)
    void transfersTwoGibibytesEndToEndWithBoundedHeap() throws Exception {
        Runtime runtime = Runtime.getRuntime();
        long maxHeap = runtime.maxMemory();
        assertTrue(maxHeap <= 96L << 20, "Run with -DargLine=-Xmx64m; max heap was " + maxHeap);

        long usableSpace = Files.getFileStore(tempDir).getUsableSpace();
        long requiredSpace = SIZE * 2 + (128L << 20);
        assertTrue(usableSpace >= requiredSpace,
                "Need at least " + (requiredSpace >> 20) + " MiB free; found " + (usableSpace >> 20) + " MiB");

        Path source = tempDir.resolve("two-gib.bin");
        String expectedHash = writeAndHash(source);

        AtomicBoolean sampling = new AtomicBoolean(true);
        AtomicLong peakUsedHeap = new AtomicLong();
        Thread sampler = new Thread(() -> {
            while (sampling.get()) {
                long used = runtime.totalMemory() - runtime.freeMemory();
                peakUsedHeap.accumulateAndGet(used, Math::max);
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }, "heap-sampler");
        sampler.setDaemon(true);
        sampler.start();

        long startedNanos;
        long elapsedNanos;
        TransferSession sent;
        TransferSession received;
        Path receivedFile;

        try (AppContext receiver = createApp("receiver", 0, 0,
                tempDir.resolve("receiver-downloads"), loopbackAddress(2), loopbackAddress(1));
                AppContext sender = createApp("sender", receiver.config().discoveryPort(), 0,
                        tempDir.resolve("sender-downloads"), loopbackAddress(1), loopbackAddress(2))) {
            Path downloadDir = receiver.config().downloadDir();
            receiver.engine().setIncomingRequestHandler((file, from) -> ApprovalDecision.accept(downloadDir));
            receiver.start();
            sender.start();

            Peer peer = awaitPeer(sender, receiver.config().deviceId());
            startedNanos = System.nanoTime();
            sent = sender.engine().send(peer, source);

            await(() -> sent.status().isTerminal(), Duration.ofMinutes(12), "2 GiB sender completion");
            received = receiver.transfers().find(sent.transferId()).orElseThrow();
            await(() -> received.status().isTerminal(), Duration.ofMinutes(12), "2 GiB receiver completion");
            elapsedNanos = System.nanoTime() - startedNanos;
            receivedFile = downloadDir.resolve("two-gib.bin");

            sampling.set(false);
            sampler.join(2_000);

            assertEquals(TransferStatus.COMPLETED, sent.status());
            assertEquals(TransferStatus.COMPLETED, received.status());
            assertEquals(VERIFIED, sent.message().orElse(""));
            assertEquals(VERIFIED, received.message().orElse(""));
            assertEquals(expectedHash, sent.file().sha256());
            assertEquals(expectedHash, received.file().sha256());
            assertEquals(SIZE, received.progress().transferredBytes());
            assertEquals(-1L, Files.mismatch(source, receivedFile));
            assertTrue(hasNoIncompleteDownloadFiles(downloadDir));
        } finally {
            sampling.set(false);
        }

        double seconds = elapsedNanos / 1_000_000_000.0;
        double mibPerSec = (SIZE / (1024.0 * 1024.0)) / seconds;
        System.out.printf(
                "LargeFileTransferTest: size=%d bytes (2 GiB), elapsed=%.2f s, throughput=%.1f MiB/s, "
                        + "maxHeap=%.1f MiB, peakSampledUsedHeap=%.1f MiB%n",
                SIZE, seconds, mibPerSec, maxHeap / (1024.0 * 1024.0), peakUsedHeap.get() / (1024.0 * 1024.0));
    }

    private AppContext createApp(String id, int discoveryUdp, int preferredTcp, Path downloads,
            InetAddress bindAddress, InetAddress targetAddress) throws IOException {
        int udp = discoveryUdp == 0 ? freeUdpPort() : discoveryUdp;
        int tcp = preferredTcp == 0 ? freeTcpPort() : preferredTcp;
        AppConfig config = new AppConfig(
                id + "-" + UUID.randomUUID(),
                id,
                udp,
                tcp,
                50,
                3_000,
                CHUNK_SIZE,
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

    private static String writeAndHash(Path file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        Random random = new Random(46);
        byte[] chunk = new byte[CHUNK_SIZE];
        try (OutputStream out = Files.newOutputStream(file)) {
            for (long remaining = SIZE; remaining > 0; remaining -= chunk.length) {
                random.nextBytes(chunk);
                out.write(chunk);
                digest.update(chunk);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static Peer awaitPeer(AppContext app, String id) throws InterruptedException {
        await(() -> app.peers().find(id)
                .map(peer -> peer.status() == PeerStatus.ONLINE)
                .orElse(false), Duration.ofSeconds(10), "peer discovery: " + id);
        return app.peers().find(id).orElseThrow();
    }

    private static void await(BooleanSupplier condition, Duration timeout, String description)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(25);
        }
        assertTrue(condition.getAsBoolean(), "Timed out waiting for " + description);
    }

    private static boolean hasNoIncompleteDownloadFiles(Path directory) {
        if (!Files.exists(directory)) {
            return true;
        }
        try (var files = Files.list(directory)) {
            return files.noneMatch(path ->
                    path.getFileName().toString().endsWith(".part")
                            || path.getFileName().toString().startsWith(".fileshare-owner-"));
        } catch (IOException e) {
            return false;
        }
    }

    private static int freeUdpPort() throws IOException {
        try (DatagramSocket socket = new DatagramSocket(0, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }

    private static int freeTcpPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }

    private static InetAddress loopbackAddress(int lastOctet) {
        try {
            return InetAddress.getByAddress(new byte[] {127, 0, 0, (byte) lastOctet});
        } catch (java.net.UnknownHostException e) {
            throw new AssertionError(e);
        }
    }
}
