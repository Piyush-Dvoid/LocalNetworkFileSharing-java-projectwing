# network (M3)

Moves connections between devices and defines the wire protocol framing.

| Class | Status |
|---|---|
| `LoopbackTransport` (+ `LoopbackNetwork`, `LoopbackConnection`, `BytePipe`) | working - default backend `loopback`, in-memory, no sockets |
| `TcpTransport`, `TcpServer`, `TcpConnection` | TCP backend |
| `ProtocolCodec` | Length-prefixed framing, see `docs/protocol.md` |
| `TransportRegistry` | working - `loopback`, `default`, `tcp` |
| `AbstractTransportTest` | contract test every transport must pass (loopback passes; `TcpTransportTest` extends it) |

Switch backend: `backend.transport=tcp` in `config/pipeline.properties`.
Depends on: `contracts` only (tests must not use other modules either).

## TCP handshake demo

The demo exchanges one request and one decision, then closes the connection.
It uses a zero-byte example file and does not transfer file contents.

From the repository root, build the network module and its dependencies on each
laptop with `mvn -pl modules/network -am install -DskipTests`.

On the receiving laptop, run the following command and allow the chosen TCP
port through the local firewall if prompted.

```powershell
mvn -q -pl modules/network exec:java "-Dexec.mainClass=com.fileshare.network.HandshakeDemo" "-Dexec.args=listen 37021"
```

On the sending laptop, replace the example address with the receiver's LAN IP.

```powershell
mvn -q -pl modules/network exec:java "-Dexec.mainClass=com.fileshare.network.HandshakeDemo" "-Dexec.args=send 192.168.1.10 37021"
```

The receiver enters `y` to accept or `n` to reject. Both terminals print the
messages sent and received. Restart the listener and repeat to demonstrate the
other decision. `listen` without a port uses 37021. Both devices must be able to
reach the selected port over the LAN.

The standalone demo uses TCP directly. To select TCP for the full application,
set `backend.transport=tcp` in `config/pipeline.properties`. The default remains
`loopback`.

Automated integration tests verify acceptance and rejection using real TCP
connections on the loopback interface. The contributor also reported completing
both decisions manually using two terminals on one laptop. Verification between
two physical laptops remains pending.
