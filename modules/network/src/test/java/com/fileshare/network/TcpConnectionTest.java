package com.fileshare.network;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fileshare.contracts.model.FileMetadata;
import com.fileshare.contracts.protocol.ProtocolException;
import com.fileshare.contracts.protocol.ProtocolMessage;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(10)
class TcpConnectionTest {

    private TcpConnection client;
    private TcpConnection server;
    private Socket accepted;

    @BeforeEach
    void open() throws IOException {
        InetAddress loopback = InetAddress.getLoopbackAddress();
        try (ServerSocket listener = new ServerSocket(0, 1, loopback)) {
            client = TcpConnection.connect(loopback, listener.getLocalPort(), 2000);
            accepted = listener.accept();
            server = TcpConnection.accept(accepted);
        }
    }

    @AfterEach
    void shutDown() {
        client.close();
        server.close();
    }

    @Test
    void connectFailsWhenNoServerIsListening() throws IOException {
        InetAddress loopback = InetAddress.getLoopbackAddress();
        int unusedPort;
        try (ServerSocket temporary = new ServerSocket(0, 1, loopback)) {
            unusedPort = temporary.getLocalPort();
        }

        assertThrows(ConnectException.class, () -> TcpConnection.connect(loopback, unusedPort, 500));
    }

    @Test
    void exchangesControlMessagesBothWays() throws Exception {
        ProtocolMessage request = ProtocolMessage.request(new FileMetadata("t-1", "a.txt", 3, "a".repeat(64)));
        client.send(request);
        assertEquals(request, server.receive());

        ProtocolMessage reply = ProtocolMessage.accept("t-1");
        server.send(reply);
        assertEquals(reply, client.receive());
    }

    @Test
    void exchangesThousandMessages() throws Exception {
        CompletableFuture<Void> echo = CompletableFuture.runAsync(() -> {
            try {
                for (int i = 0; i < 1000; i++) {
                    server.send(server.receive());
                }
            } catch (IOException | ProtocolException e) {
                throw new CompletionException(e);
            }
        });
        for (int i = 0; i < 1000; i++) {
            ProtocolMessage message = ProtocolMessage.accept("t-" + i);
            client.send(message);
            assertEquals(message, client.receive());
        }
        echo.get(2, TimeUnit.SECONDS);
    }

    @Test
    void closeFromAnotherThreadUnblocksReceive() throws Exception {
        CompletableFuture<Throwable> failure = new CompletableFuture<>();
        Thread reader = new Thread(() -> {
            try {
                server.receive();
                failure.complete(null);
            } catch (Throwable e) {
                failure.complete(e);
            }
        });
        reader.start();
        Thread.sleep(200);
        server.close();
        assertInstanceOf(IOException.class, failure.get(2, TimeUnit.SECONDS));
    }

    @Test
    void phaseDeadlineIsNotCutShortByInactivityTimeout() throws Exception {
        client.setReadTimeout(100);
        client.setPhaseDeadlines(2000, 2000);
        client.send(request());
        CompletableFuture<Void> reply = CompletableFuture.runAsync(() -> {
            try {
                Thread.sleep(400);
                server.send(ProtocolMessage.accept("t-1"));
            } catch (IOException | InterruptedException e) {
                throw new CompletionException(e);
            }
        });
        assertEquals(ProtocolMessage.accept("t-1"), client.receive());
        reply.get(2, TimeUnit.SECONDS);
    }

    @Test
    void phaseDeadlineIsNotExtendedByTricklingData() throws Exception {
        client.setPhaseDeadlines(300, 300);
        client.send(request());
        CompletableFuture<Void> trickle = CompletableFuture.runAsync(() -> {
            try {
                OutputStream raw = server.rawOutput();
                // A frame that claims 1000 bytes and arrives one byte at a time.
                raw.write(new byte[] {0, 0, 3, (byte) 0xE8});
                for (int i = 0; i < 100; i++) {
                    raw.write(1);
                    raw.flush();
                    Thread.sleep(50);
                }
            } catch (IOException | InterruptedException e) {
                // Expected once the client gives up and closes.
            }
        });
        assertThrows(SocketTimeoutException.class, () -> client.receive());
        assertTrue(client.isClosed());
        trickle.get(8, TimeUnit.SECONDS);
    }

