package com.fileshare.discovery;

import static org.junit.jupiter.api.Assertions.*;

import com.fileshare.discovery.NetworkUtils.AddrInfo;
import com.fileshare.discovery.NetworkUtils.IfaceInfo;
import java.net.InetAddress;
import java.util.List;
import org.junit.jupiter.api.Test;

class NetworkUtilsTest {

    private static InetAddress ip(String s) throws Exception {
        return InetAddress.getByName(s);
    }

    private static IfaceInfo iface(String name, boolean up, boolean loop, boolean p2p,
                                   boolean virt, AddrInfo... addrs) {
        return new IfaceInfo(name, name, up, loop, p2p, virt, List.of(addrs));
    }

    @Test
    void keepsNormalWifiAddressAndBroadcast() throws Exception {
        var wifi = iface("wlan0", true, false, false, false,
                new AddrInfo(ip("192.168.1.5"), ip("192.168.1.255")));
        assertEquals(List.of(ip("192.168.1.5")), NetworkUtils.filterLocalAddresses(List.of(wifi)));
        assertTrue(NetworkUtils.filterBroadcasts(List.of(wifi)).contains(ip("192.168.1.255")));
    }

    @Test
    void worksWithUnusualHotspotSubnet() throws Exception {
        var hs = iface("wlan0", true, false, false, false,
                new AddrInfo(ip("10.42.0.7"), ip("10.42.0.255")));
        assertEquals(List.of(ip("10.42.0.7")), NetworkUtils.filterLocalAddresses(List.of(hs)));
    }

    @Test
    void skipsDownLoopbackP2pAndVirtual() throws Exception {
        var a = new AddrInfo(ip("192.168.1.5"), ip("192.168.1.255"));
        assertTrue(NetworkUtils.filterLocalAddresses(List.of(
                iface("eth0", false, false, false, false, a),
                iface("lo", true, true, false, false, a),
                iface("ppp0", true, false, true, false, a),
                iface("eth1", true, false, false, true, a),
                iface("docker0", true, false, false, false, a))).isEmpty());
    }

    @Test
    void skipsIpv6AndLinkLocal() throws Exception {
        var i = iface("wlan0", true, false, false, false,
                new AddrInfo(ip("fe80::1"), null),
                new AddrInfo(ip("169.254.10.10"), ip("169.254.255.255")));
        assertTrue(NetworkUtils.filterLocalAddresses(List.of(i)).isEmpty());
    }

    @Test
    void nullBroadcastIsSkippedAndFallbackAlwaysPresent() throws Exception {
        var i = iface("wlan0", true, false, false, false,
                new AddrInfo(ip("192.168.1.5"), null));
        var b = NetworkUtils.filterBroadcasts(List.of(i));
        assertEquals(List.of(ip("255.255.255.255")), b);
    }

    @Test
    void emptyInputGivesEmptyAddressesAndOnlyFallback() throws Exception {
        assertTrue(NetworkUtils.filterLocalAddresses(List.of()).isEmpty());
        assertEquals(List.of(ip("255.255.255.255")), NetworkUtils.filterBroadcasts(List.of()));
    }

    @Test
    void publicMethodsNeverThrow() {
        assertDoesNotThrow(NetworkUtils::localIpv4Addresses);
        assertDoesNotThrow(NetworkUtils::broadcastAddresses);
        assertFalse(NetworkUtils.isLocalAddress(null));
    }

    @Test
void isLocalAddressTrueForLoopback() throws Exception {
    assertTrue(NetworkUtils.isLocalAddress(ip("127.0.0.1"), List.of()));
}

@Test
void isLocalAddressTrueForOwnAddress() throws Exception {
    var wifi = iface("wlan0", true, false, false, false,
            new AddrInfo(ip("192.168.1.5"), ip("192.168.1.255")));
    assertTrue(NetworkUtils.isLocalAddress(ip("192.168.1.5"), List.of(wifi)));
}

@Test
void isLocalAddressFalseForOtherAddress() throws Exception {
    var wifi = iface("wlan0", true, false, false, false,
            new AddrInfo(ip("192.168.1.5"), ip("192.168.1.255")));
    assertFalse(NetworkUtils.isLocalAddress(ip("192.168.1.99"), List.of(wifi)));
}
}