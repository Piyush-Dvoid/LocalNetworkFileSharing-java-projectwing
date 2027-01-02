package com.fileshare.ui.fx;

import com.fileshare.contracts.model.FileMetadata;
import com.fileshare.contracts.model.Peer;
import com.fileshare.contracts.model.TransferDirection;
import com.fileshare.contracts.model.TransferSession;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class UploadQueueCoordinatorTest {
    private TransferSession session() {
        return new TransferSession(
                new FileMetadata("id", "first.txt", 10, "0".repeat(64)),
                Peer.manual("127.0.0.1", 37021, "Laptop"),
                TransferDirection.UPLOAD);
    }

    @Test
    void processesUploadsSequentially() {
        var coordinator = new UploadQueueCoordinator();
        var first = Path.of("first.txt");
        var second = Path.of("second.txt");
        coordinator.addAll(List.of(first, second));

        assertEquals(first, coordinator.startNext());
        assertNull(coordinator.startNext());
        assertTrue(coordinator.failActive());
        assertEquals(second, coordinator.startNext());
    }

    @Test
    void failureDoesNotPreventNextUpload() {
        var coordinator = new UploadQueueCoordinator();
        coordinator.addAll(List.of(Path.of("failed.txt"), Path.of("next.txt")));

        assertNotNull(coordinator.startNext());
        assertTrue(coordinator.failActive());
        assertEquals(Path.of("next.txt"), coordinator.startNext());
    }

    @Test
    void duplicateTerminalEventCannotAdvanceQueueTwice() {
        var coordinator = new UploadQueueCoordinator();
        var session = session();
        coordinator.addAll(List.of(Path.of("first.txt"), Path.of("second.txt")));

        assertEquals(Path.of("first.txt"), coordinator.startNext());
        coordinator.track(session);
        session.fail("Connection refused");

        assertTrue(coordinator.complete(session.snapshot()));
        assertEquals(Path.of("second.txt"), coordinator.startNext());
        assertFalse(coordinator.complete(session.snapshot()));
        assertNull(coordinator.pollNext());
    }

    @Test
    void terminalEventBeforeTrackingStillAdvancesAfterPreparation() {
        var coordinator = new UploadQueueCoordinator();
        var session = session();
        coordinator.addAll(List.of(Path.of("first.txt"), Path.of("second.txt")));

        assertEquals(Path.of("first.txt"), coordinator.startNext());
        session.fail("Connection refused");

        assertFalse(coordinator.complete(session.snapshot()));
        coordinator.track(session);
        assertTrue(coordinator.complete(session.snapshot()));
        assertEquals(Path.of("second.txt"), coordinator.startNext());
    }
}