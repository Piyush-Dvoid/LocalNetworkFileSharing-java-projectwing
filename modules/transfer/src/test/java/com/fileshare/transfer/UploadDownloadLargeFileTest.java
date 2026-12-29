package com.fileshare.transfer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fileshare.contracts.model.FileMetadata;
import com.fileshare.contracts.model.TransferDirection;
import com.fileshare.contracts.model.TransferSession;
import com.fileshare.contracts.model.TransferStatus;
import com.fileshare.contracts.port.FileService;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

/**
 * Opt-in: sends 1 GiB through UploadTask and DownloadTask with a small heap. Needs about 2 GiB of free disk.
 *
 * <pre>
 * mvn -B -pl modules/transfer -am test -Dtest=UploadDownloadLargeFileTest \
 *     -Dsurefire.failIfNoSpecifiedTests=false -DlargeTransfer=true -DargLine=-Xmx64m
 * </pre>
 */
@EnabledIfSystemProperty(named = "largeTransfer", matches = "true")
class UploadDownloadLargeFileTest {

    private static final long SIZE = 1L << 30;
    private static final int BUFFER = 64 * 1024;

    @TempDir
    Path dir;

    @Test
    @Timeout(value = 10, unit = TimeUnit.MINUTES)
    void transfersOneGibibyteWithBoundedHeap() throws Exception {
        long maxHeap = Runtime.getRuntime().maxMemory();
        assertTrue(maxHeap <= 96L << 20, "run with -DargLine=-Xmx64m, max heap was " + maxHeap);

        Path source = dir.resolve("source.bin");
        Path target = Files.createDirectory(dir.resolve("received"));
        FileMetadata metadata = new FileMetadata("t1", "f.bin", SIZE, write(source));

        InMemoryTransferStore sendStore = new InMemoryTransferStore();
        InMemoryTransferStore receiveStore = new InMemoryTransferStore();
        TransferSession sending = new TransferSession(metadata, null, TransferDirection.values()[0]);
        TransferSession receiving = new TransferSession(metadata, null, TransferDirection.values()[1]);
        sendStore.register(sending);
        receiveStore.register(receiving);
        FileService files = new UploadDownloadLoopbackTest.LocalFiles();

        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                Socket client = new Socket(server.getInetAddress(), server.getLocalPort());
                Socket accepted = server.accept()) {
            Thread download = new Thread(new DownloadTask(receiving,
                    new UploadDownloadLoopbackTest.SocketConnection(accepted), files, target, BUFFER, receiveStore));
            download.start();
            new UploadTask(sending, new UploadDownloadLoopbackTest.SocketConnection(client), source, BUFFER,
                    sendStore, files).run();
            download.join(30_000);
            assertFalse(download.isAlive());
        }

        assertEquals(TransferStatus.COMPLETED, sending.status());
        assertEquals(TransferStatus.COMPLETED, receiving.status());
        assertEquals("SHA-256 verified", sending.message().orElse(""));
        assertEquals("SHA-256 verified", receiving.message().orElse(""));
        assertEquals(SIZE, receiving.progress().transferredBytes());
        assertEquals(-1, Files.mismatch(source, target.resolve("f.bin")));
    }

    /** Writes SIZE pseudo-random bytes in chunks and returns their SHA-256. */
    private static String write(Path file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        Random random = new Random(26);
        byte[] chunk = new byte[BUFFER];
        try (OutputStream out = Files.newOutputStream(file)) {
            for (long remaining = SIZE; remaining > 0; remaining -= chunk.length) {
                random.nextBytes(chunk);
                out.write(chunk);
                digest.update(chunk);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }
}
