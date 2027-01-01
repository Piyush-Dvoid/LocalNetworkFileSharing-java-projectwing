# Wire Protocol (v1 — AGREED)

Status: **v1 — AGREED**. This document defines the agreed MVP wire protocol.
The message IDs, field rules, ordering, transport behavior, and timeout defaults below are normative.

All multi-byte numeric values use big-endian byte order. The protocol uses
explicit field encodings; Java object serialization is prohibited.

## 1. Scope and ports

| Purpose | Transport | Default |
|---|---|---:|
| Peer discovery | UDP | 37020 |
| File transfer | TCP | 37021 |

Both ports are configurable through `AppConfig`.

Discovery uses UDP datagrams. Transfer uses TCP control messages and a raw
file-data stream. File bytes are not encoded as `ProtocolMessage` fields.

The current protocol has no negotiated version field. Version negotiation is
deferred from the MVP. The UDP magic value identifies the discovery packet
format; it is not a general TCP protocol-version negotiation mechanism.

## 2. UDP discovery packet

### 2.1 Encoding

A discovery datagram contains the following fields in exactly this order:

| Order | Field | Encoding | Rule |
|---:|---|---|---|
| 1 | `magic` | `writeUTF` string | Exactly `FSHARE1` |
| 2 | `type` | unsigned byte | 0 = `DISCOVER`, 1 = `DISCOVER_RESPONSE` |
| 3 | `deviceId` | `writeUTF` string | Unique identifier for this running device instance |
| 4 | `deviceName` | `writeUTF` string | Non-empty; at most 64 characters |
| 5 | `tcpPort` | 32-bit integer | 1 through 65535 |

`DataOutputStream.writeUTF` uses Java modified UTF-8 encoding and includes a
two-byte encoded-length prefix for each string. It must not be described as
ordinary UTF-8.

The complete datagram, including all string length prefixes, must not exceed
512 bytes.

`deviceId` corresponds to the local `AppConfig.deviceId` value. A received
device ID is mapped to `Peer.peerId` in the local peer directory. The sender's
IP address is obtained from the UDP datagram source address; it is not a
separate packet field.

`lastSeen` and `PeerStatus` are local discovery state, not transmitted fields.

### 2.2 Discovery behavior

- A device periodically broadcasts `DISCOVER` according to
  `AppConfig.discoveryIntervalMs`.
- A listener receiving a valid `DISCOVER` from another device replies with a
  unicast `DISCOVER_RESPONSE` to the sender.
- A listener ignores packets whose device ID matches its own device ID.
- A valid announcement creates or refreshes the corresponding peer entry.
- The peer directory marks peers `OFFLINE` when they have not been heard from
  within the configured peer timeout.
- `ONLINE` and `OFFLINE` are local states; they are not UDP message types.
- Invalid, truncated, oversized, or unrecognized UDP datagrams are dropped.
  They must not crash the discovery listener.

### 2.3 Discovery message coverage

| Message type | Transport | Direction | Fields |
|---|---|---|---|
| `DISCOVER` | UDP | broadcast | `magic`, `type`, `deviceId`, `deviceName`, `tcpPort` |
| `DISCOVER_RESPONSE` | UDP | unicast reply | `magic`, `type`, `deviceId`, `deviceName`, `tcpPort` |

Discovery messages have an empty `transferId` in the shared
`ProtocolMessage` contract. The UDP packet encoding is separate from TCP
control-frame encoding.

## 3. TCP control frame

### 3.1 Frame layout

Each TCP control frame has the following layout:

    +----------------------+----------------------+----------------------+
    | 4-byte length        | 1-byte message type  | payload              |
    | signed big-endian    | unsigned wire ID    |                      |
    +----------------------+----------------------+----------------------+

The four-byte length prefix counts the message-type byte plus payload bytes.
It does not count the four-byte length prefix itself.

The length must be in the inclusive range `1 .. 65536`, matching
`ProtocolCodec.MAX_FRAME_BYTES`. A frame outside this range is invalid.

