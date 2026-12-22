# discovery (M2)

Finds other devices on the network and keeps the `PeerDirectory` up to date.

| Class | Status |
|---|---|
| `InMemoryPeerDirectory` | working - thread-safe peer storage and stale-peer status updates |
| `MockDiscoveryService` | working - default backend `mock`, publishes 3 fake peers |
| `UdpDiscoveryService` | working - manages UDP listener, broadcaster and stale-peer sweeper |
| `DiscoveryBroadcaster` | working - periodically broadcasts DISCOVER announcements |
| `DiscoveryListener` | working - receives announcements, updates peers and sends DISCOVER_RESPONSE |
| `NetworkUtils` | working - discovers IPv4 broadcast addresses |
| `DiscoveryRegistry` | working - registers `mock`, `default` and `udp` |

## Configuration

The default backend remains `mock`.

To enable UDP discovery, set this in `config/pipeline.properties`:

```properties
backend.discovery=udp
```

The UDP service sends an immediate DISCOVER announcement on start and then broadcasts at the configured `discoveryIntervalMs`.

Peers not heard from within `peerTimeoutMs` are marked `OFFLINE` by the scheduled stale-peer sweeper.

`start()` and `stop()` are idempotent. Stopping cancels scheduled tasks and closes the UDP socket. No goodbye packet is sent because the protocol does not define one.

Depends on: `contracts` only.

Protocol: `docs/protocol.md`, section 2.
