# file (M5)

File access, destination safety and SHA-256 integrity.

| Class | Status |
|---|---|
| `StubFileService` | working - default backend `stub` (name + size, placeholder hash, writes nothing) |
| `LocalFileService` | STUB - the real backend `local` |
| `FileHasher` | implemented - streaming SHA-256 with a fixed 64 KiB buffer and lowercase hex output |
| `FileChunkReader`, `FileChunkWriter`, `ValidationUtils` | STUBS used by `LocalFileService` |
| `FileServiceRegistry` | working - `stub`, `default`, `local` |

Switch backend: `backend.files=local` in `config/pipeline.properties`.
Depends on: `contracts` only. Security rule: never use a received file name as a path - always `ValidationUtils`.

## File hashing memory check

`FileHasher.sha256(Path)` reads the input through a reusable 64 KiB buffer. It does not load the complete file into memory, so the buffer size remains constant as file size increases.

Manual verification for a 1 GB file:

1. Prepare or use an existing 1 GB test file.
2. Run a small Java harness that calls `FileHasher.sha256(Path)` with the file path.
3. Launch the harness with a constrained heap (for example, `-Xmx32m`).
4. Confirm that hashing completes and returns a 64-character lowercase SHA-256 digest.

This is a manual memory verification procedure, not an automated 1 GB test.