# file (M5)

File access, destination safety and SHA-256 integrity.

| Class | Status |
|---|---|
| `StubFileService` | working - default backend `stub` (name + size, placeholder hash, writes nothing) |
| `LocalFileService` | STUB - the real backend `local` |
| `FileHasher` | STUB - SHA-256 implementation pending |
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