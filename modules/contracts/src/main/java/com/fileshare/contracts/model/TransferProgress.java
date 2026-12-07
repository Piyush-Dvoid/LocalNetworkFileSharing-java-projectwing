package com.fileshare.contracts.model;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/**
 * Thread-safe progress counters with a five-second moving-average speed.
 * Updates use atomic compare-and-set; add() does not acquire locks.
 */
public class TransferProgress {

    private static final long WINDOW_NANOS = 5_000_000_000L;
    private static final long SAMPLE_INTERVAL_NANOS = 250_000_000L;

    private final long totalBytes;
    private final LongSupplier nanoTime;
    private final AtomicReference<State> state;

    private record Sample(long timeNanos, long bytes) {}

    private record State(
            long transferredBytes,
            boolean started,
            long startNanos,
            boolean hasUpdate,
            long lastUpdateNanos,
            List<Sample> samples) {}

    public TransferProgress(long totalBytes) {
        this(totalBytes, System::nanoTime);
    }

    /** Constructor with an injectable monotonic clock, primarily for deterministic tests. */
    public TransferProgress(long totalBytes, LongSupplier nanoTime) {
        if (totalBytes < 0) {
            throw new IllegalArgumentException("totalBytes must be >= 0");
        }
        this.totalBytes = totalBytes;
        this.nanoTime = java.util.Objects.requireNonNull(nanoTime, "nanoTime");
        this.state = new AtomicReference<>(
                new State(0, false, 0, false, 0, List.of()));
    }

    private TransferProgress(long totalBytes, LongSupplier nanoTime, State copiedState) {
        this.totalBytes = totalBytes;
        this.nanoTime = nanoTime;
        this.state = new AtomicReference<>(copiedState);
    }

    /** Returns an independent copy, including its moving-average history. */
    public TransferProgress snapshot() {
        return new TransferProgress(totalBytes, nanoTime, state.get());
    }

    /** Starts timing the transfer using the injected clock. */
    public void start() {
        long now = nanoTime.getAsLong();

        while (true) {
            State current = state.get();
            if (current.started()) {
                return;
            }

            State updated = new State(
                    current.transferredBytes(),
                    true,
                    now,
                    current.transferredBytes() > 0,
                    now,
                    List.of(new Sample(now, current.transferredBytes())));

            if (state.compareAndSet(current, updated)) {
                return;
            }
        }
    }

    /** Adds transferred bytes and records samples at a bounded frequency. */
    public void add(long bytes) {
        if (bytes < 0) {
            throw new IllegalArgumentException("bytes must be >= 0");
        }
        if (bytes == 0) {
            return;
        }

        while (true) {
            State current = state.get();
            long now = nanoTime.getAsLong();
            long transferred = Math.addExact(current.transferredBytes(), bytes);

            List<Sample> samples = current.samples();
            if (current.started()
                    && (samples.isEmpty()
                    || now - samples.get(samples.size() - 1).timeNanos()
                    >= SAMPLE_INTERVAL_NANOS)) {

                List<Sample> updatedSamples = new ArrayList<>(samples);
                updatedSamples.add(new Sample(now, transferred));

                long cutoff = now - WINDOW_NANOS;
                while (updatedSamples.size() > 2
                        && updatedSamples.get(1).timeNanos() < cutoff) {
                    updatedSamples.remove(0);
                }
                samples = List.copyOf(updatedSamples);
            }

            State updated = new State(
                    transferred,
                    current.started(),
                    current.startNanos(),
                    true,
                    now,
                    samples);

            if (state.compareAndSet(current, updated)) {
                return;
            }
        }
    }

    public long totalBytes() {
        return totalBytes;
    }

    public long transferredBytes() {
        return state.get().transferredBytes();
    }

    /** Returns completion percentage in the range 0.0 to 100.0. */
    public double percentage() {
        State current = state.get();
        if (totalBytes == 0) {
            return !current.started() ? 0.0 : 100.0;
        }
        return Math.min(100.0,
                current.transferredBytes() * 100.0 / totalBytes);
    }

    /** Returns moving-average speed in bytes per second, or zero when unknown/stalled. */
    public double bytesPerSecond() {
        return calculateSpeed(state.get(), nanoTime.getAsLong());
    }

    /** Returns remaining seconds, zero when complete, or -1 when unknown/stalled. */
    public long etaSeconds() {
        State current = state.get();

        if (totalBytes == 0) {
            return current.started() ? 0 : -1;
        }

        if (current.transferredBytes() >= totalBytes) {
            return 0;
        }

        double speed = calculateSpeed(current, nanoTime.getAsLong());
        if (speed <= 0.0) {
            return -1;
        }

        double seconds = (totalBytes - current.transferredBytes()) / speed;
        if (!Double.isFinite(seconds) || seconds >= Long.MAX_VALUE) {
            return Long.MAX_VALUE;
        }
        return (long) Math.ceil(seconds);
    }

    /** Returns one immutable, internally consistent view for UI consumers. */
    public ProgressSnapshot progressSnapshot() {
        State current = state.get();
        long now = nanoTime.getAsLong();
        double speed = calculateSpeed(current, now);

        long eta;
        if (totalBytes == 0) {
            eta = current.started() ? 0 : -1;
        } else if (current.transferredBytes() >= totalBytes) {
            eta = 0;
        } else if (speed <= 0.0) {
            eta = -1;
        } else {
            double seconds = (totalBytes - current.transferredBytes()) / speed;
            eta = !Double.isFinite(seconds) || seconds >= Long.MAX_VALUE
                    ? Long.MAX_VALUE : (long) Math.ceil(seconds);
        }

        double percent = totalBytes == 0
                ? (!current.started() ? 0.0 : 100.0)
                : Math.min(100.0, current.transferredBytes() * 100.0 / totalBytes);

        return new ProgressSnapshot(
                percent, current.transferredBytes(), totalBytes, speed, eta);
    }

    private double calculateSpeed(State current, long now) {
        if (!current.started()
                || !current.hasUpdate()
                || current.transferredBytes() == 0
                || now - current.lastUpdateNanos() >= WINDOW_NANOS) {
            return 0.0;
        }

        List<Sample> samples = current.samples();
        long cutoff = now - WINDOW_NANOS;

        Sample first = samples.get(0);
        long baselineTime = first.timeNanos();
        double baselineBytes = first.bytes();

        if (cutoff > first.timeNanos()) {
            for (int i = 1; i < samples.size(); i++) {
                Sample previous = samples.get(i - 1);
                Sample next = samples.get(i);

                if (cutoff <= next.timeNanos()) {
                    if (next.timeNanos() - previous.timeNanos() > WINDOW_NANOS) {
                        baselineTime = next.timeNanos();
                        baselineBytes = next.bytes();
                    } else {
                        double fraction = (double) (cutoff - previous.timeNanos())
                                / (next.timeNanos() - previous.timeNanos());
                        baselineTime = cutoff;
                        baselineBytes = previous.bytes()
                                + fraction * (next.bytes() - previous.bytes());
                    }
                    break;
                }

                baselineTime = next.timeNanos();
                baselineBytes = next.bytes();
            }
        }

        long elapsed = now - baselineTime;
        double transferred = current.transferredBytes() - baselineBytes;

        if (elapsed <= 0 || transferred <= 0) {
            return 0.0;
        }

        return transferred * 1_000_000_000.0 / elapsed;
    }
}
