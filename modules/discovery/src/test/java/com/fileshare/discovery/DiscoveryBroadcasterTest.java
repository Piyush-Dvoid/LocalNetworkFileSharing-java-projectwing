package com.fileshare.discovery;

import com.fileshare.contracts.config.AppConfig;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class DiscoveryBroadcasterTest {

    private AppConfig createConfig(String deviceName) {
        return new AppConfig(
                "device-123",
                deviceName,
                37020,
                37021,
                2500,
                8000,
                65536,
                Path.of("downloads"),
                0
        );
    }

    static class FakeSocket extends DatagramSocket {

        private final List<DatagramPacket> packets = new ArrayList<>();
        private boolean broadcastEnabled;
        private int failedSendsRemaining;

        FakeSocket() throws IOException {
            super();
        }

        @Override
        public void setBroadcast(boolean enabled) {
            broadcastEnabled = enabled;
        }

        @Override
        public void send(DatagramPacket packet) throws IOException {
            if (failedSendsRemaining-- > 0) {
                throw new IOException("Simulated send failure");
            }
            packets.add(packet);
        }
    }

    @Test
    void sendsDiscoverMessageToBroadcastAddress() throws Exception {
        InetAddress address = InetAddress.getByName("192.168.1.255");
        FakeSocket socket = new FakeSocket();

        DiscoveryBroadcaster broadcaster = new DiscoveryBroadcaster(
                createConfig("My Laptop"),
                () -> List.of(address),
                () -> socket
        );
        broadcaster.run();

        assertTrue(socket.broadcastEnabled);
        assertTrue(socket.isClosed());
        assertEquals(1, socket.packets.size());

        DatagramPacket packet = socket.packets.get(0);

        assertEquals(address, packet.getAddress());
        assertEquals(37020, packet.getPort());

        assertEquals(
                java.util.Optional.of(new DiscoveryMessage(
                        DiscoveryMessage.Type.DISCOVER,
                        "device-123",
                        "My Laptop",
                        37021
                )),
                DiscoveryMessage.decode(
                        packet.getData(),
                        packet.getLength()
                )
        );

    }

    @Test
    void sendsToEveryBroadcastAddress() throws Exception {
        FakeSocket socket = new FakeSocket();

        List<InetAddress> addresses = List.of(
                InetAddress.getByName("192.168.1.255"),
                InetAddress.getByName("10.0.0.255")
        );

        DiscoveryBroadcaster broadcaster = new DiscoveryBroadcaster(
                createConfig("Laptop"),
                () -> addresses,
                () -> socket
        );

        broadcaster.run();

        assertEquals(2, socket.packets.size());
        assertTrue(socket.isClosed());
    }

    @Test
    void handlesInvalidAnnouncementWithoutSending() throws Exception {
        FakeSocket socket = new FakeSocket();

        DiscoveryBroadcaster broadcaster = new DiscoveryBroadcaster(
                createConfig("A".repeat(65)),
                () -> List.of(InetAddress.getLoopbackAddress()),
                () -> socket
        );

        assertDoesNotThrow(broadcaster::run);
        assertTrue(socket.packets.isEmpty());

        socket.close();
    }

    @Test
    void handlesUdpSendFailure() throws Exception {
        FakeSocket socket = new FakeSocket();
        socket.failedSendsRemaining = 1;
        InetAddress secondAddress = InetAddress.getByName("10.0.0.255");

        DiscoveryBroadcaster broadcaster = new DiscoveryBroadcaster(
                createConfig("Laptop"),
                () -> List.of(InetAddress.getLoopbackAddress(), secondAddress),
                () -> socket
        );

        assertDoesNotThrow(broadcaster::run);
        assertEquals(1, socket.packets.size());
        assertEquals(secondAddress, socket.packets.get(0).getAddress());
        assertTrue(socket.isClosed());
    }

    @Test
    void refreshesAddressesOnEachRun() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        List<FakeSocket> sockets = new ArrayList<>();
        DiscoveryBroadcaster broadcaster = new DiscoveryBroadcaster(
                createConfig("Laptop"),
                () -> calls.getAndIncrement() == 0
                        ? List.of() : List.of(InetAddress.getLoopbackAddress()),
                () -> {
                    FakeSocket socket = new FakeSocket();
                    sockets.add(socket);
                    return socket;
                });

        broadcaster.run();
        broadcaster.run();
        assertTrue(sockets.get(0).packets.isEmpty());
        assertEquals(1, sockets.get(1).packets.size());
        assertTrue(sockets.stream().allMatch(DatagramSocket::isClosed));
    }

    @Test
    void handlesSocketCreationFailure() {
        DiscoveryBroadcaster broadcaster = new DiscoveryBroadcaster(
                createConfig("Laptop"),
                () -> List.of(InetAddress.getLoopbackAddress()),
                () -> { throw new IOException("Simulated socket failure"); });

        assertDoesNotThrow(broadcaster::run);
    }

    @Test
    void handlesEncodingFailureWithoutOpeningSocket() {
        AppConfig config = new AppConfig(
                "X".repeat(DiscoveryMessage.MAX_PACKET_SIZE), "Laptop",
                37020, 37021, 2500, 8000, 65536, Path.of("downloads"), 0);
        AtomicInteger opens = new AtomicInteger();
        DiscoveryBroadcaster broadcaster = new DiscoveryBroadcaster(
                config, () -> List.of(InetAddress.getLoopbackAddress()),
                () -> {
                    opens.incrementAndGet();
                    throw new IOException("Socket should not be opened");
                });

        assertDoesNotThrow(broadcaster::run);
        assertEquals(0, opens.get());
    }
}
