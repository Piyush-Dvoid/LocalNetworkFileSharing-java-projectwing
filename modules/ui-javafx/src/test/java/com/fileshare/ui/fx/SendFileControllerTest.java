package com.fileshare.ui.fx;

import com.fileshare.contracts.model.FileMetadata;
import com.fileshare.contracts.model.Peer;
import com.fileshare.contracts.model.PeerStatus;
import com.fileshare.contracts.model.TransferDirection;
import com.fileshare.contracts.model.TransferSession;
import com.fileshare.contracts.model.TransferStatus;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SendFileControllerTest {
    private final Peer peer = Peer.manual("127.0.0.1", 37021, "Laptop");
    private final TransferSession session = new TransferSession(
            new FileMetadata("id", "report.pdf", 5L << 30, "0".repeat(64)), peer, TransferDirection.UPLOAD);

    @Test
    void requiresOnlineSelection() {
        assertFalse(SendFileController.online(null));
        assertFalse(SendFileController.online(peer.withStatus(PeerStatus.OFFLINE)));
        assertTrue(SendFileController.online(peer));
    }

    @Test
    void showsHashingWhileWaitingForPeer() {
        session.setStatus(TransferStatus.CONNECTING);
        session.setMessage("Preparing/Hashing");
        assertTrue(MainController.transferSummary(session).contains("Preparing/Hashing"));
        session.setMessage(null);
        assertTrue(MainController.transferSummary(session).contains("CONNECTING"));
    }

    @Test
    void consumesFailureOnlyOnceAcrossSendResultAndListenerSnapshots() {
        var queue = activeQueue("first.txt");
        queue.track(session);
        assertFalse(queue.complete(session));
        session.fail("Connection refused");
        assertTrue(queue.complete(session.snapshot()));
        assertFalse(queue.complete(session));
    }

    @Test
    void handlesFailureBeforeSendReturns() {
        var queue = activeQueue("first.txt");
        session.fail("Worker unavailable");
        queue.track(session);
        assertTrue(queue.complete(session));
        assertFalse(queue.complete(session.snapshot()));
    }

    @Test
    void releasesCompletedUploads() {
        var queue = activeQueue("first.txt");
        queue.track(session);
        session.setStatus(TransferStatus.COMPLETED);
        assertTrue(queue.complete(session));
        assertFalse(queue.complete(session.snapshot()));
    }

    @Test
    void duplicateTerminalEventCannotCompleteNextQueuedUpload() {
        var queue = new UploadQueue();
        var first = Path.of("first.txt");
        var second = Path.of("second.txt");
        queue.addAll(List.of(first, second));

        assertEquals(first, queue.pollNext());
        queue.track(session);
        session.fail("Connection refused");

        var terminalSnapshot = session.snapshot();
        assertTrue(queue.complete(terminalSnapshot));

        assertEquals(second, queue.pollNext());
        assertFalse(queue.complete(terminalSnapshot));
        assertEquals(second, queue.active());
    }

    private UploadQueue activeQueue(String name) {
        var queue = new UploadQueue();
        queue.addAll(List.of(Path.of(name)));
        assertNotNull(queue.pollNext());
        return queue;
    }
}
