package com.fileshare.network;

import com.fileshare.contracts.port.PeerConnection;
import com.fileshare.contracts.protocol.MessageType;
import com.fileshare.contracts.protocol.ProtocolException;
import com.fileshare.contracts.protocol.ProtocolMessage;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.concurrent.TimeUnit;

/**
 * A {@link PeerConnection} over a real TCP socket.
 *
 * <p>Control frames and raw bytes share one input and one output stream. Any failed
 * send or receive closes the connection.
 *
 * <p>Two kinds of timeout (docs/protocol.md section 9):
 * <ul>
 *   <li>Inactivity: {@code SO_TIMEOUT}, the longest silence allowed during one read.</li>
 *   <li>Phase deadline: total time for the reply to {@code TRANSFER_REQUEST} (60 s) or
 *       {@code TRANSFER_COMPLETE} (120 s). It starts when that message is sent, replaces
 *       the inactivity timeout for the next {@link #receive()}, and is not extended by
 *       partial data.</li>
 * </ul>
 *
 * <p>Follow-up: these values are the protocol defaults but are not yet configurable
 * through {@code AppConfig}. The write inactivity timeout is deferred to #21.
 */
public class TcpConnection implements PeerConnection {

    private static final int DEFAULT_INACTIVITY_TIMEOUT_MS = 30_000;
    private static final int ACCEPTANCE_DEADLINE_MS = 60_000;
    private static final int VERIFICATION_DEADLINE_MS = 120_000;

    private final Socket socket;
    private final DataInputStream in;
    private final DataOutputStream out;

    private volatile int inactivityTimeoutMs = DEFAULT_INACTIVITY_TIMEOUT_MS;
    private int acceptanceDeadlineMs = ACCEPTANCE_DEADLINE_MS;
    private int verificationDeadlineMs = VERIFICATION_DEADLINE_MS;
    /** System.nanoTime() value by which the next message must have arrived, or null. */
    private volatile Long replyDeadline;
    /** Deadline of the receive() in progress, or null. Guarded by {@code in}. */
    private Long activeDeadline;

    private TcpConnection(Socket socket) throws IOException {
        this.socket = socket;
        socket.setSoTimeout(DEFAULT_INACTIVITY_TIMEOUT_MS);
        this.in = new DataInputStream(new BufferedInputStream(new DeadlineInputStream(socket.getInputStream())));
        this.out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
    }

    /** Opens an outgoing connection with a connect timeout. */
    public static TcpConnection connect(InetAddress address, int port, int timeoutMs) throws IOException {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(address, port), timeoutMs);
            return new TcpConnection(socket);
        } catch (IOException | RuntimeException e) {
            socket.close();
            throw e;
        }
    }

    /** Wraps an accepted socket. The connection takes ownership of it. */
    public static TcpConnection accept(Socket socket) throws IOException {
        try {
            return new TcpConnection(socket);
        } catch (IOException | RuntimeException e) {
            socket.close();
            throw e;
        }
    }

    /** Sets the read inactivity timeout; 0 waits forever. Does not change the phase deadlines. */
    public void setReadTimeout(int timeoutMs) throws IOException {
        socket.setSoTimeout(timeoutMs);
        inactivityTimeoutMs = timeoutMs;
    }

    /** Shortens the phase deadlines in tests. */
    void setPhaseDeadlines(int acceptanceMs, int verificationMs) {
        acceptanceDeadlineMs = acceptanceMs;
        verificationDeadlineMs = verificationMs;
    }

    @Override
    public void send(ProtocolMessage message) throws IOException {
        synchronized (out) {
            try {
                ProtocolCodec.write(out, message);
                out.flush();
                if (message.type() == MessageType.TRANSFER_REQUEST) {
                    replyDeadline = deadlineAfter(acceptanceDeadlineMs);
                } else if (message.type() == MessageType.TRANSFER_COMPLETE) {
                    replyDeadline = deadlineAfter(verificationDeadlineMs);
                }
            } catch (ProtocolException e) {
                close();
                throw new IOException("Cannot send invalid message", e);
            } catch (IOException e) {
                close();
                throw e;
            }
        }
    }

    @Override
    public ProtocolMessage receive() throws IOException, ProtocolException {
        synchronized (in) {
            activeDeadline = replyDeadline;
            replyDeadline = null;
            try {
                return ProtocolCodec.read(in);
            } catch (SocketTimeoutException e) {
                close();
                SocketTimeoutException clear = new SocketTimeoutException("Timed out waiting for a message");
                clear.initCause(e);
                throw clear;
            } catch (EOFException e) {
                close();
                EOFException clear = new EOFException("Peer closed the connection");
                clear.initCause(e);
                throw clear;
            } catch (IOException | ProtocolException e) {
                close();
                throw e;
            } finally {
                endDeadline();
            }
        }
    }

    @Override
    public boolean awaitIncoming(int timeoutMs) throws IOException {
        if (timeoutMs <= 0) {
            throw new IllegalArgumentException("timeoutMs must be positive");
        }
        synchronized (in) {
            ensureOpen();
            socket.setSoTimeout(timeoutMs);
            try {
                in.mark(1);
                if (in.read() >= 0) {
                    in.reset();
                }
                return true;
            } catch (SocketTimeoutException e) {
                return false;
            } finally {
                if (!socket.isClosed()) {
                    socket.setSoTimeout(inactivityTimeoutMs);
                }
            }
        }
    }

    @Override
    public InputStream rawInput() throws IOException {
        ensureOpen();
        return in;
    }

    @Override
    public OutputStream rawOutput() throws IOException {
        ensureOpen();
        return out;
    }

    @Override
    public String remoteDescription() {
        return String.valueOf(socket.getRemoteSocketAddress());
    }

    public boolean isClosed() {
        return socket.isClosed();
    }

    /** Idempotent. Unblocks pending reads and writes. Does not flush, so it cannot block on a slow peer. */
    @Override
    public void close() {
        try {
            socket.close();
        } catch (IOException ignored) {
            // Nothing useful can be done if closing fails.
        }
    }

    private static long deadlineAfter(int timeoutMs) {
        return System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
    }

    /** Restores the inactivity timeout after a receive() that had a deadline. */
    private void endDeadline() {
        if (activeDeadline == null) {
            return;
        }
        activeDeadline = null;
        try {
            socket.setSoTimeout(inactivityTimeoutMs);
        } catch (IOException e) {
            close();
        }
    }

    private void ensureOpen() throws IOException {
        if (socket.isClosed()) {
            throw new IOException("Connection is closed");
        }
    }

    /** Before each socket read, limits SO_TIMEOUT to the time left until the active deadline. */
    private final class DeadlineInputStream extends FilterInputStream {

        private DeadlineInputStream(InputStream source) {
            super(source);
        }

        @Override
        public int read() throws IOException {
            applyDeadline();
            return super.read();
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            applyDeadline();
            return super.read(buffer, offset, length);
        }

        private void applyDeadline() throws IOException {
            if (activeDeadline == null) {
                return;
            }
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(activeDeadline - System.nanoTime());
            if (remainingMs <= 0) {
                throw new SocketTimeoutException("Phase deadline expired");
            }
            socket.setSoTimeout((int) remainingMs);
        }
    }
}
