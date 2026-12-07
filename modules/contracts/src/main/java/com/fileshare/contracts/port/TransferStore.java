package com.fileshare.contracts.port;

import com.fileshare.contracts.model.TransferSession;
import com.fileshare.contracts.model.TransferStatus;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * THE single registry of all transfers (active and finished). Engines register sessions and call
 * publish after changes; UIs read and listen.
 */
public interface TransferStore {

    System.Logger LOGGER = System.getLogger(TransferStore.class.getName());

    void register(TransferSession session);

    Optional<TransferSession> find(String transferId);

    List<TransferSession> all();

    /** Sessions whose status is not terminal. */
    List<TransferSession> active();

    /** Tells listeners that {@code session} changed. */
    void publish(TransferSession session);

    void addListener(TransferListener listener);

    void removeListener(TransferListener listener);

    /**
     * Validates and applies a transfer status transition.
     * Synchronization prevents concurrent transitions from overwriting each other.
     *
     * @return true when the transition was accepted
     */
    default boolean transition(TransferSession session, TransferStatus newStatus) {
        if (session == null || newStatus == null) {
            throw new NullPointerException("session and newStatus must not be null");
        }

        TransferStatus current;
        synchronized (session) {
            current = session.status();

            boolean allowed = switch (current) {
                case PENDING -> newStatus == TransferStatus.CONNECTING
                        || newStatus == TransferStatus.REJECTED
                        || newStatus == TransferStatus.CANCELLED
                        || newStatus == TransferStatus.FAILED;
                case CONNECTING -> newStatus == TransferStatus.RUNNING
                        || newStatus == TransferStatus.REJECTED
                        || newStatus == TransferStatus.CANCELLED
                        || newStatus == TransferStatus.FAILED;
                case RUNNING -> newStatus == TransferStatus.VERIFYING
                        || newStatus == TransferStatus.CANCELLED
                        || newStatus == TransferStatus.FAILED;
                case VERIFYING -> newStatus == TransferStatus.COMPLETED
                        || newStatus == TransferStatus.FAILED
                        || newStatus == TransferStatus.CANCELLED;
                case COMPLETED, FAILED, CANCELLED, REJECTED -> false;
            };

            if (!allowed) {
                LOGGER.log(System.Logger.Level.WARNING,
                        "Rejected transfer transition {0} -> {1} for {2}",
                        current, newStatus, session.transferId());
                return false;
            }

            session.setStatus(newStatus);
        }

        publish(session);
        return true;
    }

    /**
     * Removes finished sessions older than the supplied retention duration.
     * Implementations that do not support cleanup remain compatible.
     *
     * @param retention non-null, non-negative retention duration; zero removes all finished sessions
     * @return number of removed sessions
     * @throws IllegalArgumentException if {@code retention} is null or negative
     */
    default int removeFinished(Duration retention) {
        if (retention == null || retention.isNegative()) {
            throw new IllegalArgumentException("retention must not be null or negative");
        }
        return 0;
    }
}
