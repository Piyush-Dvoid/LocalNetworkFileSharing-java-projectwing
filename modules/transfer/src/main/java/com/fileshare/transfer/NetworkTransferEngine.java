package com.fileshare.transfer;

import com.fileshare.contracts.config.AppConfig;
import com.fileshare.contracts.model.FileMetadata;
import com.fileshare.contracts.model.Peer;
import com.fileshare.contracts.model.TransferDirection;
import com.fileshare.contracts.model.TransferSession;
import com.fileshare.contracts.model.TransferStatus;
import com.fileshare.contracts.port.ApprovalDecision;
import com.fileshare.contracts.port.FileService;
import com.fileshare.contracts.port.IncomingRequestHandler;
import com.fileshare.contracts.port.PeerConnection;
import com.fileshare.contracts.port.TaskRunner;
import com.fileshare.contracts.port.TransferEngine;
import com.fileshare.contracts.port.TransferStore;
import com.fileshare.contracts.port.TransferTransport;
import com.fileshare.contracts.protocol.MessageType;
import com.fileshare.contracts.protocol.ProtocolException;
import com.fileshare.contracts.protocol.ProtocolMessage;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * REAL backend ("network"). Outgoing: describe the file, connect, send TRANSFER_REQUEST, wait for the decision, run an
 * {@link UploadTask}. Incoming: validate the request, ask the {@link IncomingRequestHandler}, reply ACCEPT/REJECT, run
 * a {@link DownloadTask}. Select with {@code backend.engine=network}.
 */
public class NetworkTransferEngine implements TransferEngine {

    /** Returns usable disk space in bytes for the given destination directory. */
    @FunctionalInterface
    interface FreeSpaceSupplier {
        long usableSpaceBytes(Path directory) throws IOException;
    }

    private static final int CONNECT_TIMEOUT_MS = 5_000;
    /** Just under the sender's 60 s deadline, so that our TRANSFER_REJECT still reaches it. */
    static final long DEFAULT_APPROVAL_TIMEOUT_MS = 55_000;

    private static final String UNHASHED = "0".repeat(64);
    private static final int APPROVAL_POLL_MS = 100;

    private final AppConfig config;
    private final TaskRunner executor;
    private final TransferStore store;
    private final FileService files;
    private final TransferTransport transport;
    private final long approvalTimeoutMs;
    private final long maxFileSizeBytes;
    private final FreeSpaceSupplier freeSpaceSupplier;
    private final Map<String, Active> active = new ConcurrentHashMap<>();
    private volatile IncomingRequestHandler handler =
            (file, sender) -> ApprovalDecision.reject("No handler installed");

    public NetworkTransferEngine(AppConfig config, TaskRunner executor, TransferStore store, FileService files,
                                 TransferTransport transport) {
        this(config, executor, store, files, transport, DEFAULT_APPROVAL_TIMEOUT_MS);
    }

    public NetworkTransferEngine(AppConfig config, TaskRunner executor, TransferStore store, FileService files,
                                 TransferTransport transport, long approvalTimeoutMs) {
        this(config, executor, store, files, transport, approvalTimeoutMs,
                Objects.requireNonNull(config, "config").maxFileSizeBytes(),
                NetworkTransferEngine::usableSpace);
    }

    NetworkTransferEngine(AppConfig config, TaskRunner executor, TransferStore store, FileService files,
                          TransferTransport transport, long approvalTimeoutMs,
                          long maxFileSizeBytes, FreeSpaceSupplier freeSpaceSupplier) {
        if (approvalTimeoutMs <= 0) {
            throw new IllegalArgumentException("approvalTimeoutMs must be positive");
        }
        if (maxFileSizeBytes < 0) {
            throw new IllegalArgumentException("maxFileSizeBytes must be non-negative");
        }
        this.config = Objects.requireNonNull(config, "config");
        this.executor = Objects.requireNonNull(executor, "executor");
        this.store = Objects.requireNonNull(store, "store");
        this.files = Objects.requireNonNull(files, "files");
        this.transport = Objects.requireNonNull(transport, "transport");
        this.approvalTimeoutMs = approvalTimeoutMs;
        this.maxFileSizeBytes = maxFileSizeBytes;
        this.freeSpaceSupplier = Objects.requireNonNull(freeSpaceSupplier, "freeSpaceSupplier");
    }

