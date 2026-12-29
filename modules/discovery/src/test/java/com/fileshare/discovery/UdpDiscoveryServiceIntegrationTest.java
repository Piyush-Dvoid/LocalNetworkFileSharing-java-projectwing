
package com.fileshare.discovery;

import com.fileshare.contracts.config.AppConfig;
import com.fileshare.contracts.model.PeerStatus;
import com.fileshare.contracts.port.TaskRunner;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.BindException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

class UdpDiscoveryServiceIntegrationTest {

    private final InetAddress loopback =
            InetAddress.getLoopbackAddress();

    private AppConfig config(String id, int udpPort, int tcpPort) {
        return new AppConfig(
                id,
                "Laptop " + id,
                udpPort,
                tcpPort,
                50,
                600,
                65536,
                Path.of("target", "downloads"),
                0
        );
    }

    @Test
    void twoServicesDiscoverExpireAndRecover() throws Exception {
        int port = availablePort();

        InetAddress firstAddress =
                InetAddress.getByName("127.0.0.1");
        InetAddress secondAddress =
                InetAddress.getByName("127.0.0.2");

        var aPeers = new InMemoryPeerDirectory();
        var bPeers = new InMemoryPeerDirectory();

        try (var runner = new TestRunner()) {
            var a = new UdpDiscoveryService(
                    config("a", port, 31001),
                    aPeers,
                    runner,
                    firstAddress,
                    List.of(secondAddress)
            );

            var b = new UdpDiscoveryService(
                    config("b", port, 31002),
                    bPeers,
                    runner,
                    secondAddress,
                    List.of(firstAddress)
            );

            try {
                a.start();
                b.start();

                await(() ->
                        online(aPeers, "b") &&
                        online(bPeers, "a"));

                assertEquals(
                        31002,
                        aPeers.find("b").orElseThrow().tcpPort()
                );

                assertEquals(
                        31001,
                        bPeers.find("a").orElseThrow().tcpPort()
                );

                assertEquals(
                        firstAddress,
                        bPeers.find("a").orElseThrow().address()
                );

                assertEquals(
                        secondAddress,
                        aPeers.find("b").orElseThrow().address()
                );

                assertEquals("Laptop b", aPeers.find("b").orElseThrow().deviceName());
                assertEquals("Laptop a", bPeers.find("a").orElseThrow().deviceName());

                assertTrue(aPeers.find("a").isEmpty());
                assertTrue(bPeers.find("b").isEmpty());

                a.stop();

                await(() -> bPeers.find("a")
                        .map(p -> p.status() == PeerStatus.OFFLINE)
                        .orElse(false));

                a.start();

                await(() ->
                        online(bPeers, "a") &&
                        online(aPeers, "b"));

            } finally {
                a.stop();
                b.stop();
            }
        }
    }

    @Test
    void malformedAndSelfPacketsDoNotStopListener()
            throws Exception {

        int port = availablePort();
        var peers = new InMemoryPeerDirectory();

        try (var runner = new TestRunner();
             var sender = new DatagramSocket(0, loopback)) {

            var service = new UdpDiscoveryService(
                    config("a", port, 31001),
                    peers,
                    runner,
                    loopback,
                    List.of()
            );

            try {
                service.start();

                send(sender, port, new byte[]{1, 2, 3});

                send(sender, port, new DiscoveryMessage(
                        DiscoveryMessage.Type.DISCOVER,
                        "a", "Self", 31001
                ).encode());

                send(sender, port, new DiscoveryMessage(
                        DiscoveryMessage.Type.DISCOVER_RESPONSE,
                        "b", "Other", 31002
                ).encode());

                await(() -> online(peers, "b"));

                assertEquals(1, peers.snapshot().size());
                assertTrue(peers.find("a").isEmpty());

            } finally {
                service.stop();
            }
        }
    }

    @Test
    void concurrentLifecycleReleasesSocket() throws Exception {
        int port = availablePort();

        try (var runner = new TestRunner()) {
            var service = new UdpDiscoveryService(
                    config("a", port, 31001),
                    new InMemoryPeerDirectory(),
                    runner,
                    loopback,
                    List.of()
            );

            var callers = java.util.concurrent.Executors
                    .newFixedThreadPool(4);

            try {
                List<Future<?>> tasks = new ArrayList<>();

                for (int i = 0; i < 20; i++) {
                    tasks.add(callers.submit(() -> {
                        service.start();
                        return null;
                    }));

                    tasks.add(callers.submit(service::stop));
                }

                for (Future<?> task : tasks) {
                    task.get(10, TimeUnit.SECONDS);
                }

            } finally {
                callers.shutdownNow();
                callers.awaitTermination(10, TimeUnit.SECONDS);
                service.stop();
            }

            assertPortReleased(port);
        }
    }