The payload is encoded in this order:

1. `transferId`: `DataOutputStream.writeUTF` string.
2. `fieldCount`: unsigned 16-bit count.
3. Exactly `fieldCount` key/value pairs:
   - `key`: `writeUTF` string.
   - `value`: `writeUTF` string.

All values in `ProtocolMessage.fields` are strings. Numeric and boolean
values are represented using their documented decimal or textual forms.

For deterministic encoding, field entries must be written in ascending
lexicographic key order. Decoders must reject duplicate keys.

Every `writeUTF` value must fit the encoding's 65,535-byte encoded-length
limit. The overall frame-size limit still applies.

No trailing bytes are permitted after the declared fields.

### 3.2 Message IDs

The following explicit IDs are stable and normative. Implementations must not be
derived from Java enum ordinals.

| Wire ID | Message type |
|---:|---|
| 0 | `DISCOVER` |
| 1 | `DISCOVER_RESPONSE` |
| 2 | `TRANSFER_REQUEST` |
| 3 | `TRANSFER_ACCEPT` |
| 4 | `TRANSFER_REJECT` |
| 5 | `TRANSFER_COMPLETE` |
| 6 | `HASH_RESULT` |
| 7 | `CANCEL` |
| 8 | `RESUME_REQUEST` |

The first two IDs are used in the separate UDP discovery packet format.
Only IDs 2 through 8 are TCP control messages.


### 3.3 Frame validation

A TCP decoder must:

- Read the complete four-byte length prefix before allocating the frame.
- Reject a length smaller than one or greater than 65,536.
- Read exactly the declared number of frame bytes.
- Reject unknown message IDs.
- Reject truncated payloads, invalid string encodings, duplicate field keys,
  missing required fields, and unexpected trailing bytes.
- Convert malformed or semantically invalid control messages into
  `ProtocolException`.
- Never allocate memory based on an unchecked or unbounded peer-supplied
  length.

On an invalid TCP frame, the connection is closed. The decoder must not
silently continue parsing after a malformed frame.

## 4. Message definitions

All TCP messages carry `transferId` in the common envelope. The field tables
below list only message-specific fields. Unless stated otherwise, fields not
listed for a message are forbidden.

| Message type | Direction | Required fields | Optional fields |
|---|---|---|---|
| `TRANSFER_REQUEST` | sender -> receiver | `fileName`, `sizeBytes`, `sha256` | none |
| `TRANSFER_ACCEPT` | receiver -> sender | none | none |
| `TRANSFER_REJECT` | receiver -> sender | `reason` | none |
| `TRANSFER_COMPLETE` | sender -> receiver | none | none |
| `HASH_RESULT` | receiver -> sender | `ok` | `calculatedSha256` (required when `ok=true`; optional when `ok=false`) |
| `CANCEL` | either direction | none | `reason` |
| `RESUME_REQUEST` | receiver -> sender | `offset` | none |

### 4.1 Field types and rules

| Field | Wire representation | Rule |
|---|---|---|
| `transferId` | `writeUTF` string in common envelope | Non-empty for transfer messages; identifies one transfer |
| `fileName` | String | Plain file name, not a destination path |
| `sizeBytes` | Base-10 integer string | Non-negative; zero-byte files are allowed |
| `sha256` | String | Exactly 64 lowercase hexadecimal characters |
| `reason` | String | Human-readable rejection or cancellation reason |
| `ok` | String | Exactly `true` or `false` |
| `calculatedSha256` | String | Required when `ok=true`; optional when `ok=false`; when present, exactly 64 lowercase hexadecimal characters |
| `offset` | Base-10 integer string | Non-negative byte offset; reserved for resume support |

For `sizeBytes` and `offset`, decimal values MUST use ASCII digits in canonical form: `0` or `[1-9][0-9]*`. Reject signs, whitespace, leading zeros, and values greater than `9223372036854775807` (`Long.MAX_VALUE`). `sizeBytes` may be zero.