    private static long usableSpace(Path directory) throws IOException {
        return Files.getFileStore(directory).getUsableSpace();
    }

    @Override
    public void start() throws IOException {
        transport.start(this::handleIncoming);
    }

    @Override
    public void stop() {
        // Cancel first: stopping the transport closes connections, which would record FAILED instead.
        active.keySet().forEach(this::cancel);
        transport.stop();
    }

    @Override
    public void setIncomingRequestHandler(IncomingRequestHandler newHandler) {
        this.handler = newHandler;
    }

    @Override
    public TransferSession send(Peer peer, Path file) throws IOException {
        if (!Files.isRegularFile(file)) {
            throw new NoSuchFileException(file.toString(), null, "Not a readable file");
        }
        // Hashing reads the whole file, so it happens on the worker. Until then the session's hash is a placeholder.
        FileMetadata metadata = new FileMetadata(UUID.randomUUID().toString(), file.getFileName().toString(),
                Files.size(file), UNHASHED);
        TransferSession session = new TransferSession(metadata, peer, TransferDirection.UPLOAD);
        Active transfer = new Active(session);
        active.put(session.transferId(), transfer);
        try {
            store.register(session);
            transfer.task = executor.submit(() -> upload(transfer, peer, file));
        } catch (RuntimeException e) {
            active.remove(session.transferId());
            fail(session, "Could not start transfer: " + e.getMessage());
        }
        return session;
    }

    @Override
    public void cancel(String transferId) {
        Active transfer = active.get(transferId);
        if (transfer == null || transfer.session.status().isTerminal()) {
            return;
        }
        synchronized (transfer) {
            transfer.cancelled = true;
            if (transfer.decisionPending) {
                // A framed CANCEL is only legal before ACCEPT/REJECT (protocol section 5).
                trySend(transfer.connection, ProtocolMessage.cancel(transferId, "Cancelled by user"));
                transfer.decisionPending = false;
            }
        }
        store.transition(transfer.session, TransferStatus.CANCELLED);
        if (transfer.connection != null) {
            transfer.connection.close();
        }
        if (transfer.task != null) {
            transfer.task.cancel(true);
        }
        if (transfer.session.direction() == TransferDirection.UPLOAD) {
            // A task cancelled before it started never reaches its own cleanup.
            active.remove(transferId, transfer);
        }
    }

    private void upload(Active transfer, Peer peer, Path file) {
        TransferSession session = transfer.session;
        try {
            synchronized (session) {
                if (session.status() == TransferStatus.PENDING) {
                    session.setMessage("Preparing/Hashing");
                }
            }
            if (!store.transition(session, TransferStatus.CONNECTING)) {
                synchronized (session) {
                    if ("Preparing/Hashing".equals(session.message().orElse(null))) {
                        session.setMessage(null);
                    }
                }
                return;
            }
            FileMetadata offered = files.describe(file, session.transferId());
            if (offered.sizeBytes() != session.file().sizeBytes()) {
                throw new IOException("File changed before it could be sent");
            }
            session.updateHash(offered);
            synchronized (session) {
                if ("Preparing/Hashing".equals(session.message().orElse(null))) {
                    session.setMessage(null);
                }
                if (session.status().isTerminal()) {
                    return;
                }
            }
            store.publish(session);
            try (PeerConnection connection =
                         transport.connect(peer.address(), peer.tcpPort(), CONNECT_TIMEOUT_MS)) {
                transfer.connection = connection;
                synchronized (transfer) {
                    if (transfer.cancelled) {
                        return;
                    }
                    connection.send(ProtocolMessage.request(session.file()));
                    transfer.decisionPending = true;
                }
                ProtocolMessage reply = connection.receive();
                synchronized (transfer) {
                    transfer.decisionPending = false;
                    if (transfer.cancelled) {
                        return;
                    }
                }
                if (!reply.transferId().equals(session.transferId())) {
                    throw new IOException("Transfer ID mismatch");
                }
                reply.validate();
                switch (reply.type()) {
                    case TRANSFER_ACCEPT -> new UploadTask(
                            session, connection, file, config.bufferSizeBytes(), store, files).run();
                    case TRANSFER_REJECT -> {
                        session.setMessage(reply.rejectionReason());
                        store.transition(session, TransferStatus.REJECTED);
                    }
                    case CANCEL -> store.transition(session, TransferStatus.CANCELLED);
                    default -> throw new IOException("Unexpected reply: " + reply.type());
                }
            }
        } catch (IOException | ProtocolException | RuntimeException e) {
            failUnlessCancelled(transfer, "Upload failed: " + e.getMessage());
        } finally {
            active.remove(session.transferId());
        }
    }

