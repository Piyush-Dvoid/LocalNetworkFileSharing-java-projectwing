package com.fileshare.contracts;

import com.fileshare.contracts.model.ProgressSnapshot;
import com.fileshare.contracts.model.TransferProgress;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class TransferProgressTest {

    private static final long SECOND = 1_000_000_000L;

    @Test
    void calculatesMovingAverageSpeedAndEta() {
        AtomicLong clock = new AtomicLong();
        TransferProgress progress = new TransferProgress(1_000, clock::get);

        progress.start();
        clock.set(SECOND);
        progress.add(100);

        assertEquals(100.0, progress.bytesPerSecond(), 0.01);
        assertEquals(9, progress.etaSeconds());
    }

    @Test
    void etaDecreasesAtConstantSpeed() {
        AtomicLong clock = new AtomicLong();
        TransferProgress progress = new TransferProgress(1_000, clock::get);

        progress.start();

        clock.set(SECOND);
        progress.add(100);
        long firstEta = progress.etaSeconds();

        clock.set(2 * SECOND);
        progress.add(100);
        long secondEta = progress.etaSeconds();

        assertTrue(secondEta < firstEta);
        assertEquals(8, secondEta);
    }

    @Test
    void stalledTransferHasZeroSpeedAndUnknownEta() {
        AtomicLong clock = new AtomicLong();
        TransferProgress progress = new TransferProgress(1_000, clock::get);

        progress.start();
        clock.set(SECOND);
        progress.add(100);

        clock.set(6 * SECOND);

        assertEquals(0.0, progress.bytesPerSecond());
        assertEquals(-1, progress.etaSeconds());
    }

    @Test
    void completedTransferHasZeroEta() {
        AtomicLong clock = new AtomicLong();
        TransferProgress progress = new TransferProgress(100, clock::get);

        progress.start();
        clock.set(SECOND);
        progress.add(100);

        assertEquals(100.0, progress.percentage());
        assertEquals(0, progress.etaSeconds());
    }

    @Test
    void emptyFileHasConsistentPreStartAndStartedSemantics() {
        AtomicLong clock = new AtomicLong();
        TransferProgress progress = new TransferProgress(0, clock::get);

        assertEquals(0.0, progress.percentage());
        assertEquals(-1, progress.etaSeconds());
        assertEquals(0.0, progress.progressSnapshot().percentage());
        assertEquals(-1, progress.progressSnapshot().etaSeconds());

        progress.start();

        assertEquals(100.0, progress.percentage());
        assertEquals(0, progress.etaSeconds());
        assertEquals(100.0, progress.progressSnapshot().percentage());
        assertEquals(0, progress.progressSnapshot().etaSeconds());
    }

    @Test
    void snapshotPreservesMovingAverageHistory() {
        AtomicLong clock = new AtomicLong();
        TransferProgress original = new TransferProgress(1_000, clock::get);

        original.start();
        clock.set(SECOND);
        original.add(100);

        TransferProgress copy = original.snapshot();

        assertEquals(original.bytesPerSecond(), copy.bytesPerSecond(), 0.01);

        clock.set(2 * SECOND);
        copy.add(100);

        assertEquals(100, original.transferredBytes());
        assertEquals(200, copy.transferredBytes());
    }

    @Test
    void progressSnapshotContainsConsistentValues() {
        AtomicLong clock = new AtomicLong();
        TransferProgress progress = new TransferProgress(200, clock::get);

        progress.start();
        clock.set(SECOND);
        progress.add(50);

        ProgressSnapshot snapshot = progress.progressSnapshot();

        assertEquals(25.0, snapshot.percentage(), 0.01);
        assertEquals(50, snapshot.transferredBytes());
        assertEquals(200, snapshot.totalBytes());
        assertEquals(50.0, snapshot.bytesPerSecond(), 0.01);
        assertEquals(3, snapshot.etaSeconds());
    }

    @Test
    void rejectsNegativeTotalBytes() {
        AtomicLong clock = new AtomicLong();

        assertThrows(IllegalArgumentException.class,
                () -> new TransferProgress(-1, clock::get));
    }

    @Test
    void rejectsNegativeAddedBytes() {
        AtomicLong clock = new AtomicLong();
        TransferProgress progress = new TransferProgress(100, clock::get);

        assertThrows(IllegalArgumentException.class,
                () -> progress.add(-1));
    }

    @Test
    void detectsTransferredByteOverflow() {
        AtomicLong clock = new AtomicLong();
        TransferProgress progress = new TransferProgress(Long.MAX_VALUE, clock::get);

        progress.add(Long.MAX_VALUE);

        assertThrows(ArithmeticException.class, () -> progress.add(1));
        assertEquals(Long.MAX_VALUE, progress.transferredBytes());
    }

    @Test
    void handlesVeryLargeFilePercentageWithoutLongOverflow() {
        AtomicLong clock = new AtomicLong();
        TransferProgress progress = new TransferProgress(Long.MAX_VALUE, clock::get);

        progress.add(Long.MAX_VALUE / 2);

        assertEquals(50.0, progress.percentage(), 0.01);
    }
    @Test
    void supportsNegativeMonotonicClockValues() {
        AtomicLong clock = new AtomicLong(-2 * SECOND);
        TransferProgress progress = new TransferProgress(1_000, clock::get);

        progress.start();
        clock.set(-SECOND);
        progress.add(100);

        assertEquals(100.0, progress.bytesPerSecond(), 0.01);
        assertEquals(9, progress.etaSeconds());
    }

    @Test
    void movingAverageUsesRecentFiveSecondWindow() {
        AtomicLong clock = new AtomicLong();
        TransferProgress progress = new TransferProgress(10_000, clock::get);

        progress.start();

        clock.set(SECOND);
        progress.add(100);

        clock.set(2 * SECOND);
        progress.add(100);

        clock.set(7 * SECOND);
        progress.add(100);

        assertEquals(20.0, progress.bytesPerSecond(), 0.01);
    }

    @Test
    void irregularUpdatesKeepMovingAverageStableWhenPollingBetweenSamples() {
        AtomicLong clock = new AtomicLong();
        TransferProgress progress = new TransferProgress(10_000, clock::get);

        progress.start();

        clock.set(SECOND);
        progress.add(100);

        clock.set(2 * SECOND + SECOND / 2);
        progress.add(300);

        clock.set(4 * SECOND);
        progress.add(100);

        clock.set(6 * SECOND);
        double speedAtBoundary = progress.bytesPerSecond();

        clock.set(6 * SECOND + SECOND / 10);
        double speedAfterBoundary = progress.bytesPerSecond();

        clock.set(6 * SECOND + SECOND / 5);
        double speedFurtherAfterBoundary = progress.bytesPerSecond();

        assertEquals(80.0, speedAtBoundary, 0.01);
        assertEquals(76.0, speedAfterBoundary, 0.01);
        assertEquals(72.0, speedFurtherAfterBoundary, 0.01);
        assertTrue(speedAtBoundary > speedAfterBoundary);
        assertTrue(speedAfterBoundary > speedFurtherAfterBoundary);
    }
    @Test
    void sparseUpdatesDoNotReuseOldSamplesAndRecoverWithFreshData() {
        AtomicLong clock = new AtomicLong();
        TransferProgress progress = new TransferProgress(10_000, clock::get);

        progress.start();
        clock.set(SECOND);
        progress.add(100);

        clock.set(10 * SECOND);
        progress.add(100);

        assertEquals(0.0, progress.bytesPerSecond());
        assertEquals(-1, progress.etaSeconds());

        clock.set(11 * SECOND);
        progress.add(100);

        assertEquals(100.0, progress.bytesPerSecond(), 0.01);
        assertTrue(progress.etaSeconds() > 0);
    }

    @Test
    void etaRemainsMonotonicAfterMovingAverageSamplesAreEvicted() {
        AtomicLong clock = new AtomicLong();
        TransferProgress progress = new TransferProgress(10_000, clock::get);

        progress.start();
        long previousEta = Long.MAX_VALUE;

        for (int second = 1; second <= 12; second++) {
            clock.set(second * SECOND);
            progress.add(100);

            long currentEta = progress.etaSeconds();
            assertTrue(currentEta <= previousEta,
                    "ETA increased at second " + second);
            previousEta = currentEta;
        }
    }
}
