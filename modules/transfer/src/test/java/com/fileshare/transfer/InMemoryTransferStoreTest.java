package com.fileshare.transfer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fileshare.contracts.model.FileMetadata;
import com.fileshare.contracts.model.TransferDirection;
import com.fileshare.contracts.model.TransferSession;
import com.fileshare.contracts.model.TransferStatus;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class InMemoryTransferStoreTest {

    private static TransferSession session(String id) {
        return new TransferSession(
                new FileMetadata(id, "f.txt", 1, "b".repeat(64)),
                null,
                TransferDirection.UPLOAD);
    }

    private static void complete(InMemoryTransferStore store, TransferSession session) {
        assertTrue(store.transition(session, TransferStatus.CONNECTING));
        assertTrue(store.transition(session, TransferStatus.RUNNING));
        assertTrue(store.transition(session, TransferStatus.VERIFYING));
        assertTrue(store.transition(session, TransferStatus.COMPLETED));
    }

    @Test
    void registersFindsAndFiltersActive() {
        InMemoryTransferStore store = new InMemoryTransferStore();
        TransferSession a = session("a");
        TransferSession b = session("b");

        store.register(a);
        store.register(b);
        complete(store, b);

        assertEquals(2, store.all().size());
        assertEquals(1, store.active().size());
        assertTrue(store.find("a").isPresent());
        assertTrue(store.find("zzz").isEmpty());
    }

    @Test
    void listenersAreNotifiedAndCannotBreakTheStore() {
        InMemoryTransferStore store = new InMemoryTransferStore();
        AtomicInteger calls = new AtomicInteger();

        store.addListener(s -> {
            throw new IllegalStateException("boom");
        });
        store.addListener(s -> calls.incrementAndGet());

        store.register(session("x"));

        assertEquals(1, calls.get());
    }

    @Test
    void acceptsValidTransitionsAndRejectsInvalidTransitions() {
        InMemoryTransferStore store = new InMemoryTransferStore();
        TransferSession transfer = session("transition-test");
        store.register(transfer);

        assertFalse(store.transition(transfer, TransferStatus.COMPLETED));
        assertEquals(TransferStatus.PENDING, transfer.status());

        assertTrue(store.transition(transfer, TransferStatus.CONNECTING));
        assertTrue(store.transition(transfer, TransferStatus.RUNNING));
        assertTrue(store.transition(transfer, TransferStatus.VERIFYING));
        assertTrue(store.transition(transfer, TransferStatus.COMPLETED));

        assertFalse(store.transition(transfer, TransferStatus.RUNNING));
        assertEquals(TransferStatus.COMPLETED, transfer.status());
    }

    @Test
    void throttlesProgressEventsButPublishesStatusChangesImmediately() {
        AtomicLong clock = new AtomicLong(1_000_000_000L);
        InMemoryTransferStore store = new InMemoryTransferStore(clock::get);
        TransferSession transfer = session("throttle-test");
        AtomicInteger calls = new AtomicInteger();

        store.addListener(s -> calls.incrementAndGet());
        store.register(transfer);

        store.publish(transfer);
        store.publish(transfer);
        assertEquals(1, calls.get());

        clock.addAndGet(Duration.ofMillis(100).toNanos());
        store.publish(transfer);
        assertEquals(2, calls.get());

        assertTrue(store.transition(transfer, TransferStatus.CONNECTING));
        assertEquals(3, calls.get());
    }

    @Test
    void removesExpiredFinishedSessionsAndKeepsActiveSessions() {
        AtomicLong clock = new AtomicLong(5_000_000_000L);
        InMemoryTransferStore store = new InMemoryTransferStore(clock::get);
        TransferSession finished = session("finished");
        TransferSession active = session("active");

        store.register(finished);
        store.register(active);
        complete(store, finished);

        clock.addAndGet(Duration.ofHours(1).toNanos() + 1);

        assertEquals(1, store.removeFinished(Duration.ofHours(1)));
        assertTrue(store.find("finished").isEmpty());
        assertTrue(store.find("active").isPresent());
        assertEquals(1, store.active().size());
    }

    @Test
    void keepsOnlyThe100MostRecentFinishedSessions() {
        AtomicLong clock = new AtomicLong(10_000_000_000L);
        InMemoryTransferStore store = new InMemoryTransferStore(clock::get);

        for (int i = 0; i < 101; i++) {
            TransferSession transfer = session("finished-" + i);
            store.register(transfer);
            complete(store, transfer);
            clock.addAndGet(Duration.ofMillis(1).toNanos());
        }

        assertEquals(100, store.all().size());
        assertTrue(store.find("finished-0").isEmpty());
        assertTrue(store.find("finished-100").isPresent());
        assertEquals(0, store.active().size());
    }

    @Test
    void acceptsCancelledAndRejectedTransitions() {
        InMemoryTransferStore store = new InMemoryTransferStore();
        TransferSession cancelled = session("cancelled-test");
        TransferSession rejected = session("rejected-test");
        store.register(cancelled);
        store.register(rejected);

        assertTrue(store.transition(cancelled, TransferStatus.CANCELLED));
        assertEquals(TransferStatus.CANCELLED, cancelled.status());
        assertTrue(store.transition(rejected, TransferStatus.REJECTED));
        assertEquals(TransferStatus.REJECTED, rejected.status());
    }

    @Test
    void rejectsNullAndNegativeRetention() {
        InMemoryTransferStore store = new InMemoryTransferStore();
        assertThrows(IllegalArgumentException.class, () -> store.removeFinished(null));
        assertThrows(IllegalArgumentException.class,
                () -> store.removeFinished(Duration.ofNanos(-1)));
    }

    @Test
    void concurrentTransitionsNotifyEachListenerInOrderExactlyOnce() throws Exception {
        InMemoryTransferStore store = new InMemoryTransferStore();
        Map<String, List<TransferStatus>> observed = new ConcurrentHashMap<>();

        store.addListener(snapshot -> observed
                .computeIfAbsent(snapshot.transferId(), ignored -> new CopyOnWriteArrayList<>())
                .add(snapshot.status()));

        int sessionCount = 40;
        var executor = Executors.newFixedThreadPool(8);
        List<Future<?>> futures = new java.util.ArrayList<>();

        try {
            for (int i = 0; i < sessionCount; i++) {
                String id = "concurrent-" + i;
                futures.add(executor.submit(() -> {
                    TransferSession transfer = session(id);
                    store.register(transfer);
                    assertTrue(store.transition(transfer, TransferStatus.CONNECTING));
                    assertTrue(store.transition(transfer, TransferStatus.RUNNING));
                    assertTrue(store.transition(transfer, TransferStatus.VERIFYING));
                    assertTrue(store.transition(transfer, TransferStatus.COMPLETED));
                }));
            }
            for (Future<?> future : futures) {
                future.get();
            }
        } finally {
            executor.shutdownNow();
        }

        List<TransferStatus> expected = List.of(
                TransferStatus.PENDING, TransferStatus.CONNECTING,
                TransferStatus.RUNNING, TransferStatus.VERIFYING,
                TransferStatus.COMPLETED);

        assertEquals(sessionCount, observed.size());
        for (int i = 0; i < sessionCount; i++) {
            assertEquals(expected, observed.get("concurrent-" + i));
        }
    }
    void zeroRetentionRemovesAllFinishedSessions() {
        InMemoryTransferStore store = new InMemoryTransferStore();
        TransferSession finished = session("finished");
        TransferSession active = session("active");

        store.register(finished);
        store.register(active);
        complete(store, finished);

        assertEquals(1, store.removeFinished(Duration.ZERO));
        assertTrue(store.find("finished").isEmpty());
        assertTrue(store.find("active").isPresent());
    }
}