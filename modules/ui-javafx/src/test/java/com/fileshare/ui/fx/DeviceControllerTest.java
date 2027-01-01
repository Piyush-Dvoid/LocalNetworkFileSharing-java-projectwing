package com.fileshare.ui.fx;

import com.fileshare.contracts.model.Peer;
import com.fileshare.contracts.model.PeerStatus;
import javafx.collections.FXCollections;
import javafx.collections.ListChangeListener;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class DeviceControllerTest {
    private final Peer first = Peer.manual("192.168.1.2", 37021, "Laptop");
    private final Peer second = Peer.manual("192.168.1.3", 37021, "Laptop");

    @Test
    void keepsSelectionByIdThroughAddsReorderingOfflineAndRemoval() {
        var items = FXCollections.<Peer>observableArrayList();
        assertEquals(-1, DeviceController.reconcile(items, List.of(first), null));
        assertEquals(List.of(first), items);
        assertEquals(1, DeviceController.reconcile(items, List.of(second, first), first));
        var offline = first.withStatus(PeerStatus.OFFLINE);
        assertEquals(0, DeviceController.reconcile(items, List.of(offline, second), first));
        assertEquals(PeerStatus.OFFLINE, items.getFirst().status());
        assertEquals(0, DeviceController.reconcile(items, List.of(first), offline));
        assertEquals(PeerStatus.ONLINE, items.getFirst().status());
        assertEquals(-1, DeviceController.reconcile(items, List.of(second), first));
        assertEquals(List.of(second), items);
        assertEquals(-1, DeviceController.reconcile(items, List.of(), second));
        assertTrue(items.isEmpty());
    }

    @Test
    void lastSeenChangesDoNotRebuildRows() {
        var items = FXCollections.observableArrayList(first);
        var changes = new AtomicInteger();
        items.addListener((ListChangeListener<Peer>) change -> changes.incrementAndGet());
        for (int i = 0; i < 1000; i++) {
            var updated = first.withLastSeen(Instant.ofEpochSecond(i));
            assertEquals(0, DeviceController.reconcile(items, List.of(updated), first));
        }
        assertEquals(0, changes.get());
    }

    @Test
    void rejectsMalformedAddressesAndPorts() {
        for (String ip : List.of("", "example.org", "192.168.1.256", "1.2.3", "bad:ip")) {
            assertThrows(IllegalArgumentException.class,
                    () -> DeviceController.manualPeer(ip, "37021", "", List.of()));
        }
        for (String port : List.of("", "0", "-1", "65536", "1.2", "abc", "99999999999")) {
            assertThrows(IllegalArgumentException.class,
                    () -> DeviceController.manualPeer("192.168.1.2", port, "", List.of()));
        }
    }

    @Test
    void checksEndpointsRatherThanNamesAndSuppliesDefaultName() {
        assertThrows(IllegalArgumentException.class,
                () -> DeviceController.manualPeer("192.168.1.2", "37021", "Other", List.of(first)));
        var peer = DeviceController.manualPeer("192.168.1.2", "37022", "", List.of(first));
        assertEquals("192.168.1.2", peer.deviceName());
        assertEquals(37022, peer.tcpPort());
        assertEquals(PeerStatus.ONLINE, peer.status());
        var ipv6 = DeviceController.manualPeer("::1", "65535", "Local", List.of());
        assertThrows(IllegalArgumentException.class,
                () -> DeviceController.manualPeer("0:0:0:0:0:0:0:1", "65535", "New", List.of(ipv6)));
    }
}
