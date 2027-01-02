package com.fileshare.ui.fx;

import com.fileshare.contracts.model.TransferSession;
import java.nio.file.Path;
import java.util.Collection;
import java.util.HashSet;
import java.util.Set;

final class UploadQueueCoordinator {
    private final UploadQueue queue = new UploadQueue();
    private final Set<String> terminalBeforeTracking = new HashSet<>();

    void addAll(Collection<Path> paths) {
        clear();
        queue.addAll(paths);
    }

    Path startNext() { return queue.pollNext(); }
    Path pollNext() { return startNext(); }

    void track(TransferSession session) {
        queue.track(session);
    }

    boolean complete(TransferSession session) {
        if (session == null || !session.status().isTerminal()) return false;
        boolean completed = queue.complete(session);
        if (completed) terminalBeforeTracking.remove(session.transferId());
        else if (queue.active() != null) terminalBeforeTracking.add(session.transferId());
        return completed;
    }

    boolean failActive() {
        terminalBeforeTracking.clear();
        return queue.completeActive();
    }

    boolean completeActive() { return failActive(); }
    void clear() { queue.clear(); terminalBeforeTracking.clear(); }
    int remaining() { return queue.size(); }
    boolean isEmpty() { return queue.isEmpty(); }
}