The `sizeBytes` name aligns with `FileMetadata.sizeBytes`.
`fileName`, `sizeBytes`, and `sha256` map to the corresponding
`FileMetadata` components.

The receiver must treat all received values as untrusted input.

### 4.2 Message semantics

**TRANSFER_REQUEST**

The sender proposes a transfer and supplies the file metadata. The receiver
validates the request and asks the user or incoming-request handler for a
decision. A request does not authorize the sender to transmit file bytes.

**TRANSFER_ACCEPT**

The receiver accepts the request. The sender may begin sending exactly
`sizeBytes` raw file bytes only after receiving this message.

**TRANSFER_REJECT**

The receiver rejects the request and supplies a reason. No file bytes may be
sent for a rejected transfer. The connection is closed after the rejection
exchange.

**TRANSFER_COMPLETE**

The sender indicates that it has supplied the declared number of file bytes.
This message does not itself prove that the received file is valid.

**HASH_RESULT**

The receiver reports the integrity verification and destination publication
result. `ok=true` means the computed SHA-256 matched the requested digest and
the complete file was successfully published at the final destination.
Matching the hash alone is not sufficient for `ok=true`.

The receiver must verify the complete temporary file before publication. It
must publish the verified file according to the destination publication
rules, without overwriting an existing destination. Only after publication
succeeds may it send `HASH_RESULT(ok=true)`, which MUST include
`calculatedSha256`. If verification or publication fails, it must not send
`ok=true`; it records the transfer as `FAILED` and cleans up temporary data
where possible. It sends `HASH_RESULT(ok=false)` when the connection remains
usable. The failure result MUST include `calculatedSha256` if the digest was
calculated; otherwise, the field MUST be omitted. In particular, if integrity
verification times out before the digest is available, the receiver sends
`HASH_RESULT(ok=false)` without `calculatedSha256` if the connection remains
usable; otherwise, it closes the connection without a result. In either case,
the sender records the transfer as `FAILED` and must not assume completion.

**CANCEL**

A `CANCEL` control frame may be sent only while the connection is in a
control-message phase, not while raw file bytes are being transmitted.
Sending a framed `CANCEL` during the raw-data phase would corrupt the
declared file payload.

For MVP cancellation during raw transfer, the initiating participant closes
the TCP connection to interrupt the transfer. The initiating participant
records `CANCELLED`; the other participant treats the unexpected disconnect
as `FAILED`. The receiver deletes the incomplete `.part` file. This
disconnect-based behavior does not communicate a cancellation reason to the
remote participant.

**RESUME_REQUEST**

`RESUME_REQUEST` is unsupported in the MVP. When the sender receives this
message, it must not resume or continue the transfer and must not send a
success response. It closes the TCP connection. Both participants record the
transfer as `FAILED`; the receiver removes any incomplete `.part` file.
Implementations must not interpret connection closure as successful resumption.

### 4.3 Raw file data

After `TRANSFER_ACCEPT`, the sender transmits exactly `sizeBytes` raw bytes.
These bytes are not control frames and are not Java-serialized data.

The sender must flush the raw output after writing the declared number of
bytes, then write and flush the framed `TRANSFER_COMPLETE` message on the
same TCP connection. The receiver must read exactly `sizeBytes` raw bytes
before asking the control decoder to read the next frame. It then expects
`TRANSFER_COMPLETE`, verifies the received file, and sends the framed
`HASH_RESULT` response.

The control decoder and raw-data reader must share the same underlying
TCP input stream. The control decoder must not read ahead into raw file data;
in particular, independent buffered readers must not be layered over the
same socket input stream. The output path must preserve the stated write,
flush, and phase-transition order.

The intended storage lifecycle is:

1. Receive into a temporary `.part` file.
2. Compute SHA-256 while receiving or by reading the completed temporary file.
3. Compare the calculated digest with the requested digest.
4. Publish the file under its final name only after successful verification.
5. Never overwrite an existing destination file.

The project contracts and ADR-004 describe this intended lifecycle. The
current file-service and transfer implementations are not complete.

