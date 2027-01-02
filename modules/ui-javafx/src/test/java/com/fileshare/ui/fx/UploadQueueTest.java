package com.fileshare.ui.fx;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class UploadQueueTest {
    @Test
    void preservesSelectionOrderAndAllowsOnlyOneActiveItem() {
        var queue = new UploadQueue();
        var first = Path.of("first.txt");
        var second = Path.of("second.txt");
        var third = Path.of("third.txt");

        queue.addAll(List.of(first, second, third));

        assertEquals(first, queue.pollNext());
        assertNull(queue.pollNext());
        assertEquals(first, queue.active());
        assertTrue(queue.completeActive());

        assertEquals(second, queue.pollNext());
        assertTrue(queue.completeActive());
        assertEquals(third, queue.pollNext());
        assertTrue(queue.completeActive());
        assertTrue(queue.isEmpty());
    }

    @Test
    void continuesWithRemainingItemsAfterFailedItemCompletes() {
        var queue = new UploadQueue();
        var failed = Path.of("failed.txt");
        var next = Path.of("next.txt");
        queue.addAll(List.of(failed, next));

        assertEquals(failed, queue.pollNext());
        assertTrue(queue.completeActive());

        assertEquals(next, queue.pollNext());
        assertTrue(queue.completeActive());
        assertTrue(queue.isEmpty());
    }

    @Test
    void ignoresNullEntriesAndCanBeCleared() {
        var queue = new UploadQueue();
        queue.addAll(Arrays.asList(Path.of("valid.txt"), null));

        assertEquals(1, queue.size());
        assertNotNull(queue.pollNext());

        queue.clear();

        assertTrue(queue.isEmpty());
        assertNull(queue.active());
        assertFalse(queue.completeActive());
        assertNull(queue.pollNext());
    }

    @Test
    void cannotCompleteWithoutAnActiveItem() {
        var queue = new UploadQueue();

        assertFalse(queue.completeActive());
        assertTrue(queue.isEmpty());
    }

    @Test
    void duplicateCompletionDoesNotAdvanceQueueTwice() {
        var queue = new UploadQueue();
        var first = Path.of("first.txt");
        var second = Path.of("second.txt");
        queue.addAll(List.of(first, second));

        assertEquals(first, queue.pollNext());
        assertTrue(queue.completeActive());
        assertFalse(queue.completeActive());

        assertEquals(second, queue.pollNext());
        assertEquals(second, queue.active());
    }
}
