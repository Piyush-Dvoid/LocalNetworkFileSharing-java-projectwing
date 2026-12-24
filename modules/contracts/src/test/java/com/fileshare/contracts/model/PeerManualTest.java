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
        for (String host : new String[]{"", "999.1.1.1", "192.168.1", "not-an-ip", "localhost", "example.com", "example.com:123", ":::1"}) {
            assertThrows(IllegalArgumentException.class, () -> Peer.manual(host, 37021, "Laptop"));
        }
        assertThrows(IllegalArgumentException.class, () -> Peer.manual(null, 37021, "Laptop"));
    }

    @Test
    void rejectsInvalidPorts() {
        assertThrows(IllegalArgumentException.class, () -> Peer.manual("127.0.0.1", 0, "Laptop"));
        assertThrows(IllegalArgumentException.class, () -> Peer.manual("127.0.0.1", 65536, "Laptop"));
    }

    @Test
    void rejectsMissingDisplayNames() {
        for (String name : new String[]{null, "", "   "}) {
            assertThrows(IllegalArgumentException.class, () -> Peer.manual("127.0.0.1", 37021, name));
        }
    }

    @Test
    void generatesUniqueManualIds() {
        Peer first = Peer.manual("127.0.0.1", 37021, "Laptop");
        Peer second = Peer.manual("127.0.0.1", 37021, "Laptop");
        assertNotEquals(first.peerId(), second.peerId());
    }

    @Test
    void acceptsIpv6Literals() {
        assertNotNull(Peer.manual("2001:db8::1", 37021, "Laptop").address());
        assertNotNull(Peer.manual("::ffff:192.0.2.1", 37021, "Laptop").address());
    }
}
