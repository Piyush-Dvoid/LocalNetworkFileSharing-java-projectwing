# Edge-Case Transfer Test Report (Issue #46)

## Scope

Verification of file-size boundaries, 2 GiB streaming memory usage, filename edge
cases, failure/disconnect handling, receiver limits, and cancellation timing across
the real discovery -> TCP -> file -> transfer pipeline.

Default chunk size: `65,536` bytes (`AppConfig.DEFAULT_BUFFER_SIZE`).

## Test Environment

- **Date:** 2027-01-01
- **OS:** Windows (`C:\LocalNetworkFileSharing-java-projectwing`)
- **JDK:** OpenJDK `21.0.12.1` LTS (`Microsoft-14941484`, build `21.0.12.1+1-LTS`)

## Commands Executed

- App edge-case & integration tests:
  ```bash
  mvn -B -pl apps/fileshare-app -am test -Dtest=EdgeCaseIntegrationTest,PipelineIntegrationTest -Dsurefire.failIfNoSpecifiedTests=false
  ```
  Result: `Tests run: 17, Failures: 0, Errors: 0, Skipped: 0` (`BUILD SUCCESS`, `10.110 s`).

- Opt-in 2 GiB bounded-heap test (~4.2 GiB free disk required):
  ```bash
  mvn -B -pl apps/fileshare-app -am test -Dtest=LargeFileTransferTest -Dsurefire.failIfNoSpecifiedTests=false -DlargeTransfer=true -DargLine=-Xmx64m
  ```
  Result: `Tests run: 1, Failures: 0, Errors: 0, Skipped: 0` (`BUILD SUCCESS`, `14.575 s`).

- Full automated build (all 10 modules):
  ```bash
  mvn -B verify
  ```
  Result: All 10 modules `SUCCESS` (`30.698 s`). `fileshare-app`: `Tests run: 29, Failures: 0, Errors: 0, Skipped: 1` (opt-in `LargeFileTransferTest` skipped without `-DlargeTransfer=true`).

## Test Matrix

| Case | Test Class & Method | Layer | Result | Notes / Known Limitations |
|---|---|---|---|---|
| Empty file (0 B) | `EdgeCaseIntegrationTest.transfersEmptyFile` (also `NetworkTransferEngineTest.transfersEmptyFile`) | App loopback / Transfer | PASS | Verified `COMPLETED`, `"SHA-256 verified"`, empty output file, no `.part` leftovers. |
| 1-byte file | `EdgeCaseIntegrationTest.transfersOneByteFile` | App loopback | PASS | Exact content and SHA-256 verified on both sides. |
| Chunk - 1 (65,535 B) | `EdgeCaseIntegrationTest.transfersChunkMinusOneFile` | App loopback | PASS | Just below `AppConfig.DEFAULT_BUFFER_SIZE` (64 KiB). |
| Exact 1 chunk (65,536 B) | `EdgeCaseIntegrationTest.transfersExactOneChunkFile` | App loopback | PASS | Exact `AppConfig.DEFAULT_BUFFER_SIZE` boundary. |
| Chunk + 1 (65,537 B) | `EdgeCaseIntegrationTest.transfersChunkPlusOneFile` | App loopback | PASS | Forces a 2-chunk transfer with a 1-byte trailing read. |
| Large file >= 2 GB (memory check) | `LargeFileTransferTest.transfersTwoGibibytesEndToEndWithBoundedHeap` | App loopback (opt-in) | PASS | `2,147,483,648` B (2 GiB), `5.74 s`, `356.8 MiB/s`, `maxHeap=64.0 MiB`, `peakSampledUsedHeap=16.7 MiB`. Skipped by default unless `-DlargeTransfer=true`. |
| Duplicate file name on receiver | `EdgeCaseIntegrationTest.renamesDuplicateFileNamesWithoutOverwriting` | App loopback | PASS | Sent `duplicate.txt` three times; verified `duplicate.txt`, `duplicate (1).txt`, and `duplicate (2).txt` retain distinct contents. |
| File name with spaces and Unicode | `EdgeCaseIntegrationTest.transfersFileNameWithSpacesAndUnicode` | App loopback | PASS | Transferred `"my report résumé 日本語.txt"` with exact name, content, and hash. See known limitations for disallowed names. |
| Receiver rejects (user decision) | `PipelineIntegrationTest.rejectsIncomingTransfer` | App loopback | PASS | Verified `REJECTED` and rejection reason delivered to sender. |
| Receiver rejects (`maxFileSizeBytes`) | `EdgeCaseIntegrationTest.rejectsOversizedFileBeforeHandlerRuns` (also `NetworkTransferEngineTest.rejectsRequestExceedingMaxFileSizeBeforeAnyBytesAreSent`) | App loopback / Transfer | PASS | Rejected with `"file too large"` before handler ran or bytes were sent. |
| Receiver unreachable | `EdgeCaseIntegrationTest.failsWhenReceiverIsUnreachable` | App loopback | PASS | Unbound loopback TCP port; transitioned to `FAILED` with message. |
| Sender disappears mid-transfer | `EdgeCaseIntegrationTest.failsAndCleansUpWhenSenderDisappearsMidTransfer` | App loopback (TCP proxy) | PASS | Aborted sockets after 128 KiB of 512 KiB; both sides `FAILED`, no published file, `.part` and ownership metadata cleaned up. |
| Receiver disk full | `NetworkTransferEngineTest.rejectsRequestWhenUsableSpaceIsInsufficientBeforeAnyBytesAreSent` (`allowsRequestWhenUsableSpaceExactlyMatchesFileSize`) | Transfer (injected `FreeSpaceSupplier`) | PASS (`modules/transfer` in `mvn -B verify`) | Tested with an injected supplier rather than filling a real disk. See known limitations. |
| Cancel — early stage (awaiting approval) | `EdgeCaseIntegrationTest.cancelsAtEarlyStageWhileAwaitingApproval` | App loopback | PASS | Framed `CANCEL` before `TRANSFER_ACCEPT`; both sides transitioned to `CANCELLED`. |
| Cancel — middle stage (raw transfer) | `PipelineIntegrationTest.cancellationReachesReceiver` | App loopback | PASS | Sender `CANCELLED`, receiver `FAILED`, `.part` and ownership files removed. |
| Cancel — late stage (near completion) | `EdgeCaseIntegrationTest.cancelsAtLateStageNearCompletion` | App loopback (TCP proxy) | PASS | Held after 50 MiB of 64 MiB (`>= 75%` received), cancelled sender and released proxy without forcing a drop; receiver `FAILED` with full cleanup. |
| Post-offer file modification | `PipelineIntegrationTest.failsWhenFileChangesAfterTransferOffer` | App loopback | PASS | Source modified after offer; transfer failed and no file was published. |
| Concurrent transfers | `PipelineIntegrationTest.completesTwoConcurrentTransfers` | App loopback | PASS | Both files transferred and verified simultaneously. |

