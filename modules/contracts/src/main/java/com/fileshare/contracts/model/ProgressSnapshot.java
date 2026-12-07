package com.fileshare.contracts.model;

/**
 * Immutable view of transfer progress.
 *
 * @param percentage completion percentage in the range 0.0 to 100.0
 * @param transferredBytes bytes transferred so far
 * @param totalBytes total transfer size in bytes
 * @param bytesPerSecond moving-average speed in bytes per second
 * @param etaSeconds estimated remaining time in seconds, or -1 when unknown
 */
public record ProgressSnapshot(
        double percentage,
        long transferredBytes,
        long totalBytes,
        double bytesPerSecond,
        long etaSeconds) {
}
