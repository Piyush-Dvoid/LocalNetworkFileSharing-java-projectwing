package com.fileshare.discovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fileshare.contracts.model.Peer;
import com.fileshare.contracts.model.PeerStatus;
import com.fileshare.contracts.port.PeerDirectoryEvent;
import java.net.InetAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;

class InMemoryPeerDirectoryTest {

    private Peer peer(String id, Instant seen) throws Exception {
        return new Peer(
                id,
                "dev-" + id,
                InetAddress.getByName("192.168.1.10"),
                37021,
                seen,
                PeerStatus.ONLINE
        );
    }

    @Test
    void upsertReplacesExistingPeer() throws Exception {
        InMemoryPeerDirectory directory = new InMemoryPeerDirectory();

        Instant now = Instant.now();

        directory.upsert(peer("a", now));
        directory.upsert(peer("a", now.plusSeconds(1)));

        assertEquals(1, directory.snapshot().size());
    }

    @Test
    void stalePeersBecomeOffline() throws Exception {
        InMemoryPeerDirectory directory = new InMemoryPeerDirectory();

        Instant now = Instant.now();

        directory.upsert(peer("old", now.minusSeconds(30)));
        directory.upsert(peer("fresh", now));

        assertEquals(1, directory.markStaleOffline(
                Duration.ofSeconds(10), now));

        assertEquals(PeerStatus.OFFLINE,
                directory.find("old").orElseThrow().status());

        assertEquals(PeerStatus.ONLINE,
                directory.find("fresh").orElseThrow().status());

        assertTrue(directory.find("missing").isEmpty());
    }

    @Test
    void firesPeerAddedEvent() throws Exception {
        InMemoryPeerDirectory directory = new InMemoryPeerDirectory();

        AtomicInteger eventCount = new AtomicInteger();

        directory.addListener(event -> {
            assertEquals(PeerDirectoryEvent.Type.PEER_ADDED,
                    event.type());
            eventCount.incrementAndGet();
        });

        directory.upsert(peer("a", Instant.now()));

        assertEquals(1, eventCount.get());
    }


@RepeatedTest(100)
void concurrentUpdatesToSamePeerPreserveEventOrder() throws Exception {
    InMemoryPeerDirectory directory = new InMemoryPeerDirectory();

    Instant now = Instant.now();

    directory.upsert(peer("shared", now));

    List<String> receivedNames =
            new java.util.concurrent.CopyOnWriteArrayList<>();

    directory.addListener(event -> {
        if (event.type() == PeerDirectoryEvent.Type.PEER_UPDATED) {
            receivedNames.add(event.peer().deviceName());
        }
    });

    int threadCount = 2;

    ExecutorService executor =
            Executors.newFixedThreadPool(threadCount);

    CountDownLatch start = new CountDownLatch(1);

    try {
        Future<?> first = executor.submit(() -> {
            start.await();
            directory.upsert(new Peer(
                    "shared", "update-A",
                    InetAddress.getByName("192.168.1.10"),
                    37021, now.plusSeconds(1), PeerStatus.ONLINE));
            return null;
        });

        Future<?> second = executor.submit(() -> {
            start.await();
            directory.upsert(new Peer(
                    "shared", "update-B",
                    InetAddress.getByName("192.168.1.10"),
                    37021, now.plusSeconds(2), PeerStatus.ONLINE));
            return null;
        });

        start.countDown();

        first.get();
        second.get();

        assertEquals(2, receivedNames.size());

        Peer finalPeer = directory.find("shared").orElseThrow();

        assertEquals(receivedNames.get(1), finalPeer.deviceName());

    } finally {
        executor.shutdownNow();
    }
}

    @Test
    void doesNotFireEventWhenOnlyLastSeenChanges() throws Exception {
        InMemoryPeerDirectory directory = new InMemoryPeerDirectory();

        AtomicInteger eventCount = new AtomicInteger();

        directory.addListener(event -> eventCount.incrementAndGet());

        Instant now = Instant.now();

        directory.upsert(peer("a", now));
        directory.upsert(peer("a", now.plusSeconds(5)));

        assertEquals(1, eventCount.get());

        assertEquals(now.plusSeconds(5),
                directory.find("a").orElseThrow().lastSeen());
    }

    @Test
    void firesPeerUpdatedEventWhenDetailsChange() throws Exception {
        InMemoryPeerDirectory directory = new InMemoryPeerDirectory();

        List<PeerDirectoryEvent.Type> events =
                new java.util.concurrent.CopyOnWriteArrayList<>();

        directory.addListener(event -> events.add(event.type()));

        Instant now = Instant.now();

        directory.upsert(peer("a", now));

        Peer updated = new Peer(
                "a",
                "updated-device",
                InetAddress.getByName("192.168.1.10"),
                37021,
                now.plusSeconds(1),
                PeerStatus.ONLINE
        );

        directory.upsert(updated);

        assertEquals(List.of(
                PeerDirectoryEvent.Type.PEER_ADDED,
                PeerDirectoryEvent.Type.PEER_UPDATED
        ), events);
    }

