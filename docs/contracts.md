# Contracts Reference (v0.1.0)

Everything in `modules/contracts/src/main/java/com/fileshare/contracts/`. Modules may import these types - and nothing
from each other. Changes follow the **Contracts Stability Rule** in CONTRIBUTING.md.

## Models (`contracts.model`)
| Type | Purpose | Producer -> consumers |
|---|---|---|
| `Peer` (record) | A discovered device: `peerId`, `deviceName`, `address`, `tcpPort`, `lastSeen`, `status`. Immutable; use `withLastSeen` / `withStatus`. | discovery -> UIs, transfer |
| `PeerStatus` | `ONLINE`, `OFFLINE` | discovery |
| `FileMetadata` (record) | `transferId`, `fileName` (name only!), `sizeBytes`, `sha256` (64 lowercase hex). Validated in the constructor. | file -> transfer, network |
| `TransferSession` | State of one transfer: metadata, peer, `TransferDirection`, `TransferProgress`, `TransferStatus`, optional message. | transfer -> UIs |
| `TransferStatus` | `PENDING, CONNECTING, RUNNING, VERIFYING, COMPLETED, FAILED, CANCELLED, REJECTED` (+ `isTerminal()`) | transfer |
| `TransferDirection` | `UPLOAD`, `DOWNLOAD` | transfer |
| `TransferProgress` | Thread-safe counters: bytes, percentage, speed. ONE implementation only. | transfer -> UIs |

## Protocol (`contracts.protocol`)
| Type | Purpose |
|---|---|
| `MessageType` | `DISCOVER, DISCOVER_RESPONSE, TRANSFER_REQUEST, TRANSFER_ACCEPT, TRANSFER_REJECT, TRANSFER_COMPLETE, HASH_RESULT, CANCEL, RESUME_REQUEST` |
| `ProtocolMessage` (record) | `type`, `transferId`, immutable `fields` map. |
| `ProtocolException` | Malformed / oversized / invalid frame. |

## Ports - the interfaces modules implement (`contracts.port`)
| Port | Implemented by (backends) | Used by |
|---|---|---|
| `PeerDirectory` | `discovery`: `InMemoryPeerDirectory` | discovery, UIs, engine |
| `DiscoveryService` | `discovery`: `mock`, `udp` | app |
| `TransferTransport` / `PeerConnection` | `network`: `loopback`, `tcp` | transfer |
| `FileService` | `file`: `stub`, `local` | transfer |
| `TransferEngine` | `transfer`: `simulated`, `network` | UIs |
| `TransferStore` / `TransferListener` | `transfer`: `InMemoryTransferStore` | engine, UIs |
| `TaskRunner` | `concurrency`: `TaskExecutor` | everyone who needs a thread |
| `IncomingRequestHandler` / `ApprovalDecision` | UIs implement the handler | engine |
| `UiServices` (record) | built by the app | UIs |

## Config & registry
| Type | Purpose |
|---|---|
| `AppConfig` (record) | Ports, intervals, buffer size, download dir, limits. `AppConfig.defaults()`. |
| `BackendContext` (record) | What a backend factory receives (config, executor, peers, store, transport, files, options). |
| `ComponentRegistry<T>` | name -> factory registry used by every module's `XxxRegistry`. |

## Util (`contracts.util`)
`FormatUtils` - `formatBytes`, `formatDuration`, `formatSpeed` for every UI.

### Transfer progress API

`TransferProgress` is the single shared implementation for tracking transfer progress.

- `start()` begins timing using the configured monotonic clock.
- `add(long bytes)` atomically adds transferred bytes without acquiring locks.
- `percentage()` returns completion as a percentage from `0.0` to `100.0`.
- `bytesPerSecond()` returns the moving-average speed in bytes per second.
- `etaSeconds()` returns remaining seconds, `0` when complete, or `-1` before start, when speed is unknown, or when stalled.
- `progressSnapshot()` returns an immutable `ProgressSnapshot` containing percentage, transferred bytes, total bytes, speed, and ETA.
- `snapshot()` returns an independent `TransferProgress` copy, including its moving-average history.
- The public `LongSupplier` constructor allows deterministic monotonic-clock injection.

The moving average uses a five-second window with samples recorded at bounded intervals. Samples outside the window are excluded from speed calculations. Speed and ETA are recalculated on read; after five seconds without an update, speed becomes `0` and ETA becomes `-1`. For an empty file, percentage is `0.0%` and ETA is `-1` before start; after start, percentage is `100.0%` and ETA is `0`. Completed transfers also report ETA `0`.

`ProgressSnapshot` is an immutable record. Its percentage uses the 0.0 to 100.0 scale, speed uses bytes per second, and ETA uses seconds.
