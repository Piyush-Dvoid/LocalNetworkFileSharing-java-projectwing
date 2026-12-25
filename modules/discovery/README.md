# discovery (M2)

Finds other devices on the network and keeps the `PeerDirectory` up to date.

| Class | Status |
|---|---|
| `InMemoryPeerDirectory` | working - thread-safe peer registry |
| `MockDiscoveryService` | working - default backend `mock`, publishes 3 fake peers |
| `UdpDiscoveryService` | STUB - lifecycle integration tracked in Issue #13 |
| `DiscoveryBroadcaster` | implemented - sends UDP discovery announcements |
| `DiscoveryListener` | implemented - receives announcements, updates peer directory, and responds to DISCOVER |
| `NetworkUtils` | working - discovers usable network interfaces and broadcast addresses |
| `DiscoveryRegistry` | working - `mock`, `default`, `udp` |

Switch backend: `backend.discovery=udp` in `config/pipeline.properties`.

Depends on: `contracts` only. Protocol: `docs/protocol.md` section 2.

## UDP discovery lifecycle

`DiscoveryBroadcaster` and `DiscoveryListener` provide the UDP discovery
building blocks, but they are not yet integrated into an automatically
managed service lifecycle.

`UdpDiscoveryService` must be responsible for starting and stopping these
components, scheduling periodic announcements, and managing peer expiry.

Until that integration is completed (Issue #13), selecting
`backend.discovery=udp` does not provide complete end-to-end discovery through
the application. The mock backend remains the default.

## Discovery listener behaviour

The listener:

- Binds to the configured UDP discovery port with `SO_REUSEADDR`.
- Validates incoming packets using `DiscoveryMessage`.
- Ignores announcements originating from the local device.
- Updates `PeerDirectory` using the packet's source IP address.
- Responds to `DISCOVER` messages with a unicast `DISCOVER_RESPONSE`.
- Continues receiving after malformed packets.
- Exits cleanly when stopped, including during socket initialization.

## Manual LAN verification

Once the UDP service schedules the broadcaster and listener (Issue #13),
select `backend.discovery=udp` in `config/pipeline.properties` and run the
application on the LAN. The mock backend remains the default.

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

- Discovery listener unit and integration tests pass.
- Two listeners sharing a UDP port successfully discover each other in the
  local test environment.
- Self-discovery filtering and startup/shutdown race handling are tested.
- Manual LAN reception and Wi-Fi disconnect/reconnect verification have not
  been performed in this workspace.