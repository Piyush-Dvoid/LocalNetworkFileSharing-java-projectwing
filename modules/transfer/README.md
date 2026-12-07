# transfer (M4)

The transfer layer: public engine API, transfer registry (store), upload/download workers.

| Class | Status |
|---|---|
| `InMemoryTransferStore` | working - validated transitions, throttled events and finished-session cleanup |
| `SimulatedTransferEngine` | working - default backend `simulated`: realistic status + progress events, no bytes moved |
| `NetworkTransferEngine` | STUB - the real backend `network` |
| `UploadTask`, `DownloadTask` | STUBS used by `NetworkTransferEngine` |
| `TransferEngineRegistry` | working - `simulated`, `default`, `network` |

Switch backend: `backend.engine=network` in `config/pipeline.properties`.
`simulated.step_ms` sets the speed of the simulation (0 = instant, used by tests).
Depends on: `contracts` only (it gets transport and file service through the ports in `BackendContext`).

## Transfer store lifecycle policy

- Status transitions are validated against the transfer lifecycle.
- Progress notifications are throttled to at most one per 100 ms per transfer.
- Status changes are published immediately.
- Finished states (`COMPLETED`, `FAILED`, `CANCELLED`, `REJECTED`) are retained for up to one hour.
- At most 100 most-recent finished sessions are retained.
- Finished sessions can be explicitly pruned with `removeFinished(Duration)`. `Duration.ZERO` clears all finished sessions.
- Cleanup also runs opportunistically when a new session is registered.
- No background cleanup thread is created.