    /** Runs on the transport's worker and returns only when done: the server closes the connection afterwards. */
    private void handleIncoming(PeerConnection connection) {
        Active transfer = null;
        try (connection) {
            ProtocolMessage request = connection.receive();
            // Validates the ID, the file name (no path parts), the size format and the hash.
            FileMetadata metadata = request.toFileMetadata();
            TransferSession session = new TransferSession(metadata, null, TransferDirection.DOWNLOAD);
            Active incoming = new Active(session);
            incoming.connection = connection;
            incoming.decisionPending = true;
            if (active.putIfAbsent(session.transferId(), incoming) != null) {
                return;
            }
            transfer = incoming;
            store.register(session);
            receiveFile(transfer);
        } catch (IOException | ProtocolException | RuntimeException e) {
            if (transfer != null) {
                failUnlessCancelled(transfer, "Download failed: " + e.getMessage());
            } else {
                System.getLogger(NetworkTransferEngine.class.getName())
                        .log(System.Logger.Level.WARNING, "Ignored invalid incoming request", e);
            }
        } finally {
            if (transfer != null) {
                active.remove(transfer.session.transferId(), transfer);
            }
        }
    }

    private void receiveFile(Active transfer) throws IOException, ProtocolException {
        TransferSession session = transfer.session;
        PeerConnection connection = transfer.connection;

        long limit = maxFileSizeBytes;
        ApprovalDecision decision = limit > 0 && session.file().sizeBytes() > limit
                ? ApprovalDecision.reject("file too large")
                : askUser(transfer);

        Path directory = null;
        if (decision.accepted()) {
            synchronized (transfer) {
                if (transfer.cancelled || session.status().isTerminal()) {
                    return;
                }
            }
            directory = decision.destinationDir() == null ? config.downloadDir() : decision.destinationDir();
            Files.createDirectories(directory);
            long usableSpace = freeSpaceSupplier.usableSpaceBytes(directory);
            if (session.file().sizeBytes() > usableSpace) {
                decision = ApprovalDecision.reject("not enough disk space");
            }
        }

        // Deciding and answering are one step, so that a CANCEL already sent is seen before we answer.
        synchronized (transfer) {
            if (transfer.cancelled || session.status().isTerminal()) {
                return;
            }
            if (connection.awaitIncoming(1)) {
                endBeforeAnswer(transfer);
                return;
            }
            transfer.decisionPending = false;
            if (!decision.accepted()) {
                String reason = decision.reason() == null || decision.reason().isBlank()
                        ? "Rejected by user" : decision.reason();
                connection.send(ProtocolMessage.reject(session.transferId(), reason));
                session.setMessage(reason);
                store.transition(session, TransferStatus.REJECTED);
                return;
            }
            connection.send(ProtocolMessage.accept(session.transferId()));
        }

        new DownloadTask(session, connection, files, directory, config.bufferSizeBytes(), store).run();
    }

