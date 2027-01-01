# UDP Discovery Verification - Issue #14

## Test Environment

- Test date: 29 December 2026
- Operating system: Windows
- Test setup: Two independent CLI instances on one physical laptop
- Discovery backend: UDP
- UDP discovery port: 37020
- Advertised TCP port: 37021
- Discovery interval: 2500 ms
- Peer timeout: 8000 ms

## Reproduction Steps

1. Set `backend.discovery=udp` in `config/pipeline.properties`.
2. Build the project:

   `mvn -B -q install -DskipTests`

3. Open two independent terminals from the repository root.
4. Start the application in both terminals:

   `mvn -q -pl apps/fileshare-app exec:java`

5. Enter `peers` in both terminals.
6. Verify that both instances discover each other.
7. Stop one instance using `quit`.
8. Wait for the peer timeout and verify OFFLINE status.
9. Restart the stopped instance and verify rediscovery.
10. Restore `backend.discovery=mock` after testing.

## Manual Verification Results

| Test | Result |
|---|---|
| Instance A discovers instance B | PASS |
| Instance B discovers instance A | PASS |
| Peer name, IP address and port displayed | PASS |
| ONLINE status displayed | PASS |
| OFFLINE detection after shutdown | PASS |
| Rediscovery after restart | PASS |

## Automated Verification

Command:

`mvn -B -pl modules/discovery -am clean test`

Earlier local Windows run (before the Linux CI correction):

- Contracts: 58 tests passed.
- Discovery: 264 tests passed.
- Total: 322 tests passed.
- Failures: 0.
- Errors: 0.
- Skipped: 0.
- Build: SUCCESS.

The updated integration tests cover:

- Mutual UDP discovery with distinct loopback addresses, peer names, IPs and ports; expiration and rediscovery.
- Peer metadata and self-discovery filtering.
- Recovery after malformed packets.
- Concurrent service lifecycle and socket release.
- Cleanup and recovery after partial startup failure.
- Exclusive UDP port rebind within three seconds after cancellation or shutdown. This allows the listener task to unwind on Linux without hiding a persistent socket leak.

The revised integration test class passed all four tests under Java 21 on Linux using the JUnit console runner. The full Maven verification is performed by GitHub Actions.

## Physical LAN Verification

Status: Not performed; deferred by maintainer decision (29 December 2026).

For issue #14, the maintainer accepted the documented single-laptop,
two-CLI manual verification together with passing automated UDP
integration tests and green CI in place of the original physical
two-laptop acceptance criterion.

The manual test confirms local UDP communication and peer lifecycle
behavior, but it is not evidence of interoperability between physical
devices on Wi-Fi or a hotspot. The network type and firewall settings
were not recorded for a physical LAN test.

For physical LAN testing:

1. Connect both devices to the same trusted network.
2. Enable the UDP discovery backend on both devices.
3. Allow inbound UDP traffic on port 37020 if required.
4. Repeat the manual verification steps.
5. Record the operating systems, network type, firewall
   configuration and observed results.

Potential network limitations include Wi-Fi client isolation,
firewall restrictions, VPN interference and virtual adapters.

## Default Configuration

The repository must retain `backend.discovery=mock`
as its default configuration.

## Issue #29 - CLI Transfer and Default Mock Demo

### Test Environment
- Test date: 29 December 2026
- OS: Windows 11 Home Single Language (10.0.26200)
- Setup: Two independent CLI processes on one physical laptop.
- Network: TCP localhost (`127.0.0.1`), port 37021.
- This was a same-laptop test, NOT a physical two-device LAN test.

### Manual Transfer Results
- Command: `addpeer 127.0.0.1 37021 First-CLI`
- Transfer command: `send First-CLI C:\Users\HP\Desktop\test-file.lnk`
- Transferred file size: approximately 1.4 KB.
- Source SHA-256: `E87DF8CB999F7640E187AD9B7E19C3212F54E9329E2DA6A4E1493952AD67E618`
- Received SHA-256: `E87DF8CB999F7640E187AD9B7E19C3212F54E9329E2DA6A4E1493952AD67E618`
- Result: PASS; source and received hashes match.

### Default Mock Demo
- `make` was unavailable in the Windows PowerShell environment.
- Ran the Makefile demo target's equivalent Maven command:
  `mvn -q -pl apps/fileshare-app exec:java`
- Default configuration retained:
  `backend.discovery=mock`
  `backend.transport=loopback`
  `backend.files=stub`
  `backend.engine=simulated`
- CLI startup: PASS.
- `help` command: PASS; no duplicate `addpeer` or `listen` entries.
- `quit` command: PASS.
- Build/install and demo completed successfully.

### Physical Two-Device Test
Not performed: only one physical laptop was available.
The localhost transfer above does not establish physical LAN interoperability.
Maintainer explicitly approved the same-laptop, two-process test as an exception for Issue #29. This verifies localhost transfer only, not physical LAN interoperability.