    @Test
    void firesPeerOfflineEvent() throws Exception {
        InMemoryPeerDirectory directory = new InMemoryPeerDirectory();

        AtomicInteger eventCount = new AtomicInteger();

        directory.addListener(event -> {
            if (event.type() == PeerDirectoryEvent.Type.PEER_OFFLINE) {
                eventCount.incrementAndGet();
            }
        });

        Instant now = Instant.now();

        directory.upsert(peer("a", now.minusSeconds(30)));

        directory.markStaleOffline(Duration.ofSeconds(10), now);

        assertEquals(1, eventCount.get());
    }

    @Test
    void firesPeerRemovedEvent() throws Exception {
        InMemoryPeerDirectory directory = new InMemoryPeerDirectory();

        AtomicInteger eventCount = new AtomicInteger();

        directory.addListener(event -> {
            if (event.type() == PeerDirectoryEvent.Type.PEER_REMOVED) {
                eventCount.incrementAndGet();
            }
        });

        directory.upsert(peer("a", Instant.now()));
        directory.remove("a");
        directory.remove("a");

        assertEquals(1, eventCount.get());
    }

    @Test
    void removeListenerStopsNotifications() throws Exception {
        InMemoryPeerDirectory directory = new InMemoryPeerDirectory();

        AtomicInteger eventCount = new AtomicInteger();

        com.fileshare.contracts.port.PeerDirectoryListener listener =
        event -> eventCount.incrementAndGet();

        directory.addListener(listener);
        directory.upsert(peer("a", Instant.now()));

        directory.removeListener(listener);
        directory.upsert(peer("b", Instant.now()));

        assertEquals(1, eventCount.get());
    }

    @Test
    void listenerExceptionDoesNotBreakDirectory() throws Exception {
        InMemoryPeerDirectory directory = new InMemoryPeerDirectory();

        directory.addListener(event -> {
            throw new RuntimeException("Listener failed");
        });

        directory.upsert(peer("a", Instant.now()));

        assertTrue(directory.find("a").isPresent());
    }

    @Test
    void snapshotIsUnmodifiable() throws Exception {
        InMemoryPeerDirectory directory = new InMemoryPeerDirectory();

        directory.upsert(peer("a", Instant.now()));

        List<Peer> snapshot = directory.snapshot();

        assertFalse(snapshot.isEmpty());

        org.junit.jupiter.api.Assertions.assertThrows(
                UnsupportedOperationException.class,
                () -> snapshot.clear()
        );
    }

    @RepeatedTest(100)
    void concurrentUpsertsDoNotLosePeers() throws Exception {
        InMemoryPeerDirectory directory = new InMemoryPeerDirectory();

        int threadCount = 8;
        int peersPerThread = 100;

        AtomicInteger addedEvents = new AtomicInteger();

        directory.addListener(event -> {
            if (event.type() == PeerDirectoryEvent.Type.PEER_ADDED) {
                addedEvents.incrementAndGet();
            }
        });

        ExecutorService executor =
                Executors.newFixedThreadPool(threadCount);

        CountDownLatch start = new CountDownLatch(1);

        try {
            List<Future<?>> futures =
                    new java.util.ArrayList<>();

            for (int t = 0; t < threadCount; t++) {
                final int threadNumber = t;

                futures.add(executor.submit(() -> {
                    start.await();

                    for (int i = 0; i < peersPerThread; i++) {
                        String id = "peer-" + threadNumber + "-" + i;

                        directory.upsert(peer(id, Instant.now()));
                    }

                    return null;
                }));
            }

            start.countDown();

            for (Future<?> future : futures) {
                future.get();
            }

            assertEquals(threadCount * peersPerThread,
                    directory.snapshot().size());

            assertEquals(threadCount * peersPerThread,
                    addedEvents.get());

        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void manualPeerSurvivesStaleSweep() throws Exception {
        InMemoryPeerDirectory directory = new InMemoryPeerDirectory();
        Peer manual = Peer.manual("192.168.1.20", 37021, "Manual device");
        Instant now = manual.lastSeen().plusSeconds(30);
        directory.upsert(manual);
        directory.upsert(peer("ordinary", manual.lastSeen()));

        int changed = directory.markStaleOffline(Duration.ofSeconds(10), now);

        assertEquals(1, changed);
        assertEquals(PeerStatus.ONLINE, directory.find(manual.peerId()).orElseThrow().status());
        assertEquals(PeerStatus.OFFLINE, directory.find("ordinary").orElseThrow().status());

        directory.remove(manual.peerId());
        assertTrue(directory.find(manual.peerId()).isEmpty());
    }
}
