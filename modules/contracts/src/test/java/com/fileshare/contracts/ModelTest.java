package com.fileshare.contracts;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fileshare.contracts.model.FileMetadata;
import com.fileshare.contracts.model.Peer;
import com.fileshare.contracts.model.PeerStatus;
import com.fileshare.contracts.model.TransferDirection;
import com.fileshare.contracts.model.TransferProgress;
import com.fileshare.contracts.model.TransferSession;
import com.fileshare.contracts.model.TransferStatus;
import com.fileshare.contracts.protocol.MessageType;
import com.fileshare.contracts.protocol.ProtocolMessage;
import com.fileshare.contracts.registry.BackendContext;
import java.net.InetAddress;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class ModelTest {
    private static final String HASH = "a".repeat(64);

    @Test
    void fileMetadataValidates() {
        new FileMetadata("id", "a.txt", 0, HASH);
        assertThrows(IllegalArgumentException.class, () -> new FileMetadata("id", " ", 1, HASH));
        assertThrows(IllegalArgumentException.class, () -> new FileMetadata("id", "a.txt", -1, HASH));
        assertThrows(IllegalArgumentException.class, () -> new FileMetadata("id", "a.txt", 1, "xyz"));
    }

    @Test
    void peerIsImmutableAndValidated() throws Exception {
        InetAddress ip = InetAddress.getByName("192.168.1.5");
        Peer p = new Peer("id", "name", ip, 37021, Instant.EPOCH, PeerStatus.ONLINE);
        Peer off = p.withStatus(PeerStatus.OFFLINE);
        assertEquals(PeerStatus.ONLINE, p.status());
        assertEquals(PeerStatus.OFFLINE, off.status());
        assertThrows(IllegalArgumentException.class, () -> new Peer("id", "n", ip, 0, Instant.EPOCH, PeerStatus.ONLINE));
    }

    @Test
    void peerRejectsNullFields() throws Exception {
        InetAddress ip = InetAddress.getByName("192.168.1.5");

        assertThrows(NullPointerException.class,
                () -> new Peer(null, "name", ip, 37021, Instant.EPOCH, PeerStatus.ONLINE));
        assertThrows(NullPointerException.class,
                () -> new Peer("id", null, ip, 37021, Instant.EPOCH, PeerStatus.ONLINE));
        assertThrows(NullPointerException.class,
                () -> new Peer("id", "name", null, 37021, Instant.EPOCH, PeerStatus.ONLINE));
        assertThrows(NullPointerException.class,
                () -> new Peer("id", "name", ip, 37021, null, PeerStatus.ONLINE));
        assertThrows(NullPointerException.class,
                () -> new Peer("id", "name", ip, 37021, Instant.EPOCH, null));
    }

    @Test
    void peerWithLastSeenDoesNotMutateOriginal() throws Exception {
        InetAddress ip = InetAddress.getByName("192.168.1.5");
        Peer original = new Peer("id", "name", ip, 37021, Instant.EPOCH, PeerStatus.ONLINE);
        Instant updatedTime = Instant.parse("2026-12-22T10:00:00Z");

        Peer updated = original.withLastSeen(updatedTime);

        assertNotSame(original, updated);
        assertEquals(Instant.EPOCH, original.lastSeen());
        assertEquals(updatedTime, updated.lastSeen());
        assertEquals(original.peerId(), updated.peerId());
        assertEquals(original.status(), updated.status());
    }

    @Test
    void peerAcceptsPortBoundaries() throws Exception {
        InetAddress ip = InetAddress.getByName("192.168.1.5");
        assertEquals(1, new Peer("id", "name", ip, 1, Instant.EPOCH, PeerStatus.ONLINE).tcpPort());
        assertEquals(65535, new Peer("id", "name", ip, 65535, Instant.EPOCH, PeerStatus.ONLINE).tcpPort());
        assertThrows(IllegalArgumentException.class,
                () -> new Peer("id", "name", ip, 65536, Instant.EPOCH, PeerStatus.ONLINE));
    }

    @Test
    void progressTracksPercentage() {
        TransferProgress p = new TransferProgress(200);
        p.start();
        p.add(50);
        assertEquals(25.0, p.percentage(), 0.001);
        p.add(150);
        assertEquals(100.0, p.percentage(), 0.001);
    }

    @Test
    void emptyFileIsCompleteOnceStarted() {
        TransferProgress p = new TransferProgress(0);
        assertEquals(0.0, p.percentage());
        p.start();
        assertEquals(100.0, p.percentage());
    }

    @Test
    void sessionStatusHelpers() {
        TransferSession s = new TransferSession(new FileMetadata("id", "a", 1, HASH), null, TransferDirection.UPLOAD);
        assertEquals(TransferStatus.PENDING, s.status());
        assertFalse(s.status().isTerminal());
        s.fail("disk full");
        assertEquals(TransferStatus.FAILED, s.status());
        assertEquals("disk full", s.message().orElseThrow());
        assertTrue(TransferStatus.REJECTED.isTerminal());
    }

    @Test
    void sessionRejectStoresReasonAndStatus() {
        TransferSession session = new TransferSession(
                new FileMetadata("id", "a.txt", 1, HASH), null, TransferDirection.UPLOAD);

        session.reject("Receiver declined");

        assertEquals(TransferStatus.REJECTED, session.status());
        assertEquals("Receiver declined", session.message().orElseThrow());
        assertTrue(session.status().isTerminal());
    }

    @Test
    void sessionStatusIsVisibleAcrossThreads() throws Exception {
        TransferSession session = new TransferSession(
                new FileMetadata("id", "a.txt", 1, HASH), null, TransferDirection.UPLOAD);
        CountDownLatch readerReady = new CountDownLatch(1);

        CompletableFuture<TransferStatus> reader = CompletableFuture.supplyAsync(() -> {
            readerReady.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (session.status() == TransferStatus.PENDING && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            return session.status();
        });

        assertTrue(readerReady.await(2, TimeUnit.SECONDS), "Reader did not start");
        session.setStatus(TransferStatus.RUNNING);

        assertEquals(TransferStatus.RUNNING, reader.get(3, TimeUnit.SECONDS));
    }

    @Test
    void everyTransferStatusHasCorrectTerminalValue() {
        for (TransferStatus status : TransferStatus.values()) {
            boolean expected = status == TransferStatus.COMPLETED
                    || status == TransferStatus.FAILED
                    || status == TransferStatus.CANCELLED
                    || status == TransferStatus.REJECTED;
            assertEquals(expected, status.isTerminal(), status.name());
        }
    }

    @Test
    void protocolMessageFieldsAreImmutable() {
        Map<String, String> fields = new HashMap<>(Map.of("k", "v"));
        ProtocolMessage m = new ProtocolMessage(MessageType.CANCEL, "t", fields);
        fields.put("x", "y");
        assertEquals(1, m.fields().size());
        assertThrows(UnsupportedOperationException.class, () -> m.fields().put("a", "b"));
    }

    @Test
    void protocolMessageHandlesNullFields() {
        ProtocolMessage message = new ProtocolMessage(MessageType.CANCEL, "t", null);
        assertTrue(message.fields().isEmpty());
    }

    @Test
    void protocolMessageFactoryCreatesEmptyFields() {
        ProtocolMessage message = ProtocolMessage.of(MessageType.CANCEL, "transfer-1");

        assertEquals(MessageType.CANCEL, message.type());
        assertEquals("transfer-1", message.transferId());
        assertTrue(message.fields().isEmpty());
    }

    @Test
    void backendContextIntOptionHandlesMissingBlankAndValidValues() {
        Properties options = new Properties();
        options.setProperty("valid", " 42 ");
        options.setProperty("blank", "   ");

        BackendContext context = new BackendContext(null, null, null, null, null, null, options);

        assertEquals(10, context.intOption("missing", 10));
        assertEquals(20, context.intOption("blank", 20));
        assertEquals(42, context.intOption("valid", 10));
    }

    @Test
    void backendContextIntOptionHandlesNullOptions() {
        BackendContext context = new BackendContext(null, null, null, null, null, null, null);
        assertEquals(15, context.intOption("missing", 15));
    }

    @Test
    void backendContextIntOptionRejectsInvalidNumber() {
        Properties options = new Properties();
        options.setProperty("invalid", "not-a-number");

        BackendContext context = new BackendContext(null, null, null, null, null, null, options);

        assertThrows(NumberFormatException.class, () -> context.intOption("invalid", 10));
    }
}