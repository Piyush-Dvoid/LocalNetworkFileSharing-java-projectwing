package com.fileshare.ui.fx;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Deque;

final class UploadQueue {
    private final Deque<Path> paths = new ArrayDeque<>();

    void addAll(Collection<Path> files) {
        if (files == null) return;
        for (Path file : files) {
            if (file != null) paths.addLast(file);
        }
    }

    Path pollNext() {
        return paths.pollFirst();
    }

    int size() {
        return paths.size();
    }

    boolean isEmpty() {
        return paths.isEmpty();
    }

    void clear() {
        paths.clear();
    }
}