### 4.4 Integrity verification and corrupt-file policy

1. **Non-blocking sender pre-hash:** Before sending `TRANSFER_REQUEST`, the
   sender computes the file's SHA-256 digest on a background worker thread
   (never on the UI thread) while the session is in `CONNECTING` with session
   message `Preparing/Hashing`. Once hashing finishes, the session metadata is
   updated with the real digest and the temporary message is cleared before
   sending `TRANSFER_REQUEST`.
2. **Receiver verification:** After receiving exactly `sizeBytes` raw bytes
   and a valid `TRANSFER_COMPLETE` for the same `transferId`, the receiver
   transitions to `VERIFYING` and compares the computed SHA-256 digest bytes
   against the expected digest bytes using `MessageDigest.isEqual`
   (constant-time byte comparison).
3. **Result exchange and session display:**
   - **Match:** The receiver publishes the verified `.part` file to its final
     destination, sends `HASH_RESULT(ok=true, calculatedSha256)`, records
     `SHA-256 verified` on the session message, and transitions to `COMPLETED`.
     After confirming `ok=true` and a `MessageDigest.isEqual` match on
     `calculatedSha256`, the sender also records `SHA-256 verified` on its
     session message and transitions to `COMPLETED`.
   - **Mismatch:** The receiver records `FAILED` with session message
     `integrity check failed`, sends `HASH_RESULT(ok=false, calculatedSha256)`
     when the digest was computed and the connection remains usable (omitting
     `calculatedSha256` if unavailable, such as on verification timeout), and
     does not publish the file. The sender records `FAILED` with
     `integrity check failed` (prefixed with `Upload failed: ` in upload error
     reporting).
4. **Corrupt-file policy (delete, do not keep for diagnostics):** Corrupted
   downloads are deleted immediately and are not kept on disk for diagnostics.
   - Temporary `.part` files are deleted whenever verification fails,
     finalization fails, the transfer is cancelled, or the connection drops
     unexpectedly.
   - If a finalized file fails acknowledgment (`HASH_RESULT` send) or fails
     the transition to `COMPLETED`, the receiver rolls back (deletes) the
     finalized file so unconfirmed data is never left in the destination
     directory.
   - **Rationale:** Keeping corrupt files risks exposing broken or untrusted
     content to users and consuming disk space with unusable artifacts.
     Diagnostic context is captured instead through the `HASH_RESULT` message
     (`calculatedSha256` when available), the session failure message
     (`integrity check failed`), and application logs.


## 5. Message ordering and connection lifecycle

The following is the agreed MVP state sequence:

| Stage | Sender may send | Receiver may send |
|---|---|---|
| Request | `TRANSFER_REQUEST` | wait for request |
| Decision pending | wait or `CANCEL` | `TRANSFER_ACCEPT`, `TRANSFER_REJECT`, or `CANCEL` |
| Data | exactly the declared raw bytes | receive exactly the declared bytes |
| Completion | `TRANSFER_COMPLETE` | verify integrity and publish |
| Result | wait | `HASH_RESULT` |
| Terminal | close | close |

A framed `CANCEL` is permitted only during the decision-pending phase, after
`TRANSFER_REQUEST` and before the receiver sends `TRANSFER_ACCEPT` or
`TRANSFER_REJECT`. The sender may send it while waiting for the decision.
The receiver may send it instead of `TRANSFER_ACCEPT` or `TRANSFER_REJECT`.
A received `CANCEL` in this phase terminates the transfer as `CANCELLED` on
both participants, and the connection is closed. The receiver removes any
incomplete temporary file.

Sending `TRANSFER_ACCEPT` or `TRANSFER_REJECT` ends the decision-pending
phase. If the receiver has already sent either response before receiving a
sender's `CANCEL`, that `CANCEL` is out of order: the receiver closes the
connection and records `FAILED`; the sender records its locally initiated
cancellation as `CANCELLED`.