    private static ProtocolMessage request() {
        return ProtocolMessage.request(new FileMetadata("t-1", "a.txt", 3, "a".repeat(64)));
    }

    @Test
    void controlDecoderDoesNotConsumeSurroundingRawBytes() throws Exception {
        ProtocolMessage accept = ProtocolMessage.accept("t-1");
        byte[] data = {1, 2, 3};
        client.send(accept);
        client.rawOutput().write(data);
        client.rawOutput().flush();
        client.send(accept);

        assertEquals(accept, server.receive());
        assertArrayEquals(data, server.rawInput().readNBytes(data.length));
        assertEquals(accept, server.receive());
    }

    @Test
    void malformedFrameClosesConnection() throws IOException {
        client.rawOutput().write(new byte[] {0, 0, 0, 0});
        client.rawOutput().flush();
        assertThrows(ProtocolException.class, () -> server.receive());
        assertTrue(server.isClosed());
    }

    @Test
    void garbageFrameClosesConnection() throws IOException {
        client.rawOutput().write(new byte[] {0, 0, 0, 1, 0});
        client.rawOutput().flush();

        assertThrows(ProtocolException.class, () -> server.receive());
        assertTrue(server.isClosed());
        assertTrue(accepted.isClosed());
    }

    @Test
    void oversizedFrameLengthClosesConnection() throws IOException {
        // 65,537 bytes: one byte above MAX_FRAME_BYTES.
        client.rawOutput().write(new byte[] {0, 1, 0, 1});
        client.rawOutput().flush();

        assertThrows(ProtocolException.class, () -> server.receive());
        assertTrue(server.isClosed());
        assertTrue(accepted.isClosed());
    }
    @Test
    void receiveFailsAfterPeerCloses() {
        client.close();
        assertThrows(EOFException.class, () -> server.receive());
        assertTrue(server.isClosed());
    }

    @Test
    void exchangesRawBytesBothWays() throws IOException {
        byte[] ping = {1, 2, 3};
        client.rawOutput().write(ping);
        client.rawOutput().flush();
        assertArrayEquals(ping, server.rawInput().readNBytes(ping.length));

        byte[] pong = {4, 5};
        server.rawOutput().write(pong);
        server.rawOutput().flush();
        assertArrayEquals(pong, client.rawInput().readNBytes(pong.length));
    }

    @Test
    void closeUnblocksPendingRead() throws Exception {
        CompletableFuture<Integer> pending = CompletableFuture.supplyAsync(() -> {
            try {
                return server.rawInput().read();
            } catch (IOException e) {
                return -1;
            }
        });
        Thread.sleep(200);
        server.close();
        assertEquals(-1, pending.get(2, TimeUnit.SECONDS));
    }

    @Test
    void receiveTimesOutAndClosesConnection() throws IOException {
        server.setReadTimeout(100);

        assertThrows(SocketTimeoutException.class, () -> server.receive());
        assertTrue(server.isClosed());
        assertTrue(accepted.isClosed());
    }
    @Test
    void readTimesOut() throws IOException {
        server.setReadTimeout(100);
        assertThrows(SocketTimeoutException.class, () -> server.rawInput().read());
    }

    @Test
    void closeIsIdempotentAndReleasesSocket() {
        server.close();
        server.close();
        assertTrue(server.isClosed());
        assertTrue(accepted.isClosed());
        assertThrows(IOException.class, () -> server.rawInput());
    }
    @Test
    void receiveFailsAfterPeerClosesMidFrame() throws IOException {
        client.rawOutput().write(new byte[] {0, 0, 0, 10, 1, 2});
        client.rawOutput().flush();
        client.close();

        assertThrows(ProtocolException.class, () -> server.receive());
        assertTrue(server.isClosed());
    }

}
