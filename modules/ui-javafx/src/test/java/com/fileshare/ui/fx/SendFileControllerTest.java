package com.fileshare.ui.fx;

import com.fileshare.contracts.model.FileMetadata;
import com.fileshare.contracts.model.Peer;
import com.fileshare.contracts.model.PeerStatus;
import com.fileshare.contracts.model.TransferDirection;
import com.fileshare.contracts.model.TransferSession;
import com.fileshare.contracts.model.TransferStatus;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SendFileControllerTest {
    private final Peer peer = Peer.manual("127.0.0.1", 37021, "Laptop");
    private final TransferSession session = new TransferSession(
            new FileMetadata("id", "report.pdf", 5L << 30, "0".repeat(64)), peer, TransferDirection.UPLOAD);
    private final SendFileController.PendingUploads pending = new SendFileController.PendingUploads();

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
        pending.track(session);
        assertFalse(pending.consume(session));
        session.fail("Connection refused");
        assertTrue(pending.consume(session.snapshot()));
        assertFalse(pending.consume(session));
    }

    @Test
    void handlesFailureBeforeSendReturnsWithoutReportingUnrelatedUploads() {
        session.fail("Worker unavailable");
        assertFalse(pending.consume(session.snapshot()));
        pending.track(session);
        assertTrue(pending.consume(session));
        assertFalse(pending.consume(session.snapshot()));
    }

    @Test
    void releasesCompletedUploads() {
        pending.track(session);
        session.setStatus(TransferStatus.COMPLETED);
        assertTrue(pending.consume(session));
        assertFalse(pending.consume(session.snapshot()));
    }
}
