# Architecture Overview

Two communication paths work together: **discovery (UDP)** finds peers, **transfer (TCP)** moves files. Everything
is reached through interfaces ("ports") defined in `modules/contracts`.

```mermaid
flowchart TD
    UI[UI: ui-cli / ui-javafx] -->|UiServices| App[apps/fileshare-app: PipelineFactory]
    App --> Disc[DiscoveryService<br/>mock / udp]
    App --> Eng[TransferEngine<br/>simulated / network]
    Disc --> Dir[(PeerDirectory)]
    UI --> Dir
    UI --> Eng
    Eng --> Store[(TransferStore)]
    UI --> Store
    Eng --> Trans[TransferTransport<br/>loopback / tcp]
    Eng --> Files[FileService<br/>stub / local]
    Disc -. UDP broadcast .-> Net((LAN))
    Trans -. TCP .-> Net
    Disc --> Exec[TaskRunner<br/>concurrency]
    Eng --> Exec
    Trans --> Exec
```

## Request lifecycle (real backends)
1. Startup: `AppContext.start()` -> discovery + transfer engine start (TCP listener).
2. Discovery: DISCOVER broadcast -> peers answer -> `PeerDirectory`.
3. User selects peer + file -> `TransferEngine.send(peer, file)` -> session registered in `TransferStore`.
4. Sender opens a `PeerConnection` (transport), sends `TRANSFER_REQUEST` (name, size, SHA-256).
5. Receiver asks the user (`IncomingRequestHandler`) -> `TRANSFER_ACCEPT` / `TRANSFER_REJECT`.
6. Sender streams raw bytes in chunks; receiver writes `<name>.part`.
7. Receiver verifies SHA-256 -> renames to the final name -> `HASH_RESULT` -> `COMPLETED`.
8. Every step publishes the session to `TransferStore`; UIs listen and re-render on the UI thread.

## Module map and responsibilities

| Module | Maven module |
|---|---|
| M1 Contracts & wiring | `contracts`, `apps/fileshare-app` |
| M2 Device discovery | `discovery` |
| M3 TCP & protocol | `network` |
| M4 Transfer engine | `transfer` |
| M5 File services & integrity | `file` |
| M6 Concurrency & reliability | `concurrency`, `transfer` |
| M7 User interfaces | `ui-cli`, `ui-javafx` |
| M8 Integration, testing, docs | `apps/fileshare-app`, `docs` |

Implementation responsibilities are managed through GitHub
issue assignments and the project progress tracker.

The project lead (@aroosahoda) is responsible for:
- Reviewing pull requests.
- Maintaining shared contracts and architectural consistency.
- Approving changes affecting multiple modules.
- Coordinating issue assignments and dependencies.

Contributors must communicate proposed contract changes
and dependency-related concerns before implementation.

## Dependency rule
```
contracts  <-  concurrency, discovery, network, file, transfer, ui-cli, ui-javafx   (each depends on contracts only)
all modules <-  apps/fileshare-app                                                  (the only module that sees them all)
```

## Thread model
| Thread / pool | Work |
|---|---|
| JavaFX Application Thread | UI only |
| Discovery listener / scheduler | Receive UDP packets; periodic broadcasts and stale-peer sweep |
| Transport accept thread | Accept incoming connections |
| Transfer workers | One upload/download task per transfer |
| Approval pool (4 threads, queue of 16) | Incoming request prompts, kept off the workers so they cannot be starved |

All of them are created by `TaskRunner` (`TaskExecutor`). UI updates from workers use `Platform.runLater` or
JavaFX properties.

## Design decisions
See [docs/decisions/](decisions/). In short: one Maven module per concern, records for immutable data, manual wiring
in `PipelineFactory` (no DI framework), no database in the MVP, mock-first backends.
