# Wire Protocol (DRAFT v1 — PROPOSED)

Status: **PROPOSED — OWNER REVIEW REQUIRED**. This document is not agreed or
approved. Final wire IDs, field rules, ordering, and transport details require
approval from the discovery, network/TCP, and transfer owners. Do not implement
unresolved proposals as final decisions.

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

### 2.1 Proposed encoding

A discovery datagram contains the following fields in exactly this order:

| Order | Field | Encoding | Proposed rule |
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

Each TCP control frame has this proposed layout:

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

### 3.2 Proposed message IDs

The following explicit IDs are proposed for owner review. They must not be
derived from Java enum ordinals.

| Proposed wire ID | Message type |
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

**OPEN — NETWORK OWNER:** Approve the explicit IDs and confirm that they are
reserved permanently once released.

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
| `HASH_RESULT` | receiver -> sender | `ok`, `calculatedSha256` | none |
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
| `calculatedSha256` | String | Proposed: always present; exactly 64 lowercase hexadecimal characters |
| `offset` | Base-10 integer string | Non-negative byte offset; reserved for resume support |

For `sizeBytes` and `offset`, decimal values MUST use ASCII digits in canonical form: `0` or `[1-9][0-9]*`. Reject signs, whitespace, leading zeros, and values greater than `9223372036854775807` (`Long.MAX_VALUE`). `sizeBytes` may be zero.

The proposed `sizeBytes` name aligns with `FileMetadata.sizeBytes`.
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

The receiver reports the integrity verification result. `ok=true` means the
computed SHA-256 matched the requested digest. `ok=false` means verification
failed. The receiver must not publish a failed or incomplete file under its
final name.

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

This message is reserved for a future resume feature and is not part of the
MVP. MVP implementations must not claim to support resumed transfers.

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

**OPEN — NETWORK AND TRANSFER OWNERS:** Confirm how framed control messages
and the raw byte stream are separated on one TCP connection, including how
`TRANSFER_COMPLETE` and `HASH_RESULT` are exchanged after raw data. The
`PeerConnection` API exposes control-message operations and raw streams, but
the physical TCP multiplexing rule must be explicit before codec
implementation.

## 5. Message ordering and connection lifecycle

The following is the proposed MVP state sequence:

| Stage | Sender may send | Receiver may send |
|---|---|---|
| Request | `TRANSFER_REQUEST` | wait for request |
| Decision | wait | `TRANSFER_ACCEPT` or `TRANSFER_REJECT` |
| Data | exactly the declared raw bytes | receive exactly the declared bytes |
| Completion | `TRANSFER_COMPLETE` | verify integrity |
| Result | wait | `HASH_RESULT` |
| Terminal | close | close |

A message received in a state where it is not permitted is a protocol-order
violation. The connection is closed and the transfer is failed or cancelled
as appropriate.

A `TRANSFER_REJECT` is a valid application-level response to a request.
Malformed messages and invalid message ordering are protocol errors, not
ordinary rejection responses.

**OPEN — TRANSFER OWNER:** Confirm the precise terminal status and cleanup
rules for cancellation, rejection, timeout, and integrity failure.

## 6. Sequence diagrams

The diagrams describe the proposed logical exchange. The physical TCP
separation between framed control messages and raw data remains an owner
review item.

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

| Condition | Proposed behavior |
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
| Receiver declines a valid request | Send `TRANSFER_REJECT`; close connection |
| Local cancellation during raw transfer | Close connection; initiator records `CANCELLED`, remote peer records `FAILED`; delete incomplete `.part` |
| Unexpected peer disconnect | Mark `FAILED`; delete incomplete `.part` |
| Hash mismatch | Send `HASH_RESULT(ok=false)` if possible; mark `FAILED`; do not publish final file |
| Destination publication failure | Mark `FAILED`; do not report completion; clean temporary data where possible |
| Unsupported `RESUME_REQUEST` in MVP | Do not resume; close or reject as unsupported; mark `FAILED` |
| TCP timeout | Mark `FAILED`; close connection and clean incomplete temporary data |

`ProtocolException` is the shared checked exception for malformed, oversized,
or semantically invalid protocol input. Transport-level I/O failures remain
`IOException`.

## 9. Timeouts

The existing `AppConfig` defines discovery and peer timeout settings, but it
does not currently define TCP connect, control-frame read, or data-read
inactivity timeout fields.

Proposed MVP defaults for owner approval:

| Timeout | Proposed default | Meaning |
|---|---:|---|
| TCP connect | 5 seconds | Maximum time to establish a peer connection |
| Control-frame read | 30 seconds | Maximum inactivity while waiting for the next control frame |
| Data-read inactivity | 30 seconds | Maximum period without receiving file data |

These values are proposals, not yet agreed or implemented settings. The
network and transfer owners must approve them and confirm configurability
through `AppConfig` before they become normative.

A timeout marks the transfer `FAILED`, closes the connection, and removes
incomplete temporary data. `TransferStatus` has no separate `TIMED_OUT`
state; the failure reason should identify the timeout.
## 10. Open decisions before approval

The following decisions require review and agreement:

1. Approve explicit stable wire IDs; do not use `MessageType.ordinal()`.
2. Confirm UDP `deviceId` maps to `Peer.peerId`.
3. Confirm UDP string encoding, maximum lengths, and the 512-byte datagram cap.
4. Confirm deterministic TCP field ordering and duplicate-key rejection.
5. Confirm the exact physical separation or multiplexing of control frames
   and raw file data on TCP.
6. Confirm cancellation behavior in both directions and temporary-file cleanup.
7. Confirm whether `HASH_RESULT` always includes `calculatedSha256`, including
   on failure.
8. Confirm MVP timeout values and configurability.
9. Confirm that `RESUME_REQUEST` is excluded from MVP.
10. Confirm that protocol version negotiation is deferred.

## 11. Approval and change policy

This document remains a proposal until the discovery, network/TCP, and
transfer owners have reviewed the message definitions, ordering, and sequence
diagrams, and the project lead has accepted the resulting specification.

After approval, update this status to **v1 - agreed** and record the approval
in the pull request. Changes to an agreed wire format require review by the
affected module owners.

After all open decisions above are resolved and approved, the network `ProtocolCodec` must be implementable from this document without guessing field order, field encoding, frame boundaries, or validation rules.
