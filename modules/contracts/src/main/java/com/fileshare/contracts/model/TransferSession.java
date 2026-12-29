package com.fileshare.contracts.model;

import java.util.Objects;
import java.util.Optional;

/**
 * Everything the app knows about one transfer. Created by a TransferEngine, stored in the TransferStore,
 * observed by the UIs. Status is volatile because workers write it and the UI reads it.
 */
public final class TransferSession {

    private volatile FileMetadata file;
    private final Peer peer;
    private final TransferDirection direction;
    private final TransferProgress progress;
    private volatile TransferStatus status = TransferStatus.PENDING;
    private volatile String message;

    public TransferSession(FileMetadata file, Peer peer, TransferDirection direction) {
        this(file, peer, direction, new TransferProgress(
                Objects.requireNonNull(file, "file").sizeBytes()), TransferStatus.PENDING, null);
    }

    private TransferSession(FileMetadata file, Peer peer, TransferDirection direction,
                            TransferProgress progress, TransferStatus status, String message) {
        this.file = Objects.requireNonNull(file, "file");
        this.peer = peer;
        this.direction = Objects.requireNonNull(direction, "direction");
        this.progress = Objects.requireNonNull(progress, "progress");
        this.status = Objects.requireNonNull(status, "status");
        this.message = message;
    }

    /**
     * Replaces the metadata once the file has been hashed. Only the hash may differ: the ID, name and size identify
     * the transfer and drive its progress.
     */
    public synchronized void updateHash(FileMetadata hashed) {
        Objects.requireNonNull(hashed, "hashed");
        if (!hashed.transferId().equals(file.transferId()) || !hashed.fileName().equals(file.fileName())
                || hashed.sizeBytes() != file.sizeBytes()) {
            throw new IllegalArgumentException("Only the hash may change");
        }
        this.file = hashed;
    }

    /** Returns an independent snapshot of this session and its current progress. */
    public synchronized TransferSession snapshot() {
        return new TransferSession(file, peer, direction, progress.snapshot(), status, message);
    }

    public String transferId() { return file.transferId(); }
    public FileMetadata file() { return file; }
    public Optional<Peer> peer() { return Optional.ofNullable(peer); }
    public TransferDirection direction() { return direction; }
    public TransferProgress progress() { return progress; }
    public TransferStatus status() { return status; }
    /** Failure / rejection reason, if any. */
    public Optional<String> message() { return Optional.ofNullable(message); }

    public void setStatus(TransferStatus newStatus) { this.status = Objects.requireNonNull(newStatus); }

    /** Sets the failure or rejection reason without changing the transfer status. */
    public void setMessage(String message) {
        this.message = message;
    }

    public void fail(String reason) {
        this.message = reason;
        this.status = TransferStatus.FAILED;
    }

    public void reject(String reason) {
        this.message = reason;
        this.status = TransferStatus.REJECTED;
    }
}
