package com.fileshare.discovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fileshare.contracts.config.AppConfig;
import com.fileshare.contracts.model.Peer;
import com.fileshare.contracts.model.PeerStatus;
import com.fileshare.contracts.port.TaskRunner;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class UdpDiscoveryServiceTest {

    @Test
    void startAndStopCanBeRepeatedSafely() throws Exception {
        int port = freePort();
        TestTaskRunner runner = new TestTaskRunner();
        UdpDiscoveryService service = new UdpDiscoveryService(
                config(port, 200, 50), new InMemoryPeerDirectory(), runner);

        var listenerField = UdpDiscoveryService.class.getDeclaredField("listener");
        listenerField.setAccessible(true);

        try {
            for (int i = 0; i < 50; i++) {
                service.start();
                service.start();
                DiscoveryListener listener = (DiscoveryListener) listenerField.get(service);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (listener.activeSocket() == null && System.nanoTime() < deadline) {
                    Thread.sleep(10);
                }
                DatagramSocket socket = listener.activeSocket();
                org.junit.jupiter.api.Assertions.assertNotNull(socket, "Listener did not bind");
                int count = runner.scheduled.size();
                assertEquals((i + 1) * 2, count);

                service.stop();
                service.stop();
                assertTrue(socket.isClosed(), "Listener socket must close");
                assertTrue(runner.scheduled.get(count - 1).isCancelled());
                assertTrue(runner.scheduled.get(count - 2).isCancelled());
            }
        } finally {
            service.stop();
            runner.shutdown();
        }
    }
    @Test
    void sweeperMarksStalePeersOffline() throws Exception {
        int port = freePort();
        InMemoryPeerDirectory directory = new InMemoryPeerDirectory();
        directory.upsert(new Peer(
                "stale-peer",
                "Stale Peer",
                InetAddress.getLoopbackAddress(),
                37021,
                Instant.now().minusSeconds(10),
                PeerStatus.ONLINE
        ));

        TestTaskRunner runner = new TestTaskRunner();

        try {
            UdpDiscoveryService service =
                    new UdpDiscoveryService(config(port, 200, 50), directory, runner);

            service.start();

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (directory.find("stale-peer").orElseThrow().status() != PeerStatus.OFFLINE
                    && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }

            assertEquals(
                    PeerStatus.OFFLINE,
                    directory.find("stale-peer").orElseThrow().status()
            );

            service.stop();
        } finally {
            runner.shutdown();
        }
    }

    @Test
    void twoServicesDiscoverEachOtherAndMarkStoppedPeerOffline() throws Exception {
        int port = freePort();
        InetAddress firstAddress = InetAddress.getByName("127.0.0.1");
        InetAddress secondAddress = InetAddress.getByName("127.0.0.2");

        AppConfig firstConfig = new AppConfig(
                "device-a", "Device A", port, 37021, 50, 600,
                1024, Path.of("target", "downloads"), 1_000_000);

        AppConfig secondConfig = new AppConfig(
                "device-b", "Device B", port, 37022, 50, 600,
                1024, Path.of("target", "downloads"), 1_000_000);

        InMemoryPeerDirectory firstDirectory = new InMemoryPeerDirectory();
        InMemoryPeerDirectory secondDirectory = new InMemoryPeerDirectory();

        TestTaskRunner firstRunner = new TestTaskRunner();
        TestTaskRunner secondRunner = new TestTaskRunner();

        UdpDiscoveryService firstService = new UdpDiscoveryService(
                firstConfig, firstDirectory, firstRunner,
                firstAddress, java.util.List.of(secondAddress));

        UdpDiscoveryService secondService = new UdpDiscoveryService(
                secondConfig, secondDirectory, secondRunner,
                secondAddress, java.util.List.of(firstAddress));

        try {
            firstService.start();
            secondService.start();

            long discoveryDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);

            while ((!firstDirectory.find("device-b").isPresent()
                    || !secondDirectory.find("device-a").isPresent())
                    && System.nanoTime() < discoveryDeadline) {
                Thread.sleep(20);
            }

            assertEquals(PeerStatus.ONLINE,
                    firstDirectory.find("device-b").orElseThrow().status());
            assertEquals(PeerStatus.ONLINE,
                    secondDirectory.find("device-a").orElseThrow().status());

            secondService.stop();

            long offlineDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);

            while (firstDirectory.find("device-b").orElseThrow().status()
                    != PeerStatus.OFFLINE
                    && System.nanoTime() < offlineDeadline) {
                Thread.sleep(20);
            }

            assertEquals(PeerStatus.OFFLINE,
                    firstDirectory.find("device-b").orElseThrow().status());
        } finally {
            firstService.stop();
            secondService.stop();
            firstRunner.shutdown();
            secondRunner.shutdown();
        }
    }
    @Test
    void occupiedPortFailsStartup() throws Exception {
        try (DatagramSocket occupied = new DatagramSocket(null)) {
            occupied.setReuseAddress(false);
            occupied.bind(new java.net.InetSocketAddress(0));
            TestTaskRunner runner = new TestTaskRunner();
            UdpDiscoveryService service = new UdpDiscoveryService(
                    config(occupied.getLocalPort(), 1000, 100),
                    new InMemoryPeerDirectory(), runner);
            try {
                org.junit.jupiter.api.Assertions.assertThrows(
                        java.io.IOException.class, service::start);
                assertTrue(runner.scheduled.isEmpty());
            } finally {
                service.stop();
                runner.shutdown();
            }
        }
    }

    @Test
    void sendsInitialDiscoverAfterStartup() throws Exception {
        InetAddress local = InetAddress.getByName("127.0.0.1");
        InetAddress remote = InetAddress.getByName("127.0.0.2");
        int port = freePort();
        try (DatagramSocket receiver = new DatagramSocket(null)) {
            receiver.bind(new java.net.InetSocketAddress(remote, port));
            receiver.setSoTimeout(3000);
            TestTaskRunner runner = new TestTaskRunner();
            UdpDiscoveryService service = new UdpDiscoveryService(
                    config(port, 10000, 5000), new InMemoryPeerDirectory(),
                    runner, local, java.util.List.of(remote));
            try {
                service.start();
                byte[] buffer = new byte[DiscoveryMessage.MAX_PACKET_SIZE + 1];
                java.net.DatagramPacket packet =
                        new java.net.DatagramPacket(buffer, buffer.length);
                receiver.receive(packet);
                DiscoveryMessage message = DiscoveryMessage.decode(
                        packet.getData(), packet.getLength()).orElseThrow();
                assertEquals(DiscoveryMessage.Type.DISCOVER, message.type());
                assertEquals("test-device", message.deviceId());
            } finally {
                service.stop();
                runner.shutdown();
            }
        }
    }

    private static int freePort() throws Exception {
        try (DatagramSocket socket = new DatagramSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static AppConfig config(int port, long timeout, long interval) {
        return new AppConfig(
                "test-device",
                "Test Device",
                port,
                37021,
                interval,
                timeout,
                1024,
                Path.of("target", "downloads"),
                1_000_000
        );
    }

    private static final class TestTaskRunner implements TaskRunner {
        private final java.util.List<ScheduledFuture<?>> scheduled = new java.util.ArrayList<>();
        private final ScheduledExecutorService executor =
                Executors.newScheduledThreadPool(2);

        @Override
        public Future<?> submit(Runnable task) {
            return executor.submit(task);
        }

        @Override
        public ScheduledFuture<?> scheduleAtFixedRate(
                Runnable task, long initialDelayMs, long periodMs) {
            ScheduledFuture<?> future = executor.scheduleAtFixedRate(
                    task, initialDelayMs, periodMs, TimeUnit.MILLISECONDS);
            scheduled.add(future);
            return future;
        }

        @Override
        public void shutdown() {
            executor.shutdownNow();
        }
    }
}

