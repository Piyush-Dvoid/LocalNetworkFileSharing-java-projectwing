package com.fileshare.ui.fx;

import com.fileshare.contracts.model.TransferSession;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Deque;
import java.util.HashSet;
import java.util.Set;

final class UploadQueue {
    private final Deque<Path> paths = new ArrayDeque<>();
    private final Set<String> trackedTransfers = new HashSet<>();
    private Path active;

    void addAll(Collection<Path> files) {
        if (files == null) return;
        for (Path file : files) {
            if (file != null) paths.addLast(file);
        }
    }

    Path pollNext() {
        if (active != null) return null;
        active = paths.pollFirst();
        return active;
    }

    void track(TransferSession session) {
        if (active != null && session != null) {
            trackedTransfers.add(session.transferId());
        }
    }

    boolean complete(TransferSession session) {
        if (session == null || !session.status().isTerminal()
                || !trackedTransfers.remove(session.transferId())) {
            return false;
        }
        return completeActive();
    }

    boolean completeActive() {
        if (active == null) return false;
        active = null;
        trackedTransfers.clear();
        return true;
    }

    Path active() {
        return active;
    }

    int size() {
        return paths.size();
    }

    boolean isEmpty() {
        return active == null && paths.isEmpty();
    }

    void clear() {
        paths.clear();
        trackedTransfers.clear();
        active = null;
    }
}