After `TRANSFER_ACCEPT`, the sender begins the raw-data phase. A framed
`CANCEL` is not permitted during raw data, completion, or integrity
verification. Cancellation during these phases is performed by closing the
TCP connection; the initiating participant records `CANCELLED`, and the
other participant records `FAILED` on unexpected disconnect.

A message received in a state where it is not permitted is a protocol-order
violation. The connection is closed and the transfer is failed or cancelled
as specified above.

A `TRANSFER_REJECT` is a valid application-level response to a request.
Malformed messages and invalid message ordering are protocol errors, not
ordinary rejection responses.


## 6. Sequence diagrams

The diagrams describe the agreed logical exchange.
The physical TCP separation between framed control messages and raw data follows the agreed phase ordering defined in Sections 4.3 and 5.

### 6.1 Successful transfer

```mermaid
sequenceDiagram
participant S as Sender
participant R as Receiver
S->>R: TRANSFER_REQUEST (fileName, sizeBytes, sha256)
Note over R: Validate request and ask for approval
R-->>S: TRANSFER_ACCEPT
S->>R: Raw file bytes (exactly sizeBytes)
S->>R: TRANSFER_COMPLETE
Note over R: Calculate and compare SHA-256
Note over R: Publish verified file at final destination
R-->>S: HASH_RESULT (ok=true, calculatedSha256)
Note over S,R: Close connection
```
### 6.2 Rejected transfer

```mermaid
sequenceDiagram
participant S as Sender
participant R as Receiver
S->>R: TRANSFER_REQUEST
Note over R: User or policy rejects request
R-->>S: TRANSFER_REJECT (reason)
Note over S,R: No file bytes are sent; close connection
```
### 6.3 Sender cancels

```mermaid
sequenceDiagram
participant S as Sender
participant R as Receiver
S->>R: TRANSFER_REQUEST
R-->>S: TRANSFER_ACCEPT
S->>R: Raw file bytes (possibly partial)
S-xR: Close TCP connection (sender cancellation)
Note over S: Mark local transfer CANCELLED
Note over R: Detect disconnect; delete .part; mark transfer FAILED
```
### 6.4 Receiver cancels

```mermaid
sequenceDiagram
participant S as Sender
participant R as Receiver
S->>R: TRANSFER_REQUEST
R-->>S: TRANSFER_ACCEPT
S->>R: Raw file bytes (possibly partial)
R-xS: Close TCP connection (receiver cancellation)
Note over R: Delete .part; mark local transfer CANCELLED
Note over S: Detect disconnect; mark transfer FAILED
```
### 6.5 Integrity verification failure

```mermaid
sequenceDiagram
participant S as Sender
participant R as Receiver
S->>R: TRANSFER_REQUEST
R-->>S: TRANSFER_ACCEPT
S->>R: Raw file bytes
S->>R: TRANSFER_COMPLETE
Note over R: Calculated SHA-256 does not match
R-->>S: HASH_RESULT (ok=false, calculatedSha256)
Note over R: Do not publish the final file; discard temporary file
Note over S,R: Transfer fails; close connection
```
### 6.6 Integrity verification timeout

```mermaid
sequenceDiagram
participant S as Sender
participant R as Receiver
S->>R: TRANSFER_REQUEST
R-->>S: TRANSFER_ACCEPT
S->>R: Raw file bytes
S->>R: TRANSFER_COMPLETE
Note over R: Integrity verification exceeds 120-second deadline
Note over R: Mark FAILED; do not publish; remove temporary data
alt Connection remains usable
R-->>S: HASH_RESULT (ok=false; calculatedSha256 omitted if unavailable)
else Connection unusable
R-xS: Close TCP connection without HASH_RESULT
end
Note over S: Mark transfer FAILED
```
## 7. Receiver validation

Before sending `TRANSFER_ACCEPT`, the receiver must validate:

- `transferId` is non-empty and identifies this request.
- `fileName` is non-empty and is treated as an untrusted name, never as a
  destination path.
