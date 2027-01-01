# Throughput benchmark (#49)

## Method
`apps/fileshare-app/src/bench/java/TransferBenchmark.java` is a standalone harness, not part of the build or tests.
It reproduces the file-byte path (read, optional SHA-256, TCP socket, optional SHA-256, write to disk).
It does not run `NetworkTransferEngine`, so protocol framing, approval and progress publishing are not measured.
Each figure is the median of 3 runs, timed from connect until the receiver confirms the last byte was written.
Writes are not forced to disk, so OS caching affects the numbers.

```
java apps/fileshare-app/src/bench/java/TransferBenchmark.java loopback 256
java apps/fileshare-app/src/bench/java/TransferBenchmark.java server            # receiver
java apps/fileshare-app/src/bench/java/TransferBenchmark.java client <HOST> 20  # sender
```

These measurements are exploratory: three runs per configuration, on one pair of laptops and one network.
They are not definitive performance rankings.

### Hashing
In the "+ hash" columns, sender and receiver each compute SHA-256 only to measure its CPU cost.
The digests are never exchanged or compared, so the harness does not verify file integrity.

### Stream and channel modes
Both use the same socket code, chunk-sized byte array and hashing. Only file access differs.

| Side | Stream | Channel |
|---|---|---|
| Sender (read) | `BufferedInputStream` over `Files.newInputStream`, buffer = chunk size | `FileChannel.read` into the byte array |
| Receiver (write) | `BufferedOutputStream` over a channel-backed stream, buffer = chunk size | `FileChannel.write` of each socket read |

Each sender read asks for a full chunk, so `BufferedInputStream` normally passes it straight through.
On the receiver, socket reads can be shorter than a chunk: stream mode may combine them into fewer file writes,
while channel mode writes each one immediately. This is not a comparison of zero-copy or direct-buffer I/O.

## Smoke test
The harness is not compiled or run by `mvn -B verify`. After changing it, run from the repository root with JDK 21+:

```
java apps/fileshare-app/src/bench/java/TransferBenchmark.java loopback 1
```

It passes if it compiles, prints a table with 8 rows (8-1024 KiB) and one with 4 rows (32-256 KiB),
prints no `Receive failed` or exception, and returns to the prompt. Ignore the speeds at this size.

## Environment
- Sender (also used for loopback): AMD Ryzen 7 8840HS, 32 GB RAM, Windows 11 Home, JDK 22.0.1
- Receiver: same laptop model and specs, JDK 22.0.1
- Network: phone hotspot, 2.4 GHz, 802.11n. Traffic is relayed by the phone, so each byte crosses the air twice.

## Loopback (256 MiB, MiB/s)

| Chunk | Stream + hash | Stream, no hash | Channel + hash | Channel, no hash |
|---|---|---|---|---|
| 8 KiB | 202.7 | 266.3 | 200.1 | 270.3 |
| 16 KiB | 281.7 | 373.2 | 308.3 | 455.1 |
| 32 KiB | 410.2 | 592.5 | 408.9 | 618.4 |
| 64 KiB | 422.0 | 496.6 | 375.8 | 495.2 |
| 128 KiB | 442.1 | 659.0 | 445.5 | 687.7 |
| 256 KiB | 406.1 | 595.7 | 477.9 | 692.5 |
| 512 KiB | 500.0 | 458.2 | 491.0 | 803.1 |
| 1024 KiB | 372.4 | 760.7 | 417.8 | 744.3 |

Aggregate, channel + hash:

| Chunk | 1 transfer | 2 | 3 | 4 |
|---|---|---|---|---|
| 32 KiB | 401.6 | 739.1 | 889.8 | 1126.7 |
| 64 KiB | 287.8 | 610.0 | 1085.6 | 1373.9 |
| 128 KiB | 427.5 | 803.5 | 1169.2 | 1496.6 |
| 256 KiB | 432.8 | 779.6 | 1226.5 | 1542.7 |

## Wi-Fi (20 MiB, MiB/s)

| Chunk | Stream + hash | Stream, no hash | Channel + hash | Channel, no hash |
|---|---|---|---|---|
| 8 KiB | 2.1 | 2.3 | 2.4 | 2.3 |
| 16 KiB | 3.2 | 3.3 | 3.3 | 3.3 |
| 32 KiB | 3.3 | 3.0 | 3.2 | 3.3 |
| 64 KiB | 3.1 | 3.4 | 3.6 | 3.2 |
| 128 KiB | 3.1 | 3.3 | 3.2 | 3.2 |
| 256 KiB | 3.2 | 3.3 | 3.2 | 3.3 |
| 512 KiB | 3.3 | 3.2 | 3.2 | 3.2 |
| 1024 KiB | 3.2 | 3.3 | 3.1 | 3.3 |

Aggregate, channel + hash:

| Chunk | 1 transfer | 2 | 3 | 4 |
|---|---|---|---|---|
| 32 KiB | 3.1 | 3.4 | 3.4 | 3.4 |
| 64 KiB | 3.1 | 3.3 | 3.5 | 3.5 |
| 128 KiB | 3.5 | 3.5 | 3.5 | 2.8 |
| 256 KiB | 2.6 | 3.5 | 3.4 | 3.0 |

## Conclusion
Based on these exploratory runs:

- **Default stays at 64 KiB** (`AppConfig.DEFAULT_BUFFER_SIZE`). No code change.
- Over Wi-Fi the network is the limit. Only 8 KiB is clearly slower; chunk size, I/O style and hashing otherwise make little difference.
- On loopback, larger chunks were sometimes faster (128 KiB beat 64 KiB by about 19% for channel + hash, 1 transfer), but results are noisy and not monotonic. Since this does not show up over Wi-Fi, it does not justify a change.
- The stream and channel modes described above show no consistent winner.
- SHA-256 has a visible cost on loopback, but it is far faster than the Wi-Fi link measured here.
- Concurrent transfers raise total throughput on loopback, but add little over Wi-Fi, where they share one link.
