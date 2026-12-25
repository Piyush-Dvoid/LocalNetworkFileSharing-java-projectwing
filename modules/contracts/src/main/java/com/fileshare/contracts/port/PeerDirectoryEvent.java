package com.fileshare.contracts.port;

import com.fileshare.contracts.model.Peer;

import java.util.Objects;

public record PeerDirectoryEvent(Type type, Peer peer) {

    public PeerDirectoryEvent {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(peer, "peer");
    }

    public enum Type {
        PEER_ADDED,
        PEER_UPDATED,
        PEER_OFFLINE,
        PEER_REMOVED
    }
}
