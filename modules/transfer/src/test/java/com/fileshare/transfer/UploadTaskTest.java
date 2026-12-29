package com.fileshare.transfer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fileshare.contracts.model.FileMetadata;
import com.fileshare.contracts.model.TransferDirection;
import com.fileshare.contracts.model.TransferSession;
import com.fileshare.contracts.model.TransferStatus;
import com.fileshare.contracts.port.FileService;
import com.fileshare.contracts.port.PeerConnection;
import com.fileshare.contracts.protocol.MessageType;
import com.fileshare.contracts.protocol.ProtocolMessage;
import java.io.ByteArrayInputStream;
import org.junit.jupiter.api.Timeout;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CountDownLatch;
import java.io.UncheckedIOException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class UploadTaskTest {

    @TempDir
    Path dir;

    private final InMemoryTransferStore store = new InMemoryTransferStore();
    private final FileService files = new FakeFiles();
    private final byte[] data = "hello upload task".getBytes();

    @Test
    void sendsAllBytesAndCompletes() throws Exception {
        TransferSession session = session();
        Fake connection = new Fake(ok(session));
        new UploadTask(session, connection, file(data), 4, store, files).run();

        assertEquals(TransferStatus.COMPLETED, session.status());
        assertEquals("SHA-256 verified", session.message().orElse(""));
        assertArrayEquals(data, connection.bytes.toByteArray());
        assertEquals(data.length, session.progress().transferredBytes());
        assertEquals(MessageType.TRANSFER_COMPLETE, connection.sent.get(0).type());
        assertTrue(connection.closed);
    }

    @Test
    void failsWhenReceiverReportsFailure() throws Exception {
        TransferSession session = session();
        Fake connection = new Fake(new ProtocolMessage(MessageType.HASH_RESULT, "t1", Map.of("ok", "false")));
        new UploadTask(session, connection, file(data), 4, store, files).run();

        assertEquals(TransferStatus.FAILED, session.status());
        assertTrue(session.message().orElse("").contains("integrity check failed"));
        assertTrue(connection.closed);
    }

    @Test
    void failsWhenReceiverReturnsOkTrueWithMismatchedHash() throws Exception {
        TransferSession session = session();
        Fake connection = new Fake(new ProtocolMessage(MessageType.HASH_RESULT, "t1",
                Map.of("ok", "true", "calculatedSha256", "0".repeat(64))));
        new UploadTask(session, connection, file(data), 4, store, files).run();

        assertEquals(TransferStatus.FAILED, session.status());
        assertTrue(session.message().orElse("").contains("integrity check failed"));
        assertTrue(connection.closed);
    }

    @Test
    void failsWhenFileSizeChanged() throws Exception {
        TransferSession session = session();
        Fake connection = new Fake(ok(session));
        new UploadTask(session, connection, file("short".getBytes()), 4, store, files).run();

        assertEquals(TransferStatus.FAILED, session.status());
        assertEquals(0, connection.bytes.size());
        assertTrue(connection.closed);
    }

    @Test
    void cancelsWhenInterrupted() throws Exception {
        TransferSession session = session();
        Fake connection = new Fake(ok(session));
        UploadTask task = new UploadTask(session, connection, file(data), 4, store, files);
        Thread.currentThread().interrupt();
        task.run();

        assertTrue(Thread.interrupted());
        assertEquals(TransferStatus.CANCELLED, session.status());
        assertTrue(connection.closed);
    }

    @Test
    void publishesStatusChangesToListeners() throws Exception {
        TransferSession session = session();
        List<TransferStatus> seen = new ArrayList<>();
        store.addListener(changed -> seen.add(changed.status()));
        new UploadTask(session, new Fake(ok(session)), file(data), 4, store, files).run();

        assertTrue(seen.containsAll(List.of(TransferStatus.CONNECTING, TransferStatus.RUNNING,
                TransferStatus.VERIFYING, TransferStatus.COMPLETED)));
    }

    @Test
    void keepsExternalCancel() throws Exception {
        TransferSession session = session();
        store.transition(session, TransferStatus.CANCELLED);
        Fake connection = new Fake(ok(session));
        new UploadTask(session, connection, file(data), 4, store, files).run();

        assertEquals(TransferStatus.CANCELLED, session.status());
        assertEquals(0, connection.bytes.size());
    }

    @Test
    @Timeout(5)
    void failsWhenReaderMakesNoProgress() throws Exception {
        TransferSession session = session();
        Fake connection = new Fake(ok(session));
        new UploadTask(session, connection, file(data), 4, store, new FakeFiles(destination -> 0)).run();

        assertEquals(TransferStatus.FAILED, session.status());
        assertEquals(0, connection.bytes.size());
        assertTrue(connection.closed);
    }

    @Test
    void stopsReadingAndWritingOnceCancelled() throws Exception {
        TransferSession session = session();
        Fake connection = new Fake(ok(session));
        AtomicInteger reads = new AtomicInteger();
        FileService cancelDuringRead = new FakeFiles(destination -> {
            reads.incrementAndGet();
            store.transition(session, TransferStatus.CANCELLED);
            return destination.length;
        });
        new UploadTask(session, connection, file(data), 4, store, cancelDuringRead).run();

        assertEquals(TransferStatus.CANCELLED, session.status());
        assertEquals(1, reads.get());
        assertEquals(0, connection.bytes.size());
        assertTrue(connection.sent.isEmpty());
        assertTrue(connection.closed);
    }

    @Test
    @Timeout(10)
    void cancelUnblocksWaitForHashResult() throws Exception {
        TransferSession session = session();
        CountDownLatch waiting = new CountDownLatch(1);
        CountDownLatch released = new CountDownLatch(1);
        PeerConnection silent = new Fake(null) {
            @Override public ProtocolMessage receive() {
                waiting.countDown();
                try {
                    released.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                throw new UncheckedIOException(new IOException("closed"));
            }

            @Override public void close() {
                released.countDown();
            }
        };
        Thread upload = new Thread(new UploadTask(session, silent, file(data), 4, store, files));
        upload.start();
        assertTrue(waiting.await(5, TimeUnit.SECONDS));
        store.transition(session, TransferStatus.CANCELLED);
        upload.join(5000);

        assertFalse(upload.isAlive());
        assertEquals(TransferStatus.CANCELLED, session.status());
    }

    @Test
    void reachesTerminalStateWhenStoreRejectsEveryTransition() throws Exception {
        TransferSession session = session();
        Fake connection = new Fake(ok(session));
        // A store that never registered the session rejects all of its transitions.
        new UploadTask(session, connection, file(data), 4, new InMemoryTransferStore(), files).run();

        assertEquals(TransferStatus.FAILED, session.status());
        assertEquals(0, connection.bytes.size());
        assertTrue(connection.closed);
    }

    @Test
    void reachesTerminalStateWhenReaderThrowsError() throws Exception {
        TransferSession session = session();
        Fake connection = new Fake(ok(session));
        FileService broken = new FakeFiles(destination -> {
            throw new AssertionError("boom");
        });
        UploadTask task = new UploadTask(session, connection, file(data), 4, store, broken);

        assertThrows(AssertionError.class, task::run);
        assertEquals(TransferStatus.FAILED, session.status());
        assertTrue(connection.closed);
    }

    @Test
    void fallbackKeepsCancellationThatArrivesFirst() throws Exception {
        InMemoryTransferStore racing = new InMemoryTransferStore() {
            @Override
            public boolean transition(TransferSession target, TransferStatus next) {
                if (next == TransferStatus.FAILED) {
                    super.transition(target, TransferStatus.CANCELLED);
                }
                return super.transition(target, next);
            }
        };
        TransferSession session = session();
        racing.register(session);
        FileService broken = new FakeFiles(destination -> {
            throw new AssertionError("boom");
        });
        UploadTask task = new UploadTask(session, new Fake(ok(session)), file(data), 4, racing, broken);

        assertThrows(AssertionError.class, task::run);
        assertEquals(TransferStatus.CANCELLED, session.status());
    }

    private Path file(byte[] content) throws IOException {
        return Files.write(dir.resolve("f.bin"), content);
    }

    private TransferSession session() throws Exception {
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        // UploadTask does not use the direction
        TransferSession session = new TransferSession(new FileMetadata("t1", "f.bin", data.length, hash), null,
                TransferDirection.values()[0]);
        store.register(session);
        return session;
    }

    private static ProtocolMessage ok(TransferSession session) {
        return new ProtocolMessage(MessageType.HASH_RESULT, "t1",
                Map.of("ok", "true", "calculatedSha256", session.file().sha256()));
    }

    private static class Fake implements PeerConnection {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        final List<ProtocolMessage> sent = new ArrayList<>();
        private final ProtocolMessage reply;
        boolean closed;

        Fake(ProtocolMessage reply) {
            this.reply = reply;
        }

        @Override public void send(ProtocolMessage message) { sent.add(message); }
        @Override public ProtocolMessage receive() { return reply; }
        @Override public InputStream rawInput() { return new ByteArrayInputStream(new byte[0]); }
        @Override public OutputStream rawOutput() { return bytes; }
        @Override public String remoteDescription() { return "fake"; }
        @Override public void close() { closed = true; }
    }

    private interface Reader {
        int read(byte[] destination);
    }

    /** Only chunk reading is needed here; transfer must not depend on the file module. */
    private static final class FakeFiles implements FileService {
        private final FileService.ChunkReader override;

        FakeFiles() {
            this(null);
        }

        FakeFiles(Reader read) {
            override = read == null ? null : new FileService.ChunkReader() {
                @Override public int read(byte[] destination) { return read.read(destination); }
                @Override public void close() { }
            };
        }

        @Override
        public ChunkReader openChunkReader(Path file, int bufferSize) throws IOException {
            if (override != null) {
                return override;
            }
            InputStream in = Files.newInputStream(file);
            return new ChunkReader() {
                @Override public int read(byte[] destination) throws IOException { return in.read(destination); }
                @Override public void close() throws IOException { in.close(); }
            };
        }

        @Override public FileMetadata describe(Path file, String transferId) { throw new UnsupportedOperationException(); }
        @Override public Path partFileFor(Path targetDir, String name) { throw new UnsupportedOperationException(); }
        @Override public Path finalizeDownload(Path part, Path targetDir, String name) { throw new UnsupportedOperationException(); }
        @Override public void deletePartFile(Path partFile) { throw new UnsupportedOperationException(); }
        @Override public void rollbackFinalizedDownload(Path file) { throw new UnsupportedOperationException(); }
        @Override public void confirmFinalizedDownload(Path file) { throw new UnsupportedOperationException(); }
    }
}