    /**
     * The peer sent something or closed while we were deciding. Only a valid CANCEL for this transfer cancels it
     * (protocol section 5); anything else is a failure.
     */
    private void endBeforeAnswer(Active transfer) {
        String transferId = transfer.session.transferId();
        try {
            ProtocolMessage message = transfer.connection.receive();
            message.validate();
            if (message.type() != MessageType.CANCEL || !message.transferId().equals(transferId)) {
                failUnlessCancelled(transfer, "Protocol violation: unexpected message while awaiting approval");
                return;
            }
            synchronized (transfer) {
                transfer.cancelled = true;
                transfer.decisionPending = false;
            }
            store.transition(transfer.session, TransferStatus.CANCELLED);
        } catch (IOException | ProtocolException e) {
            failUnlessCancelled(transfer, "Connection lost while awaiting approval: " + e.getMessage());
        }
    }

    private ApprovalDecision askUser(Active transfer) throws IOException {
        InetAddress sender = senderAddress(transfer.connection.remoteDescription());
        ApprovalDecision[] answer = new ApprovalDecision[1];
        IncomingRequestHandler current = handler;
        Future<?> prompt;
        try {
            prompt = executor.submitApproval(
                    () -> answer[0] = current.onIncomingRequest(transfer.session.file(), sender));
        } catch (RejectedExecutionException e) {
            return ApprovalDecision.reject("Receiver is busy");
        }
        synchronized (transfer) {
            transfer.task = prompt;
            if (transfer.cancelled) {
                prompt.cancel(true);
            }
        }
        try {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(approvalTimeoutMs);
            while (!prompt.isDone()) {
                if (System.nanoTime() - deadline >= 0) {
                    prompt.cancel(true);
                    return ApprovalDecision.reject("Acceptance timed out");
                }
                if (transfer.connection.awaitIncoming(APPROVAL_POLL_MS)) {
                    prompt.cancel(true);
                    endBeforeAnswer(transfer);
                    return ApprovalDecision.reject("Cancelled");
                }
            }
            prompt.get();
        } catch (java.util.concurrent.CancellationException e) {
            return ApprovalDecision.reject("Cancelled");
        } catch (ExecutionException e) {
            throw new IOException("Approval handler failed", e.getCause());
        } catch (InterruptedException e) {
            prompt.cancel(true);
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while waiting for approval", e);
        } finally {
            transfer.task = null;
        }
        return answer[0] == null ? ApprovalDecision.reject("No decision") : answer[0];
    }

    /**
     * {@link PeerConnection} exposes only a description such as "/192.168.1.5:50000". Only IP literals are parsed
     * (no DNS lookup); anything else (the in-memory transport) is reported as loopback.
     */
    static InetAddress senderAddress(String description) {
        String text = description.substring(description.indexOf('/') + 1);
        int colon = text.lastIndexOf(':');
        String host = colon < 0 ? text : text.substring(0, colon);
        host = host.replace("[", "").replace("]", "");
        if (host.matches("[0-9.]+") || (host.contains(":") && host.matches("[0-9a-fA-F:.%\\w]+"))) {
            try {
                return InetAddress.getByName(host);
            } catch (UnknownHostException ignored) {
                // fall through to loopback
            }
        }
        return InetAddress.getLoopbackAddress();
    }

    /** A peer may react to our CANCEL by closing before {@link #cancel} has recorded it: that is not a failure. */
    private void failUnlessCancelled(Active transfer, String reason) {
        boolean cancelled;
        synchronized (transfer) {
            cancelled = transfer.cancelled;
        }
        if (!cancelled) {
            fail(transfer.session, reason);
        } else if (!transfer.session.status().isTerminal()) {
            store.transition(transfer.session, TransferStatus.CANCELLED);
        }
    }

    private void fail(TransferSession session, String reason) {
        if (!session.status().isTerminal()) {
            session.setMessage(reason);
            store.transition(session, TransferStatus.FAILED);
        }
    }

    private static void trySend(PeerConnection connection, ProtocolMessage message) {
        try {
            connection.send(message);
        } catch (IOException ignored) {
            // Best effort: closing the connection tells the peer anyway.
        }
    }

    private static final class Active {
        private final TransferSession session;
        private volatile PeerConnection connection;
        private volatile Future<?> task;
        private boolean decisionPending;
        private boolean cancelled;

        private Active(TransferSession session) {
            this.session = session;
        }
    }
}
