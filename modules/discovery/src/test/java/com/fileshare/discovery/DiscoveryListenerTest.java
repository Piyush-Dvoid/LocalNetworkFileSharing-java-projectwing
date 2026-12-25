package com.fileshare.discovery;

import com.fileshare.contracts.config.AppConfig;
import com.fileshare.contracts.model.Peer;
import com.fileshare.contracts.model.PeerStatus;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class DiscoveryListenerTest {

    private AppConfig createConfig(int discoveryPort) {
        return createConfig(
                "local-device",
                "Local Laptop",
                discoveryPort,
                37021
        );
    }

    private AppConfig createConfig(
            String deviceId,
            String deviceName,
            int discoveryPort,
            int tcpPort) {

        return new AppConfig(
                deviceId,
                deviceName,
                discoveryPort,
                tcpPort,
                2500,
                8000,
                65536,
                Path.of("downloads"),
                0
        );
    }

    private int availableUdpPort() throws Exception {
        try (DatagramSocket socket = new DatagramSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private DiscoveryListener createListener(
            AppConfig config,
            InMemoryPeerDirectory directory,
            CountDownLatch started) {

        return new DiscoveryListener(config, directory, port -> {
            DatagramSocket socket = new DatagramSocket(null);

            try {
                socket.setReuseAddress(true);
                socket.bind(new InetSocketAddress(port));
                started.countDown();
                return socket;
            } catch (Exception exception) {
                socket.close();
                throw exception;
            }
        });
    }

    private void sendMessage(
            DatagramSocket sender,
            int port,
            DiscoveryMessage message) throws Exception {

        byte[] data = message.encode();

        sender.send(new DatagramPacket(
                data,
                data.length,
                InetAddress.getLoopbackAddress(),
                port
        ));
    }

    private void sendBroadcastMessage(
            DatagramSocket sender,
            int port,
            DiscoveryMessage message) throws Exception {

        byte[] data = message.encode();

        for (InetAddress address : NetworkUtils.broadcastAddresses()) {
            sender.send(new DatagramPacket(
                    data,
                    data.length,
                    address,
                    port
            ));
        }
    }

    private void assertListenerStarted(CountDownLatch started)
            throws InterruptedException {

        assertTrue(started.await(2, TimeUnit.SECONDS),
                "Listener failed to start");
    }

    private void awaitPeer(
            InMemoryPeerDirectory directory,
            String peerId) throws InterruptedException {

        long deadline = System.nanoTime()
                + TimeUnit.SECONDS.toNanos(5);

        while (directory.find(peerId).isEmpty()
                && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }

        assertTrue(
                directory.find(peerId).isPresent(),
                "Peer was not discovered: " + peerId
        );
    }

    @Test
    void receivesDiscoverAndSendsResponse() throws Exception {
        int port = availableUdpPort();
        InMemoryPeerDirectory directory = new InMemoryPeerDirectory();
        CountDownLatch started = new CountDownLatch(1);

        DiscoveryListener listener = createListener(
                createConfig(port), directory, started);

        try (ExecutorService executor = Executors.newSingleThreadExecutor();
             DatagramSocket sender = new DatagramSocket()) {

            Future<?> listenerTask = executor.submit(listener);

            try {
                assertListenerStarted(started);
                sender.setSoTimeout(2000);

                sendMessage(sender, port, new DiscoveryMessage(
                        DiscoveryMessage.Type.DISCOVER,
                        "remote-device",
                        "Remote Laptop",
                        45000
                ));

                DatagramPacket response = new DatagramPacket(
                        new byte[DiscoveryMessage.MAX_PACKET_SIZE],
                        DiscoveryMessage.MAX_PACKET_SIZE
                );

                sender.receive(response);

                Optional<DiscoveryMessage> decoded =
                        DiscoveryMessage.decode(
                                response.getData(),
                                response.getLength()
                        );

                assertEquals(
                        Optional.of(new DiscoveryMessage(
                                DiscoveryMessage.Type.DISCOVER_RESPONSE,
                                "local-device",
                                "Local Laptop",
                                37021
                        )),
                        decoded
                );

                Peer peer = directory.find("remote-device").orElseThrow();

                assertEquals("Remote Laptop", peer.deviceName());
                assertEquals(InetAddress.getLoopbackAddress(), peer.address());
                assertEquals(45000, peer.tcpPort());
                assertEquals(PeerStatus.ONLINE, peer.status());

            } finally {
                listener.stop();
                listenerTask.get(2, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void receivesDiscoverResponseWithoutSendingAnotherResponse()
            throws Exception {

        int port = availableUdpPort();
        InMemoryPeerDirectory directory = new InMemoryPeerDirectory();
        CountDownLatch started = new CountDownLatch(1);

        DiscoveryListener listener = createListener(
                createConfig(port), directory, started);

        try (ExecutorService executor = Executors.newSingleThreadExecutor();
             DatagramSocket sender = new DatagramSocket()) {

            Future<?> listenerTask = executor.submit(listener);

            try {
                assertListenerStarted(started);
                sender.setSoTimeout(500);

                sendMessage(sender, port, new DiscoveryMessage(
                        DiscoveryMessage.Type.DISCOVER_RESPONSE,
                        "remote-device",
                        "Remote Laptop",
                        45000
                ));

                awaitPeer(directory, "remote-device");

                assertThrows(SocketTimeoutException.class, () -> {
                    DatagramPacket unexpected = new DatagramPacket(
                            new byte[DiscoveryMessage.MAX_PACKET_SIZE],
                            DiscoveryMessage.MAX_PACKET_SIZE
                    );
                    sender.receive(unexpected);
                });

            } finally {
                listener.stop();
                listenerTask.get(2, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void ignoresItsOwnDiscoveryAnnouncement() throws Exception {
        int port = availableUdpPort();
        InMemoryPeerDirectory directory = new InMemoryPeerDirectory();
        CountDownLatch started = new CountDownLatch(1);

        DiscoveryListener listener = createListener(
                createConfig(port), directory, started);

        try (ExecutorService executor = Executors.newSingleThreadExecutor();
             DatagramSocket sender = new DatagramSocket()) {

            Future<?> listenerTask = executor.submit(listener);

            try {
                assertListenerStarted(started);
                sender.setSoTimeout(2000);

                sendMessage(sender, port, new DiscoveryMessage(
                        DiscoveryMessage.Type.DISCOVER,
                        "local-device",
                        "Local Laptop",
                        37021
                ));

                sendMessage(sender, port, new DiscoveryMessage(
                        DiscoveryMessage.Type.DISCOVER,
                        "remote-device",
                        "Remote Laptop",
                        45000
                ));

                DatagramPacket response = new DatagramPacket(
                        new byte[DiscoveryMessage.MAX_PACKET_SIZE],
                        DiscoveryMessage.MAX_PACKET_SIZE
                );

                sender.receive(response);

                assertTrue(directory.find("remote-device").isPresent());
                assertTrue(directory.find("local-device").isEmpty());

            } finally {
                listener.stop();
                listenerTask.get(2, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void ignoresInvalidPacketsAndContinuesReceiving() throws Exception {
        int port = availableUdpPort();
        InMemoryPeerDirectory directory = new InMemoryPeerDirectory();
        CountDownLatch started = new CountDownLatch(1);

        DiscoveryListener listener = createListener(
                createConfig(port), directory, started);

        try (ExecutorService executor = Executors.newSingleThreadExecutor();
             DatagramSocket sender = new DatagramSocket()) {

            Future<?> listenerTask = executor.submit(listener);

            try {
                assertListenerStarted(started);
                sender.setSoTimeout(2000);

                byte[] garbage = {
                        1, 2, 3, 4, 5, 6, 7, 8
                };

                sender.send(new DatagramPacket(
                        garbage,
                        garbage.length,
                        InetAddress.getLoopbackAddress(),
                        port
                ));

                sendMessage(sender, port, new DiscoveryMessage(
                        DiscoveryMessage.Type.DISCOVER,
                        "remote-device",
                        "Remote Laptop",
                        45000
                ));

                DatagramPacket response = new DatagramPacket(
                        new byte[DiscoveryMessage.MAX_PACKET_SIZE],
                        DiscoveryMessage.MAX_PACKET_SIZE
                );

                sender.receive(response);

                Optional<DiscoveryMessage> decoded =
                        DiscoveryMessage.decode(
                                response.getData(),
                                response.getLength()
                        );

                assertTrue(decoded.isPresent());
                assertEquals(
                        DiscoveryMessage.Type.DISCOVER_RESPONSE,
                        decoded.get().type()
                );

                assertTrue(directory.find("remote-device").isPresent());

            } finally {
                listener.stop();
                listenerTask.get(2, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void stopTerminatesTheReceiveLoop() throws Exception {
        int port = availableUdpPort();
        InMemoryPeerDirectory directory = new InMemoryPeerDirectory();
        CountDownLatch started = new CountDownLatch(1);

        DiscoveryListener listener = createListener(
                createConfig(port), directory, started);

        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {

            Future<?> listenerTask = executor.submit(listener);

            assertListenerStarted(started);

            listener.stop();

            assertDoesNotThrow(
                    () -> listenerTask.get(2, TimeUnit.SECONDS)
            );

            assertTrue(listenerTask.isDone());
        }
    }

    @Test
    void failsWithClearMessageWhenDiscoveryPortIsAlreadyInUse()
            throws Exception {

        int port = availableUdpPort();

        InMemoryPeerDirectory directory = new InMemoryPeerDirectory();

        try (DatagramSocket occupiedSocket = new DatagramSocket(port)) {

            DiscoveryListener listener = new DiscoveryListener(
                    createConfig(port),
                    directory
            );

            IllegalStateException exception = assertThrows(
                    IllegalStateException.class,
                    listener::run
            );

            assertTrue(
                    exception.getMessage().contains(String.valueOf(port)),
                    "Error message should contain the occupied UDP port"
            );

            assertNotNull(
                    exception.getCause(),
                    "Error should retain the original socket binding exception"
            );
        }
    }

    @Test
    void twoListenersDiscoverEachOtherAndIgnoreTheirOwnAnnouncements()
            throws Exception {

        int port = availableUdpPort();

        InMemoryPeerDirectory directoryA = new InMemoryPeerDirectory();
        InMemoryPeerDirectory directoryB = new InMemoryPeerDirectory();

        CountDownLatch startedA = new CountDownLatch(1);
        CountDownLatch startedB = new CountDownLatch(1);

        AppConfig configA = createConfig(
                "device-A", "Laptop A", port, 37021
        );

        AppConfig configB = createConfig(
                "device-B", "Laptop B", port, 37022
        );

        DiscoveryListener listenerA = createListener(
                configA, directoryA, startedA
        );

        DiscoveryListener listenerB = createListener(
                configB, directoryB, startedB
        );

        try (ExecutorService executor = Executors.newFixedThreadPool(2);
             DatagramSocket senderA = new DatagramSocket();
             DatagramSocket senderB = new DatagramSocket()) {

            Future<?> taskA = executor.submit(listenerA);
            Future<?> taskB = executor.submit(listenerB);

            try {
                assertListenerStarted(startedA);
                assertListenerStarted(startedB);

                senderA.setBroadcast(true);
                senderB.setBroadcast(true);

                // Device A announces itself. Device B should discover A.
                sendBroadcastMessage(senderA, port, new DiscoveryMessage(
                        DiscoveryMessage.Type.DISCOVER,
                        "device-A",
                        "Laptop A",
                        37021
                ));

                // Device B announces itself. Device A should discover B.
                sendBroadcastMessage(senderB, port, new DiscoveryMessage(
                        DiscoveryMessage.Type.DISCOVER,
                        "device-B",
                        "Laptop B",
                        37022
                ));

                awaitPeer(directoryA, "device-B");
                awaitPeer(directoryB, "device-A");

                Peer peerB = directoryA.find("device-B").orElseThrow();
                Peer peerA = directoryB.find("device-A").orElseThrow();

                assertEquals("Laptop B", peerB.deviceName());
                assertEquals(37022, peerB.tcpPort());
                assertEquals(PeerStatus.ONLINE, peerB.status());

                assertEquals("Laptop A", peerA.deviceName());
                assertEquals(37021, peerA.tcpPort());
                assertEquals(PeerStatus.ONLINE, peerA.status());

                // Each listener must ignore its own announcement.
                assertTrue(
                        directoryA.find("device-A").isEmpty(),
                        "Device A must not register itself"
                );

                assertTrue(
                        directoryB.find("device-B").isEmpty(),
                        "Device B must not register itself"
                );

            } finally {
                listenerA.stop();
                listenerB.stop();

                taskA.get(2, TimeUnit.SECONDS);
                taskB.get(2, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void stopDuringSocketInitializationClosesSocketWithoutStartingReceiveLoop()
            throws Exception {

        int port = availableUdpPort();

        InMemoryPeerDirectory directory = new InMemoryPeerDirectory();

        CountDownLatch socketInitialized = new CountDownLatch(1);
        CountDownLatch allowProviderToReturn = new CountDownLatch(1);

        AtomicReference<DatagramSocket> initializedSocket =
                new AtomicReference<>();

        DiscoveryListener listener = new DiscoveryListener(
                createConfig(port),
                directory,
                requestedPort -> {

                    DatagramSocket socket = new DatagramSocket(null);

                    try {
                        socket.setReuseAddress(true);
                        socket.bind(new InetSocketAddress(requestedPort));

                        initializedSocket.set(socket);
                        socketInitialized.countDown();

                        if (!allowProviderToReturn.await(
                                2, TimeUnit.SECONDS)) {
                            throw new IOException(
                                    "Timed out waiting to finish socket initialization"
                            );
                        }

                        return socket;

                    } catch (InterruptedException exception) {
                        socket.close();
                        Thread.currentThread().interrupt();

                        throw new IOException(
                                "Socket initialization interrupted",
                                exception
                        );

                    } catch (IOException | RuntimeException exception) {
                        socket.close();
                        throw exception;
                    }
                }
        );

        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {

            Future<?> listenerTask = executor.submit(listener);

            try {
                assertTrue(
                        socketInitialized.await(2, TimeUnit.SECONDS),
                        "Socket initialization did not start"
                );

                DatagramSocket socket = initializedSocket.get();

                assertNotNull(socket);
                assertFalse(socket.isClosed());

                // Stop while the socket provider has not returned yet.
                listener.stop();

                // Allow initialization to finish.
                allowProviderToReturn.countDown();

                assertDoesNotThrow(
                        () -> listenerTask.get(2, TimeUnit.SECONDS)
                );

                assertTrue(
                        socket.isClosed(),
                        "Socket must be closed when initialization finishes after stop()"
                );

                assertTrue(
                        directory.snapshot().isEmpty(),
                        "Receive loop must not process packets after stop()"
                );

            } finally {
                allowProviderToReturn.countDown();
                listener.stop();
            }
        }
    }
}
