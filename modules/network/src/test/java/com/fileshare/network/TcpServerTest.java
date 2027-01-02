package com.fileshare.network;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fileshare.contracts.port.PeerConnection;
import com.fileshare.contracts.port.TaskRunner;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.ScheduledFuture;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(15)
class TcpServerTest {

    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final TaskRunner runner = new TaskRunner() {
        @Override
        public Future<?> submit(Runnable task) {
            return pool.submit(task);
        }

        @Override
        public ScheduledFuture<?> scheduleAtFixedRate(Runnable task, long initialDelayMs, long periodMs) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void shutdown() {
            pool.shutdownNow();
        }
    };
    private final TcpServer server = new TcpServer(0, runner);

    private final Consumer<PeerConnection> echo = connection -> {
        try {
            connection.rawOutput().write(connection.rawInput().read());
            connection.rawOutput().flush();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    };

    @AfterEach
    void shutDown() {
        server.stop();
        runner.shutdown();
    }

    private TcpConnection connect() throws IOException {
        return TcpConnection.connect(InetAddress.getLoopbackAddress(), server.boundPort(), 2000);
    }

    private static void assertEchoes(TcpConnection client, int value) throws IOException {
        client.rawOutput().write(value);
        client.rawOutput().flush();
        assertEquals(value, client.rawInput().read());
    }

    @Test
    void servesTwentyClientsAtOnce() throws IOException {
        server.start(echo);
        List<TcpConnection> clients = new ArrayList<>();
        try {
            for (int i = 0; i < 20; i++) {
                clients.add(connect());
            }
            // Reverse order: a serial server would stall on the last client.
            for (int i = 19; i >= 0; i--) {
                assertEchoes(clients.get(i), i);
            }
        } finally {
            clients.forEach(TcpConnection::close);
        }
    }

    @Test
    void stopReleasesPortForRestart() throws IOException {
        server.start(echo);
        int port = server.boundPort();
        server.stop();

        TcpServer second = new TcpServer(port, runner);
        second.start(echo);
        second.stop();
    }

    @Test
    void reportsPortInUse() throws IOException {
        server.start(echo);
        TcpServer second = new TcpServer(server.boundPort(), runner);
        assertThrows(IOException.class, () -> second.start(echo));
    }

    @Test
    void keepsServingAfterClientDisconnects() throws IOException {
        server.start(echo);

        try (TcpConnection badClient = connect()) {
            badClient.close();
        }

        try (TcpConnection healthyClient = connect()) {
            assertEchoes(healthyClient, 42);
        }
    }
    @Test
    void keepsAcceptingAfterHandlerFails() throws IOException {
        server.start(connection -> {
            throw new IllegalStateException("boom");
        });
        for (int i = 0; i < 2; i++) {
            try (TcpConnection client = connect()) {
                assertEquals(-1, client.rawInput().read());
            }
        }
    }

    @Test
    void boundsRetainedSocketsDuringConnectionFloodAndReleasesThem() throws Exception {
        ExecutorService acceptExecutor = Executors.newSingleThreadExecutor();
        ThreadPoolExecutor handlers = new ThreadPoolExecutor(
                1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(2));
        AtomicInteger submissions = new AtomicInteger();
        TaskRunner boundedRunner = new TaskRunner() {
            @Override
            public Future<?> submit(Runnable task) {
                return submissions.getAndIncrement() == 0
                        ? acceptExecutor.submit(task) : handlers.submit(task);
            }
            @Override
            public ScheduledFuture<?> scheduleAtFixedRate(
                    Runnable task, long initialDelayMs, long periodMs) {
                throw new UnsupportedOperationException();
            }
            @Override
            public void shutdown() {
                acceptExecutor.shutdownNow();
                handlers.shutdownNow();
            }
        };
        TcpServer floodServer = new TcpServer(0, boundedRunner);
        CountDownLatch handlerStarted = new CountDownLatch(1);
        CountDownLatch releaseHandlers = new CountDownLatch(1);
        List<Socket> clients = new ArrayList<>();
        try {
            floodServer.start(connection -> {
                handlerStarted.countDown();
                try { releaseHandlers.await(); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            });
            for (int i = 0; i < 20; i++) {
                clients.add(new Socket(InetAddress.getLoopbackAddress(), floodServer.boundPort()));
            }
            assertTrue(handlerStarted.await(2, TimeUnit.SECONDS));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (floodServer.activeConnectionCount() < 3 && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertEquals(3, floodServer.activeConnectionCount(),
                    "Only one running and two queued handlers should retain sockets");
        } finally {
            clients.forEach(client -> {
                try { client.close(); } catch (IOException ignored) { }
            });
            releaseHandlers.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (floodServer.activeConnectionCount() != 0 && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertEquals(0, floodServer.activeConnectionCount());
            floodServer.stop();
            boundedRunner.shutdown();
        }
    }
    @Test
    void stopClosesActiveClientConnections() throws Exception {
        CountDownLatch handlerStarted = new CountDownLatch(1);
        CountDownLatch releaseHandler = new CountDownLatch(1);
        AtomicReference<TcpConnection> active = new AtomicReference<>();

        server.start(connection -> {
            active.set((TcpConnection) connection);
            handlerStarted.countDown();
            try {
                releaseHandler.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });

        try (TcpConnection client = connect()) {
            assertTrue(handlerStarted.await(2, TimeUnit.SECONDS));
            server.stop();
            assertTrue(active.get().isClosed(),
                    "Server stop should close active client connections");
            assertEquals(0, server.activeConnectionCount(),
                    "Server stop should release retained connection references");
        } finally {
            releaseHandler.countDown();
        }
    }
    @Test
    void stopClosesConnectionsWithQueuedHandlers() throws Exception {
        ExecutorService acceptExecutor = Executors.newSingleThreadExecutor();
        AtomicInteger submissions = new AtomicInteger();
        AtomicReference<FutureTask<Void>> queuedHandler = new AtomicReference<>();
        CountDownLatch handlerQueued = new CountDownLatch(1);

        TaskRunner controlledRunner = new TaskRunner() {
            @Override
            public Future<?> submit(Runnable task) {
                if (submissions.getAndIncrement() == 0) {
                    return acceptExecutor.submit(task);
                }
                FutureTask<Void> queued = new FutureTask<>(task, null);
                queuedHandler.set(queued);
                handlerQueued.countDown();
                return queued;
            }

            @Override
            public ScheduledFuture<?> scheduleAtFixedRate(
                    Runnable task, long initialDelayMs, long periodMs) {
                throw new UnsupportedOperationException();
            }

            @Override
            public void shutdown() {
                acceptExecutor.shutdownNow();
            }
        };

        TcpServer queuedServer = new TcpServer(0, controlledRunner);
        try {
            queuedServer.start(connection -> {
                throw new AssertionError("Queued handler must not execute");
            });

            try (TcpConnection client = TcpConnection.connect(
                    InetAddress.getLoopbackAddress(), queuedServer.boundPort(), 2000)) {
                assertTrue(handlerQueued.await(2, TimeUnit.SECONDS));
                assertTrue(queuedHandler.get() != null);
                assertTrue(!queuedHandler.get().isDone());

                queuedServer.stop();

                assertEquals(-1, client.rawInput().read(),
                        "Server shutdown should close a queued connection");
                assertTrue(!queuedHandler.get().isDone(),
                        "Queued handler should not have started");
            }
        } finally {
            queuedServer.stop();
            controlledRunner.shutdown();
        }
    }
}
