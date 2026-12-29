# transfer (M4)

The transfer layer: public engine API, transfer registry (store), upload/download workers.

| Class | Status |
|---|---|
| `InMemoryTransferStore` | working - validated transitions, throttled events and finished-session cleanup |
| `SimulatedTransferEngine` | working - default backend `simulated`: realistic status + progress events, no bytes moved |
| `NetworkTransferEngine` | working - the real backend `network` |
| `UploadTask`, `DownloadTask` | working - stream files in chunks and verify SHA-256; to be used by `NetworkTransferEngine` |
| `TransferEngineRegistry` | working - `simulated`, `default`, `network` |

Switch backend: `backend.engine=network` in `config/pipeline.properties`.
`simulated.step_ms` sets the speed of the simulation (0 = instant, used by tests).
Depends on: `contracts` only (it gets transport and file service through the ports in `BackendContext`).

## Concurrent transfers

There is no setting in `pipeline.properties` for this. The limit is the shared `TaskExecutor` pool: 16 worker
threads and a queue of 100 tasks (see `modules/concurrency/README.md`).

- The accept loop and other background tasks use the same pool, so fewer than 16 transfers run at once.
- An upload uses one worker. An extra upload stays `PENDING` until a worker is free. If the queue is full, it is `FAILED`.
- A download uses one worker, plus a second one for the approval prompt until the user answers.
- Known limit: if many requests arrive together, their handlers can occupy every worker. Prompts then cannot run and
  the requests are rejected after the approval timeout.

## Transfer store lifecycle policy

- Status transitions are validated against the transfer lifecycle.
- Progress notifications are throttled to at most one per 100 ms per transfer.
- Status changes are published immediately.
- Finished states (`COMPLETED`, `FAILED`, `CANCELLED`, `REJECTED`) are retained for up to one hour.
- At most 100 most-recent finished sessions are retained.
- Finished sessions can be explicitly pruned with `removeFinished(Duration)`. `Duration.ZERO` clears all finished sessions.
- Cleanup also runs opportunistically when a new session is registered.
- No background cleanup thread is created.

## 1 GiB transfer test (opt-in)

`UploadDownloadLargeFileTest` sends 1 GiB from `UploadTask` to `DownloadTask` over a loopback socket with a 64 MB
heap. It is skipped in normal builds and CI, and needs about 2 GiB of free disk. It uses a test-only file service and
message framing, so it does not cover the `file` or `network` modules.

Run it from the repository root (keep the quotes, PowerShell needs them):

```
mvn -B -pl modules/transfer -am test "-Dtest=UploadDownloadLargeFileTest" "-Dsurefire.failIfNoSpecifiedTests=false" "-DlargeTransfer=true" "-DargLine=-Xmx64m"
```

Check that the output shows `Tests run: 1` with `Skipped: 0`.