    @Test
    void failedStartupClosesSocketAndCancelsScheduledWork()
            throws Exception {

        int port = availablePort();

        try (var runner = new TestRunner()) {

            List<ScheduledFuture<?>> scheduled = new ArrayList<>();
            List<Future<?>> submitted = new ArrayList<>();

            TaskRunner rejecting = new TaskRunner() {

                private int schedules;

                @Override
                public Future<?> submit(Runnable task) {
                    Future<?> future = runner.submit(task);
                    submitted.add(future);
                    return future;
                }

                @Override
                public ScheduledFuture<?> scheduleAtFixedRate(
                        Runnable task,
                        long initial,
                        long period) {

                    if (++schedules == 2) {
                        throw new RejectedExecutionException(
                                "simulated scheduling failure"
                        );
                    }

                    ScheduledFuture<?> future =
                            runner.scheduleAtFixedRate(
                                    task, initial, period
                            );

                    scheduled.add(future);
                    return future;
                }

                @Override
                public void shutdown() {
                    runner.shutdown();
                }
            };

            var service = new UdpDiscoveryService(
                    config("a", port, 31001),
                    new InMemoryPeerDirectory(),
                    rejecting,
                    loopback,
                    List.of()
            );

            try {
                IOException failure = assertThrows(
                        IOException.class,
                        service::start
                );

                assertInstanceOf(
                        RejectedExecutionException.class,
                        failure.getCause()
                );

                assertEquals(1, scheduled.size());
                assertTrue(scheduled.get(0).isCancelled());

                assertEquals(1, submitted.size());
                assertTrue(submitted.get(0).isDone());

                assertPortReleased(port);

                assertDoesNotThrow(service::start);

            } finally {
                service.stop();
            }
        }
    }

    private static boolean online(
            InMemoryPeerDirectory peers, String id) {

        return peers.find(id)
                .map(p -> p.status() == PeerStatus.ONLINE)
                .orElse(false);
    }

    private void send(
            DatagramSocket sender,
            int port,
            byte[] bytes) throws IOException {

        sender.send(new DatagramPacket(
                bytes, bytes.length, loopback, port
        ));
    }

    private void assertPortReleased(int port) throws IOException, InterruptedException {
        // Cancellation marks a Future done before its worker necessarily exits.
        // A blocked UDP receive can therefore still be unwinding after close().
        // Require an exclusive rebind within a bounded interval, not an immediate one.
        long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
        while (true) {
            try (var rebound = new DatagramSocket(null)) {
                rebound.setReuseAddress(false);
                rebound.bind(new InetSocketAddress(loopback, port));
                assertEquals(port, rebound.getLocalPort());
                return;
            } catch (BindException busy) {
                if (System.nanoTime() >= deadline) {
                    throw new AssertionError("UDP port was not released: " + port, busy);
                }
                Thread.sleep(20);
            }
        }
    }

    private int availablePort() throws IOException {
        try (var socket = new DatagramSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static void await(BooleanSupplier condition)
            throws InterruptedException {

        long deadline = System.nanoTime()
                + Duration.ofSeconds(6).toNanos();

        while (!condition.getAsBoolean()
                && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }

        assertTrue(
                condition.getAsBoolean(),
                "Timed out waiting for discovery state"
        );
    }

    private static final class TestRunner
            implements TaskRunner, AutoCloseable {

        private final ScheduledThreadPoolExecutor pool =
                new ScheduledThreadPoolExecutor(8);

        TestRunner() {
            pool.setRemoveOnCancelPolicy(true);
        }

        @Override
        public Future<?> submit(Runnable task) {
            return pool.submit(task);
        }

        @Override
        public ScheduledFuture<?> scheduleAtFixedRate(
                Runnable task, long initial, long period) {

            return pool.scheduleAtFixedRate(
                    task, initial, period, TimeUnit.MILLISECONDS
            );
        }

        @Override
        public void shutdown() {
            pool.shutdownNow();
        }

        @Override
        public void close() {
            shutdown();
        }
    }
}
