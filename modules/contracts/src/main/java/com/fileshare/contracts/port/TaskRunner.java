package com.fileshare.contracts.port;

import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;

/** The ONLY way to run background work. Nobody else creates threads. */
public interface TaskRunner {

    Future<?> submit(Runnable task);

    /**
     * Runs an approval prompt, which the caller blocks on. Implementations with a fixed worker pool must run it on
     * separate, bounded capacity: otherwise the waiting callers can starve their own prompts.
     *
     * @throws java.util.concurrent.RejectedExecutionException if there is no room for another prompt
     */
    default Future<?> submitApproval(Runnable task) {
        return submit(task);
    }

    ScheduledFuture<?> scheduleAtFixedRate(Runnable task, long initialDelayMs, long periodMs);

    /** Stops accepting work and interrupts running tasks. */
    void shutdown();
}