- The filename is sanitized using the file module's validation rules.
- `sizeBytes` follows the canonical decimal format defined in Section 4.1 and fits in a Java `long`.
- If `AppConfig.maxFileSizeBytes` is greater than zero, the requested size
  does not exceed that limit. A configured value of zero means no configured
  maximum.
- Sufficient storage is available for the requested file, subject to the
  platform's available-space checks.
- `sha256` contains exactly 64 lowercase hexadecimal characters.
- The final destination remains inside the selected download directory.
- Existing destination files are never overwritten.

The receiver must safely handle path traversal attempts, reserved names,
invalid characters, and filesystem errors. Filename validation and safe
filesystem operations remain required even when a sender is another trusted
peer.

## 8. Error handling

| Condition | Behavior |
|---|---|
| Invalid UDP magic | Drop datagram |
| Unknown UDP discovery type | Drop datagram |
| Invalid or truncated UDP packet | Drop datagram |
| UDP packet exceeds 512 bytes | Drop datagram |
| Unknown TCP message ID | Throw `ProtocolException`; close connection |
| Frame length less than 1 | Throw `ProtocolException`; close connection |
| Frame length greater than 65,536 | Throw `ProtocolException`; close connection |
| Truncated TCP frame | Throw `ProtocolException`; close connection |
| Duplicate field key or malformed payload | Throw `ProtocolException`; close connection |
| Missing or invalid required field | Throw `ProtocolException`; close connection |
| Message received in wrong state | Treat as protocol-order violation; close connection |
| Receiver declines a valid request | Send `TRANSFER_REJECT`; both participants record `REJECTED`; close connection; remove incomplete `.part` if present |
| Local cancellation during raw transfer | Close connection; initiator records `CANCELLED`, remote peer records `FAILED`; delete incomplete `.part` |
| Unexpected peer disconnect | Mark `FAILED`; delete incomplete `.part` |
| Hash mismatch | Send `HASH_RESULT(ok=false)` if possible; receiver records `FAILED`; sender records `FAILED` on the failure result or unexpected disconnect; do not publish final file; remove incomplete `.part` |
| Integrity verification timeout | Receiver records `FAILED`; do not publish; remove temporary data where possible; send `HASH_RESULT(ok=false)` without `calculatedSha256` if unavailable and connection remains usable, otherwise close without a result; sender records `FAILED` |
| Destination publication failure | Receiver records `FAILED`; do not send `HASH_RESULT(ok=true)`; sender records `FAILED` on unexpected disconnect; clean temporary data where possible |
| Unsupported `RESUME_REQUEST` in MVP | Do not resume or send a success response; close connection; both participants record `FAILED`; remove incomplete `.part` |
| TCP timeout | Mark `FAILED`; close connection and clean incomplete temporary data |

`ProtocolException` is the shared checked exception for malformed, oversized,
or semantically invalid protocol input. Transport-level I/O failures remain
`IOException`.

## 9. Timeouts

The existing `AppConfig` defines discovery and peer timeout settings, but it
does not currently define TCP connect, control-frame read, or data-read
inactivity timeout fields.

Agreed MVP defaults:

| Timeout | Default | Meaning |
|---|---:|---|
| TCP connect | 5 seconds | Maximum time to establish a peer connection |
| Control-frame read | 30 seconds | Maximum inactivity while waiting for the next control frame |
| Data-read inactivity | 30 seconds | Maximum period without receiving file data |
| User acceptance | 60 seconds | Maximum time allowed for the receiver to accept or reject a request |
| Integrity verification | 120 seconds | Maximum time allowed to verify the completed temporary file |
| Socket write inactivity | 30 seconds | Maximum time a socket write may remain blocked without progress |

Timeout precedence is phase-specific:

- The 30-second control-frame read inactivity timeout applies only while a
  control frame is expected and no longer phase-specific deadline governs
  that wait.
- During receiver user-decision time, the 60-second user acceptance deadline
  governs the sender's wait for `TRANSFER_ACCEPT` or `TRANSFER_REJECT`.
  The generic 30-second control-frame read timeout MUST NOT terminate this
  acceptance wait early.
