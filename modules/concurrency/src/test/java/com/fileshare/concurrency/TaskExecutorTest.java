package com.fileshare.concurrency;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class TaskExecutorTest {

    @Test
    void runsTasksOnNamedDaemonThreads() throws Exception {
        TaskExecutor executor = new TaskExecutor();
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Thread> thread = new AtomicReference<>();
        executor.submit(() -> {
            thread.set(Thread.currentThread());
            done.countDown();
        });
        assertTrue(done.await(5, TimeUnit.SECONDS));
        assertTrue(thread.get().getName().startsWith("fileshare-worker"));
        assertTrue(thread.get().isDaemon());
        executor.shutdown();
    }

    @Test
    void scheduledTaskRepeats() throws Exception {
        TaskExecutor executor = new TaskExecutor();
        CountDownLatch ticks = new CountDownLatch(3);
        executor.scheduleAtFixedRate(ticks::countDown, 0, 10);
        assertTrue(ticks.await(5, TimeUnit.SECONDS));
        executor.shutdown();
        assertEquals(0, ticks.getCount());
    }

    @Test
    void rejectsTasksWhenWorkerPoolAndQueueAreFull() throws Exception {
        TaskExecutor executor = new TaskExecutor(2, 1);
        CountDownLatch workersStarted = new CountDownLatch(2);
        CountDownLatch releaseWorkers = new CountDownLatch(1);

        Runnable blockingTask = () -> {
            workersStarted.countDown();
            try {
                releaseWorkers.await();
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        };

        try {
            executor.submit(blockingTask);
            executor.submit(blockingTask);

            assertTrue(workersStarted.await(5, TimeUnit.SECONDS));

            // Both workers are busy; this task occupies the single queue slot.
            executor.submit(blockingTask);

            // The pool and queue are full, so the next task must be rejected.
            assertThrows(
                    RejectedExecutionException.class,
                    () -> executor.submit(() -> {})
            );
        } finally {
            releaseWorkers.countDown();
            executor.shutdown();
        }
    }
    @Test
    void cancelTrueInterruptsRunningTask() throws Exception {
        TaskExecutor executor = new TaskExecutor(1, 2);
        CountDownLatch taskStarted = new CountDownLatch(1);
        CountDownLatch taskInterrupted = new CountDownLatch(1);

        try {
            Future<?> future = executor.submit(() -> {
                taskStarted.countDown();
                try {
                    new CountDownLatch(1).await();
                } catch (InterruptedException exception) {
                    taskInterrupted.countDown();
                    Thread.currentThread().interrupt();
                }
            });

            assertTrue(taskStarted.await(5, TimeUnit.SECONDS));
            assertTrue(future.cancel(true));
            assertTrue(taskInterrupted.await(5, TimeUnit.SECONDS));
        } finally {
            executor.shutdown();
        }
    }
    @Test
    void logsTaskFailuresWithWorkerThreadName() throws Exception {
        TaskExecutor executor = new TaskExecutor(1, 2);
        Logger logger = Logger.getLogger(TaskExecutor.class.getName());
        AtomicReference<LogRecord> capturedLog = new AtomicReference<>();
        CountDownLatch logReceived = new CountDownLatch(1);

        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                if (record.getLevel().intValue() >= Level.SEVERE.intValue()) {
                    capturedLog.set(record);
                    logReceived.countDown();
                }
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };

        logger.addHandler(handler);

        try {
            Future<?> future = executor.submit(() -> {
                throw new IllegalStateException("Expected test failure");
            });

            assertThrows(ExecutionException.class, future::get);
            assertTrue(logReceived.await(5, TimeUnit.SECONDS));

            LogRecord record = capturedLog.get();
            assertEquals(Level.SEVERE, record.getLevel());
            assertTrue(record.getMessage().contains("fileshare-worker"));
            assertTrue(record.getThrown() instanceof IllegalStateException);
        } finally {
            logger.removeHandler(handler);
            executor.shutdown();
        }
    }
    @Test
    void oneHundredTasksNeverExceedConfiguredWorkerLimit() throws Exception {
        int workerLimit = 3;
        int taskCount = 100;
        TaskExecutor executor = new TaskExecutor(workerLimit, taskCount);
        CountDownLatch workersStarted = new CountDownLatch(workerLimit);
        CountDownLatch releaseWorkers = new CountDownLatch(1);
        CountDownLatch tasksCompleted = new CountDownLatch(taskCount);
        Set<String> workerNames = ConcurrentHashMap.newKeySet();

        try {
            for (int i = 0; i < taskCount; i++) {
                executor.submit(() -> {
                    workerNames.add(Thread.currentThread().getName());
                    workersStarted.countDown();
                    try {
                        releaseWorkers.await();
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                    } finally {
                        tasksCompleted.countDown();
                    }
                });
            }

            assertTrue(workersStarted.await(5, TimeUnit.SECONDS));
            assertTrue(workerNames.size() <= workerLimit);
            releaseWorkers.countDown();
            assertTrue(tasksCompleted.await(5, TimeUnit.SECONDS));
            assertTrue(workerNames.size() <= workerLimit);
        } finally {
            releaseWorkers.countDown();
            executor.shutdown();
        }
    }
    @Test
    void periodicTaskContinuesAfterFailure() throws Exception {
        TaskExecutor executor = new TaskExecutor();
        AtomicInteger attempts = new AtomicInteger();
        CountDownLatch successfulRuns = new CountDownLatch(2);

        try {
            executor.scheduleAtFixedRate(() -> {
                int attempt = attempts.incrementAndGet();

                if (attempt == 1) {
                    throw new IllegalStateException("Expected test failure");
                }

                successfulRuns.countDown();
            }, 0, 10);

            assertTrue(successfulRuns.await(5, TimeUnit.SECONDS));
            assertTrue(attempts.get() >= 3);
        } finally {
            executor.shutdown();
        }
    }
    @Test
    void shutdownIsIdempotentAndRejectsNewTasks() {
        TaskExecutor executor = new TaskExecutor();

        executor.shutdown();

        // Calling shutdown again must be safe.
        executor.shutdown();

        assertThrows(
                RejectedExecutionException.class,
                () -> executor.submit(() -> {})
        );

        assertThrows(
                RejectedExecutionException.class,
                () -> executor.scheduleAtFixedRate(() -> {}, 0, 10)
        );
    }

    @Test
    void approvalRunsWhileWorkersAreBusyAndCapacityIsBounded() throws Exception {
        TaskExecutor executor = new TaskExecutor(1, 1, 1, 1);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Runnable block = () -> {
            started.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        try {
            executor.submit(() -> {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            executor.submitApproval(block);
            org.junit.jupiter.api.Assertions.assertTrue(
                    started.await(2, java.util.concurrent.TimeUnit.SECONDS));

            java.util.concurrent.Future<?> queued = executor.submitApproval(() -> { });
            org.junit.jupiter.api.Assertions.assertThrows(
                    java.util.concurrent.RejectedExecutionException.class,
                    () -> executor.submitApproval(() -> { }));

            // A cancelled prompt gives its queue slot back.
            queued.cancel(true);
            executor.submitApproval(() -> { });
        } finally {
            release.countDown();
            executor.shutdown();
        }
        org.junit.jupiter.api.Assertions.assertThrows(
                java.util.concurrent.RejectedExecutionException.class,
                () -> executor.submitApproval(() -> { }));
    }
}
