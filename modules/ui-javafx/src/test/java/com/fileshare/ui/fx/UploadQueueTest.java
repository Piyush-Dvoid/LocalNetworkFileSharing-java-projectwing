package com.fileshare.ui.fx;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class UploadQueueTest {
    @Test
    void preservesSelectionOrder() {
        var queue = new UploadQueue();
        var first = Path.of("first.txt");
        var second = Path.of("second.txt");
        var third = Path.of("third.txt");

        queue.addAll(List.of(first, second, third));

        assertEquals(first, queue.pollNext());
        assertEquals(second, queue.pollNext());
        assertEquals(third, queue.pollNext());
        assertTrue(queue.isEmpty());
    }

    @Test
    void continuesWithRemainingItemsAfterAnItemIsRemoved() {
        var queue = new UploadQueue();
        var failed = Path.of("failed.txt");
        var next = Path.of("next.txt");
        queue.addAll(List.of(failed, next));

        assertEquals(failed, queue.pollNext());
        assertEquals(next, queue.pollNext());
        assertTrue(queue.isEmpty());
    }

    @Test
    void ignoresNullEntriesAndCanBeCleared() {
        var queue = new UploadQueue();
        queue.addAll(java.util.Arrays.asList(Path.of("valid.txt"), null));
        assertEquals(1, queue.size());

        queue.clear();

        assertTrue(queue.isEmpty());
        assertNull(queue.pollNext());
    }
}