- During integrity verification, the receiver performs local verification
  and publication; no control-frame read is pending. The sender's wait for
  `HASH_RESULT` is governed by the 120-second integrity verification deadline,
  not the generic 30-second control-frame read timeout.
- The 30-second data-read inactivity timeout applies only while receiving raw
  file bytes. It does not replace the overall phase deadlines above.

If the 60-second user acceptance deadline expires, the receiver sends
`TRANSFER_REJECT` with an acceptance-timeout reason if the connection remains
usable, then closes the connection. Both participants record `REJECTED`.
If the connection is no longer usable, both record `FAILED`.

If the 120-second integrity verification deadline expires, the receiver
records `FAILED`, does not publish the file, and removes temporary data where
possible. It sends `HASH_RESULT(ok=false)` without `calculatedSha256` if the
digest is not available and the connection remains usable; otherwise, it
closes the connection without a result. The sender records `FAILED` in either
case.

A socket write that makes no progress within its deadline is treated as a
transport timeout. The connection is closed, the transfer is marked
`FAILED`, and incomplete temporary data is removed where possible. The
transport implementation must enforce a write deadline; a read timeout
alone does not bound blocked writes.

These timeout defaults are agreed and normative for the MVP. Implementations must expose the timeout settings through `AppConfig` so deployments can configure them.

Any timeout that fails an active transfer marks it `FAILED`, closes the
connection, and removes incomplete temporary data. `TransferStatus` has no
separate `TIMED_OUT` state; the failure reason should identify the timeout.
## 10. Agreed protocol decisions

The following decisions are agreed and normative for protocol v1:

1. Message IDs are the explicit stable wire IDs listed in Section 3.2. Implementations MUST NOT use `MessageType.ordinal()`.
2. UDP `deviceId` is the sender's `AppConfig.deviceId` and maps to the receiving peer's `Peer.peerId`.
3. UDP strings use Java modified UTF-8 via `DataOutputStream.writeUTF`. `deviceName` is limited to 64 characters, `tcpPort` is 1–65535, and the complete datagram MUST NOT exceed 512 bytes.
4. TCP field entries are encoded in ascending lexicographic key order. Duplicate field keys MUST be rejected.
5. Control frames and raw file bytes use the same TCP connection with strict phase separation: after `TRANSFER_ACCEPT`, exactly `sizeBytes` raw bytes are sent, followed by the framed `TRANSFER_COMPLETE`; `HASH_RESULT` follows verification. The control decoder MUST NOT read ahead into raw data.
6. A framed `CANCEL` during decision-pending marks both participants `CANCELLED`. During raw transfer, cancellation is by connection close: the initiator is `CANCELLED`, the other participant is `FAILED`. Rejection marks both `REJECTED`; incomplete temporary files are removed. Acceptance timeout produces `REJECTED` on both sides when the rejection can be delivered, otherwise `FAILED`. Integrity timeout or failure marks the transfer `FAILED`, prevents publication, and cleans temporary data where possible.
7. `HASH_RESULT.calculatedSha256` is required when `ok=true`. When `ok=false`, it is included if calculated and omitted if unavailable, including when verification times out before a digest is available.
8. MVP timeout defaults are: TCP connect 5 seconds; control-frame read inactivity 30 seconds; data-read inactivity 30 seconds; user acceptance 60 seconds; integrity verification 120 seconds; socket write inactivity 30 seconds. These settings must be configurable through `AppConfig`, with the phase precedence defined in Section 9.
9. `RESUME_REQUEST` is unsupported in MVP. On receipt, the connection is closed, both participants record `FAILED`, and incomplete temporary data is removed.
10. Protocol version negotiation is deferred from MVP. No version field is present; the UDP magic identifies the discovery packet format only.
## 11. Versioning and change policy

This document records the protocol v1 specification agreed by the project
leads. Changes to the agreed wire format require review and approval by the
project leads before implementation.

The network `ProtocolCodec` must be implementable from this document without
guessing field order, field encoding, frame boundaries, or validation rules.

