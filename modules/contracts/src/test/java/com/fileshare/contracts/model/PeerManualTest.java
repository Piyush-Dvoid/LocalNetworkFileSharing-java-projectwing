package com.fileshare.contracts.model;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PeerManualTest {
    @Test
    void createsOnlineManualPeer() {
        Peer peer = Peer.manual("192.168.1.20", 37021, "Laptop");
        assertTrue(peer.peerId().startsWith("manual-"));
        assertEquals(PeerStatus.ONLINE, peer.status());
        assertEquals(37021, peer.tcpPort());
        assertEquals("Laptop", peer.deviceName());
        assertNotNull(peer.lastSeen());
    }

    @Test
    void rejectsInvalidHosts() {
        for (String host : new String[]{"", "999.1.1.1", "192.168.1", "not-an-ip", ":::1"}) {
            assertThrows(IllegalArgumentException.class, () -> Peer.manual(host, 37021, "Laptop"));
        }
        assertThrows(IllegalArgumentException.class, () -> Peer.manual(null, 37021, "Laptop"));
    }

    @Test
    void rejectsInvalidPorts() {
        assertThrows(IllegalArgumentException.class, () -> Peer.manual("127.0.0.1", 0, "Laptop"));
        assertThrows(IllegalArgumentException.class, () -> Peer.manual("127.0.0.1", 65536, "Laptop"));
    }
}