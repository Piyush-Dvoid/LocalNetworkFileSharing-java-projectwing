# concurrency (M6)

The ONLY place in the project that creates threads. Implements the `TaskRunner` contract.

## TaskExecutor

`TaskExecutor` provides bounded background task execution and scheduled tasks.

### Worker pool defaults

| Setting | Default |
|---|---:|
| Worker threads | 16 |
| Queue capacity | 100 tasks |
| Scheduler threads | 2 |
| Thread type | Named daemon threads |

Custom worker limits can be configured with:

`new TaskExecutor(workerThreads, queueCapacity)`

Both values must be positive.

The accept loop, discovery listener, connection handlers, and file transfers share this worker pool. The bounded queue helps prevent unbounded task accumulation.

### Execution and rejection policy

- Worker threads use the `fileshare-worker-N` naming pattern.
- Scheduler threads use the `fileshare-sched-N` naming pattern.
- Worker pool size is fixed at the configured limit.
- Tasks wait in a bounded FIFO queue.
- If all workers and queue slots are occupied, submission throws `RejectedExecutionException`.
- Submission after shutdown also throws `RejectedExecutionException`.
- Task failures are logged at `SEVERE` level with the worker thread name.
- `Future.cancel(true)` can interrupt a running task.

### Shutdown

`shutdown()` stops accepting new tasks and first attempts graceful termination. It waits up to two seconds for each executor, then forces shutdown if necessary. Calling it more than once is safe.

## Dependencies

Depends on: `contracts` only.

Other modules should use the `TaskRunner` interface rather than creating their own threads or executors.