## Opt-In 2 GiB Run Output

```text
LargeFileTransferTest: size=2147483648 bytes (2 GiB), elapsed=5.74 s, throughput=356.8 MiB/s, maxHeap=64.0 MiB, peakSampledUsedHeap=16.7 MiB
```

## Full Reactor Summary (`mvn -B verify`)

| Module | Status | Time |
|---|---|---|
| Local Network File Sharing | SUCCESS | 0.003 s |
| contracts | SUCCESS | 3.000 s |
| concurrency | SUCCESS | 0.863 s |
| discovery | SUCCESS | 3.679 s |
| network | SUCCESS | 2.635 s |
| file | SUCCESS | 1.716 s |
| transfer | SUCCESS | 11.395 s |
| ui-cli | SUCCESS | 0.825 s |
| ui-javafx | SUCCESS | 0.805 s |
| fileshare-app | SUCCESS | 5.640 s |

## Known Limitations

1. **Disk-full check is advisory (`FileStore.getUsableSpace()`):** Checked against the resolved destination directory after approval and before `TRANSFER_ACCEPT`. It is an OS hint rather than a hard reservation, and `Files.createDirectories(directory)` runs before the check so a rejected request may leave an empty folder behind. Automated CI does not fill a real disk; coverage uses an injected `FreeSpaceSupplier` in `modules/transfer`.
2. **Filename restrictions (`ValidationUtils`):** Names with path traversal (`..`), drive-qualified prefixes, ISO control/format characters, unpaired surrogates, misleading slash code points (`U+2215`, `U+2044`, `U+29F8`), `< > : " | ? *`, trailing dots or spaces, Windows reserved device names (`CON`, `PRN`, `AUX`, `NUL`, `COM1`-`COM9`, `LPT1`-`LPT9`), or length exceeding 255 UTF-8 bytes are intentionally rejected.
3. **2 GiB test is opt-in:** `LargeFileTransferTest` requires `-DlargeTransfer=true` and ~4.2 GiB free disk, so default `mvn -B verify` compiles and skips it. (The existing 1 GiB task-level opt-in test, `UploadDownloadLargeFileTest`, was not separately executed in this run.)
4. **Hard-link requirement:** `LocalFileService` uses hard links for `.part` ownership and atomic non-overwriting publication, so destination directories need a hard-link-capable filesystem.
5. **No resume after disconnect:** `RESUME_REQUEST` is unsupported in MVP; abrupt mid-transfer disconnects fail and delete `.part` data instead of resuming.
6. **Late-stage cancel vs. final frame:** Once a transfer completes SHA-256 verification and publishes, cancellation is a no-op (covered by `NetworkTransferEngineTest.cancellingCompletedTransferIsANoOp`).
