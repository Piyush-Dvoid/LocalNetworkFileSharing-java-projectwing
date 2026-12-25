package com.fileshare.discovery;

import com.fileshare.contracts.model.Peer;
import com.fileshare.contracts.model.PeerStatus;
import com.fileshare.contracts.port.PeerDirectory;
import com.fileshare.contracts.port.PeerDirectoryEvent;
import com.fileshare.contracts.port.PeerDirectoryListener;
import com.fileshare.contracts.util.AppLog;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Level;
import java.util.logging.Logger;

public class InMemoryPeerDirectory implements PeerDirectory {

    private static final Logger LOGGER =
            AppLog.get(InMemoryPeerDirectory.class);

    private final Map<String, Peer> peers = new HashMap<>();
    private final Object lock = new Object();

    private final List<PeerDirectoryListener> listeners =
            new CopyOnWriteArrayList<>();

    private final Queue<PeerDirectoryEvent> pendingEvents =
            new ArrayDeque<>();

    private boolean dispatchingEvents = false;

    @Override
    public void addListener(PeerDirectoryListener listener) {
        listeners.add(Objects.requireNonNull(listener));
    }

    @Override
    public void removeListener(PeerDirectoryListener listener) {
        listeners.remove(Objects.requireNonNull(listener));
    }

    @Override
    public void upsert(Peer peer) {
        Objects.requireNonNull(peer);

        boolean shouldDispatch = false;

        synchronized (lock) {
            Peer previous = peers.get(peer.peerId());

            peers.put(peer.peerId(), peer);

            if (previous == null) {
                shouldDispatch = enqueueEvent(new PeerDirectoryEvent(
                        PeerDirectoryEvent.Type.PEER_ADDED, peer));
            } else if (!sameDetails(previous, peer)) {
                shouldDispatch = enqueueEvent(new PeerDirectoryEvent(
                        PeerDirectoryEvent.Type.PEER_UPDATED, peer));
            }
        }

        if (shouldDispatch) {
            drainEvents();
        }
    }

    private boolean sameDetails(Peer first, Peer second) {
        return first.deviceName().equals(second.deviceName())
                && first.address().equals(second.address())
                && first.tcpPort() == second.tcpPort()
                && first.status() == second.status();
    }

    @Override
    public Optional<Peer> find(String peerId) {
        synchronized (lock) {
            return Optional.ofNullable(peers.get(peerId));
        }
    }

    @Override
    public void remove(String peerId) {
        boolean shouldDispatch = false;

        synchronized (lock) {
            Peer removed = peers.remove(peerId);

            if (removed != null) {
                shouldDispatch = enqueueEvent(new PeerDirectoryEvent(
                        PeerDirectoryEvent.Type.PEER_REMOVED, removed));
            }
        }

        if (shouldDispatch) {
            drainEvents();
        }
    }

    @Override
    public List<Peer> snapshot() {
        synchronized (lock) {
            return peers.values()
                    .stream()
                    .sorted(Comparator.comparing(Peer::deviceName))
                    .toList();
        }
    }

    @Override
    public int markStaleOffline(Duration timeout, Instant now) {
        Objects.requireNonNull(timeout);
        Objects.requireNonNull(now);

        int changed = 0;
        boolean shouldDispatch = false;

        synchronized (lock) {
            for (Map.Entry<String, Peer> entry : peers.entrySet()) {
                Peer peer = entry.getValue();

                // Manual peers stay online until explicitly removed.
                if (peer.peerId().startsWith("manual-")) {
                    continue;
                }

                boolean stale = peer.lastSeen()
                        .plus(timeout)
                        .isBefore(now);

                if (stale && peer.status() == PeerStatus.ONLINE) {
                    Peer offlinePeer = peer.withStatus(PeerStatus.OFFLINE);

                    entry.setValue(offlinePeer);

                    boolean startDispatch = enqueueEvent(
                            new PeerDirectoryEvent(
                                    PeerDirectoryEvent.Type.PEER_OFFLINE,
                                    offlinePeer));

                    shouldDispatch |= startDispatch;
                    changed++;
                }
            }
        }

        if (shouldDispatch) {
            drainEvents();
        }

        return changed;
    }

    // Must be called while holding lock.
    private boolean enqueueEvent(PeerDirectoryEvent event) {
        pendingEvents.add(event);

        if (!dispatchingEvents) {
            dispatchingEvents = true;
            return true;
        }

        return false;
    }

    private void drainEvents() {
        while (true) {
            PeerDirectoryEvent event;

            synchronized (lock) {
                event = pendingEvents.poll();

                if (event == null) {
                    dispatchingEvents = false;
                    return;
                }
            }

            notifyListeners(event);
        }
    }

    private void notifyListeners(PeerDirectoryEvent event) {
        for (PeerDirectoryListener listener : listeners) {
            try {
                listener.onPeerDirectoryChanged(event);
            } catch (RuntimeException exception) {
                LOGGER.log(
                        Level.WARNING,
                        "Peer directory listener failed",
                        exception);
            }
        }
    }
}
