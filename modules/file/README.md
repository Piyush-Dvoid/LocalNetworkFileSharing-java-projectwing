# file (M5)

File access, destination safety and SHA-256 integrity.

| Class | Status |
|---|---|
| `StubFileService` | working - default backend `stub` (name + size, placeholder hash, writes nothing) |
| `LocalFileService` | STUB - the real backend `local` |
| `FileHasher` | implemented - streaming SHA-256 with a fixed 64 KiB buffer and lowercase hex output |
| `FileChunkReader` | implemented - bounded chunk reads, skip and position support |
| `FileChunkWriter` | implemented - chunk writes and byte counting |
| `ValidationUtils` | existing implementation |
| `FileServiceRegistry` | working - `stub`, `default`, `local` |

## Chunk I/O behavior

- `FileChunkReader` reads up to its configured buffer size and returns `-1` at EOF.
- `skip()` and `position()` support resuming from a file offset.
- `FileChunkWriter` creates a new `.part` file using `CREATE_NEW` and `WRITE`.
- Existing destination files are never silently overwritten; creation fails with `FileAlreadyExistsException`.
- `bytesWritten()` reports the total number of bytes successfully written.
- Closing the writer closes the file channel; repeated close calls are safe.

Switch backend: `backend.files=local` in `config/pipeline.properties`.
Depends on: `contracts` only. Security rule: never use a received file name as a path - always `ValidationUtils`.

## File hashing memory check

`FileHasher.sha256(Path)` reads the input through a reusable 64 KiB buffer. It does not load the complete file into memory, so the buffer size remains constant as file size increases.

Manual verification completed successfully on 2026-12-08:

- Test file size: 1,073,741,824 bytes (1 GiB), zero-filled.
- JVM heap limit: `-Xmx32m`.
- Result: hashing completed without `OutOfMemoryError`.
- SHA-256: `49bc20df15e412a64472421e13fe86ff1c5165e18b2afccf160d4dc19fe68a14`.
- Digest length: 64 lowercase hexadecimal characters.

This is a successful manual memory verification, not an automated 1 GiB test.
