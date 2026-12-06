package com.fileshare.transfer;

import com.fileshare.contracts.model.TransferSession;
import com.fileshare.contracts.model.TransferStatus;
import com.fileshare.contracts.port.TransferListener;
import com.fileshare.contracts.port.TransferStore;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.LongSupplier;

/**
 * Thread-safe in-memory transfer registry.
 *
 * Progress notifications are throttled to at most one per 100 ms per transfer.
 * Status changes are always published immediately.
 *
 * Finished sessions are retained for up to one hour, with a maximum of
 * 100 most-recent finished sessions. Cleanup is explicit or opportunistic
 * during registration; no background thread is created.
 */
public class InMemoryTransferStore implements TransferStore {

    static final Duration DEFAULT_FINISHED_RETENTION = Duration.ofHours(1);
    static final int MAX_FINISHED_SESSIONS = 100;
    static final long PROGRESS_EVENT_INTERVAL_NANOS = Duration.ofMillis(100).toNanos();

    private final List<TransferSession> sessions = new CopyOnWriteArrayList<>();
    private final List<TransferListener> listeners = new CopyOnWriteArrayList<>();
    private final Map<String, Long> finishedAtNanos = new ConcurrentHashMap<>();
    private final Map<String, PublishState> publishStates = new ConcurrentHashMap<>();
    private final LongSupplier nanoTime;

    public InMemoryTransferStore() {
        this(System::nanoTime);
    }

    InMemoryTransferStore(LongSupplier nanoTime) {
        this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime");
    }

    @Override
    public void register(TransferSession session) {
        Objects.requireNonNull(session, "session");

        removeFinished(DEFAULT_FINISHED_RETENTION);

        synchronized (this) {
            if (sessions.stream().anyMatch(existing ->
                    existing.transferId().equals(session.transferId()))) {
                throw new IllegalArgumentException(
                        "Transfer already registered: " + session.transferId());
            }
            sessions.add(session);
        }

        publish(session);
    }

    @Override
    public Optional<TransferSession> find(String transferId) {
        return sessions.stream()
                .filter(session -> session.transferId().equals(transferId))
                .findFirst();
    }

    @Override
    public List<TransferSession> all() {
        return List.copyOf(sessions);
    }

    @Override
    public List<TransferSession> active() {
        return sessions.stream()
                .filter(session -> !session.status().isTerminal())
                .toList();
    }

    @Override
    public void publish(TransferSession session) {
        Objects.requireNonNull(session, "session");

        boolean shouldPublish;
        long now = nanoTime.getAsLong();

        synchronized (this) {
            TransferStatus currentStatus = session.status();
            PublishState state = publishStates.computeIfAbsent(
                    session.transferId(), ignored -> new PublishState());

            if (currentStatus.isTerminal()) {
                finishedAtNanos.putIfAbsent(session.transferId(), now);

                List<TransferSession> finished = sessions.stream()
                        .filter(existing -> existing.status().isTerminal())
                        .sorted(Comparator.comparingLong(
                                existing -> finishedAtNanos.getOrDefault(
                                        existing.transferId(), now)))
                        .toList();

                int excess = finished.size() - MAX_FINISHED_SESSIONS;
                for (int i = 0; i < excess; i++) {
                    removeSession(finished.get(i));
                }
            }

            boolean statusChanged = state.lastStatus != currentStatus;
            boolean intervalElapsed = now - state.lastProgressNanos
                    >= PROGRESS_EVENT_INTERVAL_NANOS;

            shouldPublish = state.lastStatus == null || statusChanged || intervalElapsed;

            if (shouldPublish) {
                state.lastStatus = currentStatus;
                state.lastProgressNanos = now;
            }
        }

        if (!shouldPublish) {
            return;
        }

        for (TransferListener listener : listeners) {
            try {
                listener.onTransferChanged(session);
            } catch (RuntimeException exception) {
                // A broken listener must never break a transfer.
            }
        }
    }

    @Override
    public int removeFinished(Duration retention) {
        Objects.requireNonNull(retention, "retention");
        if (retention.isNegative()) {
            throw new IllegalArgumentException("retention must not be negative");
        }

        long now = nanoTime.getAsLong();
        long calculatedRetentionNanos;
        try {
            calculatedRetentionNanos = retention.toNanos();
        } catch (ArithmeticException exception) {
            calculatedRetentionNanos = Long.MAX_VALUE;
        }
        final long retentionNanos = calculatedRetentionNanos;

        synchronized (this) {
            // Also discover terminal sessions changed outside the store.
            for (TransferSession session : sessions) {
                if (session.status().isTerminal()) {
                    finishedAtNanos.putIfAbsent(session.transferId(), now);
                }
            }

            List<TransferSession> finished = sessions.stream()
                    .filter(session -> session.status().isTerminal())
                    .toList();

            List<TransferSession> expired = finished.stream()
                    .filter(session -> retentionNanos == 0
                            || now - finishedAtNanos.get(session.transferId()) >= retentionNanos)
                    .toList();

            for (TransferSession session : expired) {
                removeSession(session);
            }

            List<TransferSession> remainingFinished = sessions.stream()
                    .filter(session -> session.status().isTerminal())
                    .sorted(Comparator.comparingLong(
                            session -> finishedAtNanos.getOrDefault(
                                    session.transferId(), now)))
                    .toList();

            int excess = remainingFinished.size() - MAX_FINISHED_SESSIONS;
            for (int i = 0; i < excess; i++) {
                removeSession(remainingFinished.get(i));
            }

            return expired.size() + Math.max(0, excess);
        }
    }

    private void removeSession(TransferSession session) {
        sessions.remove(session);
        finishedAtNanos.remove(session.transferId());
        publishStates.remove(session.transferId());
    }

    @Override
    public void addListener(TransferListener listener) {
        listeners.add(Objects.requireNonNull(listener, "listener"));
    }

    @Override
    public void removeListener(TransferListener listener) {
        listeners.remove(listener);
    }

    private static final class PublishState {
        private TransferStatus lastStatus;
        private long lastProgressNanos;
    }
}