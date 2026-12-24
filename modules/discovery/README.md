# discovery (M2)

Finds other devices on the network and keeps the `PeerDirectory` up to date.

| Class | Status |
|---|---|
| `InMemoryPeerDirectory` | working baseline (listeners = issue) |
| `MockDiscoveryService` | working - default backend `mock`, publishes 3 fake peers |
| `UdpDiscoveryService` | STUB - the real backend `udp` |
| `DiscoveryBroadcaster`, `DiscoveryListener`, `NetworkUtils` | STUBS used by `UdpDiscoveryService` |
| `DiscoveryRegistry` | working - `mock`, `default`, `udp` |

Switch backend: `backend.discovery=udp` in `config/pipeline.properties`.
Depends on: `contracts` only. Protocol: `docs/protocol.md` section 2.

## Manual LAN verification

Once the UDP service schedules the broadcaster (Issue #13), select
`backend.discovery=udp` in `config/pipeline.properties` and run the application
on the LAN. The mock backend remains the default.

1. On another device on the same LAN, capture the active interface in Wireshark
   with the display filter `udp.port == 37020`. Substitute the configured
   discovery port if it differs. Alternatively, run `nc -ul 37020` to check
   reception. The payload contains binary fields.
2. Confirm packets arrive at the configured discovery interval. Inspect the
   payload against the discovery format in `docs/protocol.md` to verify the
   device identity and TCP port.
3. Disconnect Wi-Fi on the broadcasting device while the application runs.
   Confirm it stays running, reconnect Wi-Fi, and check that announcements
   resume. Select the new capture interface if necessary.

### Verification results

Manual LAN reception and Wi-Fi disconnect/reconnect verification have not been
performed in this workspace. The discovery unit tests passed using JUnit;
these tests cover packet construction, send failures, and address refresh.
