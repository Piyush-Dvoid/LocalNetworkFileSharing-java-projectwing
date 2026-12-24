package com.fileshare.contracts.port;

@FunctionalInterface
public interface PeerDirectoryListener {

    void onPeerDirectoryChanged(PeerDirectoryEvent event);
}
