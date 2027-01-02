# Security Review (v1)

## Security model

The application transfers files directly between devices on a local network.
The network and discovered peers must be treated as untrusted. Discovery does
not authenticate a device or prove that it is trustworthy.

## Implemented mitigations

### Input and protocol validation
- TCP control frames are limited to 65,536 bytes.
- Invalid frame lengths, malformed payloads, duplicate fields, unknown
  message types and truncated frames are rejected.
- Transfer filenames are normalized and validated. Traversal components,
  absolute-path forms, control characters and reserved device names are
  rejected or stripped to a safe basename.
- File sizes must be non-negative and within the configured maximum.
- SHA-256 values must contain exactly 64 lowercase hexadecimal characters.
- Untrusted paths are checked against the destination directory, including
  existing symbolic links.

### File handling
- Incoming files use application-generated temporary filenames.
- Temporary-file ownership is tracked.
- Final publication avoids overwriting existing files.
- Received content is verified using SHA-256 before successful completion.
- Failed or cancelled transfers clean up owned temporary files.

### Network and resource limits
- TCP frames have a fixed maximum size.
- Connections use inactivity and transfer-phase deadlines.
- Slow trickle reads cannot extend a phase deadline indefinitely.
- Worker execution uses a bounded pool: 16 workers and a queue of 100
  tasks by default.
- Rejected connection-handler submissions close the corresponding socket.
- Server shutdown closes active and queued client connections.

## User and deployment precautions

- Run the application only on trusted local networks.
- Allow UDP discovery (default port 37020) and TCP transfer (default port
  37021) only on networks where file sharing is intended.
- Review incoming transfer requests before accepting them.
- Use a destination directory controlled by the local user.
- Keep the application and its dependencies updated.

## Known limitations and residual risks

- **No encryption:** TCP file data and control messages are not encrypted.
  Other devices able to observe network traffic may read transferred data.
- **No peer authentication:** A discovered or manually entered peer is not
  cryptographically authenticated. A malicious device may impersonate a peer.
- **No message authentication:** SHA-256 verifies file-content integrity
  against the requested digest; it does not establish who sent the file.
- **Trusted destination directory:** Filesystem checks reduce traversal and
  symlink risks but cannot eliminate every race with a concurrently modified
  destination directory.
- **Local resource exhaustion:** Bounded workers and queues limit task
  concurrency, but operating-system socket and network resource exhaustion
  remain possible.
- **No negotiated TCP protocol version:** Protocol version negotiation is
  deferred from the MVP.

## Scope

These mitigations reduce common input-validation, path-traversal and resource
exhaustion risks. They do not make transfers safe against malicious peers or
an attacker with access to the local network. Do not use this MVP to transfer
sensitive information over untrusted networks.

## Automated regression coverage

The following automated tests exercise the security controls described above, including network-facing malicious-request and connection-flood regression tests.

### Input validation and filesystem safety
- `ValidationUtilsTest`: `rejectsTraversalAndDrivePaths`,
  `rejectsEmptyControlAndUnsafeNames`, `validatesFileSizes`,
  `rejectsPathsOutsideDirectory`, `rejectsSymbolicLinkEscapingDirectory`.
- `ProtocolMessageTest`: `invalidMessages`.
- `LocalFileServiceTest`: `partFileRejectsInvalidFileName`,
  `finalizeDownloadRejectsPathTraversalFilename`,
  `finalizeDownloadRejectsPartFileOutsideTargetDirectory`,
  `finalizeDownloadRejectsSymbolicLinkPartFile`,
  `rollbackFinalizedDownloadDeletesPublishedFile`,
  `confirmFinalizedDownloadKeepsPublishedFile`,
  `finalizeDownloadDoesNotOverwriteExistingFile`.

### TCP protocol robustness and slow connections
- `ProtocolCodecTest`: `rejectsOversizedAndNegativeLengthsBeforeReadingPayload`,
  `rejectsOneMegabyteGarbageWithoutLargeAllocation`,
  `rejectsDuplicateKeys`, `rejectsTrailingBytes`,
  `rejectsFramesContainingSemanticallyInvalidMessages`.
- `TcpConnectionTest`: `phaseDeadlineIsNotExtendedByTricklingData`,
  `malformedFrameClosesConnection`, `garbageFrameClosesConnection`,
  `oversizedFrameLengthClosesConnection`, `receiveTimesOutAndClosesConnection`,
  `closeUnblocksPendingRead`.

### Bounded workers and connection lifecycle
- `TaskExecutorTest`: `rejectsTasksWhenWorkerPoolAndQueueAreFull`,
  `oneHundredTasksNeverExceedConfiguredWorkerLimit`,
  `shutdownIsIdempotentAndRejectsNewTasks`.
- `TcpServerTest`: `stopClosesActiveClientConnections`,
  `stopClosesConnectionsWithQueuedHandlers`,
  `keepsAcceptingAfterHandlerFails`.
- `PipelineIntegrationTest`: `boundsWorkersAndRecoversAfterConnectionFlood`.

### Transfer approval and cleanup
- `NetworkTransferEngineTest`: `rejectsRequestExceedingMaxFileSizeBeforeAnyBytesAreSent`,
  `rejectsRequestWhenUsableSpaceIsInsufficientBeforeAnyBytesAreSent`,
  `senderCancelDuringDownloadLeavesNoPartFile`,
  `senderCancelNearCompletionLeavesNoPartFile`,
  `receiverCancelDuringDownloadLeavesNoPartFile`,
  `senderDisconnectWhileAwaitingApprovalFails`,
  `truncatedMessageWhileAwaitingApprovalFails`.
- `PipelineIntegrationTest`: `rejectsMaliciousTransferRequestsOverRealTcp`,
  `rejectsIncomingTransfer`,
  `cancellationReachesReceiver`,
  `failsWhenFileChangesAfterTransferOffer`,
  `completesTwoConcurrentTransfers`.

### Verification
The full Maven reactor verification completed successfully on 2027-01-01:
`mvn -B verify` - all 10 modules successful, with no test failures or errors.
