# ui-javafx (M7)

JavaFX dashboard for local device information, peers and active transfers.

| Class | Status |
|---|---|
| `FxLauncher`, `FileShareFxApp`, `MainController` | Dashboard and lifecycle |
| `DeviceController` | Peer list, status styling and manual entry |
| `TransferController` | Stub - see the transfer view issue |

Module rules require that you use only `UiServices`, never block the JavaFX thread, and update the UI via `Platform.runLater`/properties.
Run with `make gui` (or `mvn -q -pl apps/fileshare-app exec:java -Dexec.args="--gui"`).
Dependencies include only `contracts` and JavaFX.

## Device list

The device list subscribes to `PeerDirectory` changes and refreshes on the JavaFX thread. Selection is retained by
peer ID when the list changes. Offline peers are shown in muted text. The manual entry dialog accepts a numeric IP
address and TCP port, with an optional display name. Manual peers remain online until removed from the directory.

Snapshots and manual additions run on background workers. Directory events during an in-flight refresh
trigger one follow-up snapshot. The UI reuses the contracts from #10 and #15.

For a two-device check, start two instances on the same LAN with distinct device IDs and real UDP discovery.
Select the other device, confirm it stays selected during updates, then stop the other instance and check
the offline style after the configured timeout. Try adding its endpoint again and confirm it is rejected.

## Sending a file

Select an online peer and click **Send file...**. Cancelling the chooser has no effect.
The transfers panel shows preparation immediately. A JavaFX service rechecks the peer and calls
`TransferEngine.send` off the UI thread. The network engine handles hashing and connecting on
its existing workers. Closing the dashboard cancels pending preparation and removes its listener.
