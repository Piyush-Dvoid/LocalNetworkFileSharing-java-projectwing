package com.fileshare.concurrency;

import com.fileshare.contracts.port.TaskRunner;

import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;

public class TaskExecutor implements TaskRunner {

    private static final Logger LOG = Logger.getLogger(TaskExecutor.class.getName());

    private static final int DEFAULT_WORKER_THREADS = 16;
    private static final int DEFAULT_QUEUE_CAPACITY = 100;
    private static final int SCHEDULER_THREADS = 2;
    private static final long SHUTDOWN_TIMEOUT_SECONDS = 2;

    private final ThreadPoolExecutor workers;
    private final ScheduledExecutorService scheduler;

    public TaskExecutor() {
        this(DEFAULT_WORKER_THREADS, DEFAULT_QUEUE_CAPACITY);
    }

    public TaskExecutor(int workerThreads, int queueCapacity) {
        if (workerThreads <= 0) {
            throw new IllegalArgumentException("Worker thread count must be positive.");
        }
        if (queueCapacity <= 0) {
            throw new IllegalArgumentException("Queue capacity must be positive.");
        }

        this.workers = new ThreadPoolExecutor(
                workerThreads,
                workerThreads,
                0L,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(queueCapacity),
                namedDaemon("fileshare-worker"),
                new ThreadPoolExecutor.AbortPolicy()
        );

        this.scheduler = Executors.newScheduledThreadPool(
                SCHEDULER_THREADS,
                namedDaemon("fileshare-sched")
        );
    }

    @Override
    public Future<?> submit(Runnable task) {
        Objects.requireNonNull(task, "Task must not be null.");

        try {
            return workers.submit(logFailures(task));
        } catch (RejectedExecutionException exception) {
            String reason = workers.isShutdown()
                    ? "executor is shut down"
                    : "worker pool and queue are full";

            throw new RejectedExecutionException(
                    "Cannot submit task: " + reason + ".", exception
            );
        }
    }

    @Override
    public ScheduledFuture<?> scheduleAtFixedRate(
            Runnable task, long initialDelayMs, long periodMs) {

        Objects.requireNonNull(task, "Task must not be null.");

        try {
            return scheduler.scheduleAtFixedRate(
                    logPeriodicFailures(task),
                    initialDelayMs,
                    periodMs,
                    TimeUnit.MILLISECONDS
            );
        } catch (RejectedExecutionException exception) {
            throw new RejectedExecutionException(
                    "Cannot schedule task: scheduler is shut down.", exception
            );
        }
    }

    @Override
    public void shutdown() {
        workers.shutdown();
        scheduler.shutdown();

        try {
            boolean workersStopped = workers.awaitTermination(
                    SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS
            );
            boolean schedulerStopped = scheduler.awaitTermination(
                    SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS
            );

            if (!workersStopped) {
                workers.shutdownNow();
            }
            if (!schedulerStopped) {
                scheduler.shutdownNow();
            }

            if (!workersStopped) {
                workers.awaitTermination(
                        SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS
                );
            }
            if (!schedulerStopped) {
                scheduler.awaitTermination(
                        SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS
                );
            }
        } catch (InterruptedException exception) {
            workers.shutdownNow();
            scheduler.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private static Runnable logPeriodicFailures(Runnable task) {
        return () -> {
            try {
                task.run();
            } catch (RuntimeException | Error exception) {
                LOG.log(
                        Level.SEVERE,
                        "Periodic task failed on thread " + Thread.currentThread().getName(),
                        exception
                );
            }
        };
    }

    private static Runnable logFailures(Runnable task) {
        return () -> {
            try {
                task.run();
            } catch (RuntimeException | Error exception) {
                LOG.log(
                        Level.SEVERE,
                        "Task failed on thread " + Thread.currentThread().getName(),
                        exception
                );
                throw exception;
            }
        };
    }

    private static ThreadFactory namedDaemon(String prefix) {
        AtomicInteger counter = new AtomicInteger();

        return runnable -> {
            Thread thread = new Thread(
                    runnable,
                    prefix + "-" + counter.incrementAndGet()
            );

            thread.setDaemon(true);

            thread.setUncaughtExceptionHandler((t, exception) ->
                    LOG.log(
                            Level.SEVERE,
                            "Uncaught exception on thread " + t.getName(),
                            exception
                    )
            );

            return thread;
        };
    }
}
