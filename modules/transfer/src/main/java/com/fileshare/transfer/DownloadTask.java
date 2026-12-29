package com.fileshare.transfer;

import com.fileshare.contracts.model.TransferSession;
import com.fileshare.contracts.model.TransferStatus;
import com.fileshare.contracts.port.FileService;
import com.fileshare.contracts.port.PeerConnection;
import com.fileshare.contracts.port.TransferStore;
import com.fileshare.contracts.protocol.MessageType;
import com.fileshare.contracts.protocol.ProtocolMessage;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.concurrent.CancellationException;

/**
 * Receiver side after accepting a transfer.
 *
 * Receives exactly the expected number of bytes, writes them to a temporary
 * .part file, calculates SHA-256 incrementally, verifies the sender's
 * TRANSFER_COMPLETE message, and publishes the file only after verification.
 */
public class DownloadTask implements Runnable {

    private final TransferSession session;
    private final PeerConnection connection;
    private final FileService files;
    private final Path destinationDir;
    private final int bufferSize;
    private final TransferStore store;

    public DownloadTask(
            TransferSession session,
            PeerConnection connection,
            FileService files,
            Path destinationDir,
            int bufferSize) {

        this(session, connection, files, destinationDir, bufferSize, null);
    }

    /**
     * Constructor with an optional TransferStore for validated status
     * transitions and progress notifications.
     */
    public DownloadTask(
            TransferSession session,
            PeerConnection connection,
            FileService files,
            Path destinationDir,
            int bufferSize,
            TransferStore store) {

        this.session = Objects.requireNonNull(session, "session");
        this.connection = Objects.requireNonNull(connection, "connection");
        this.files = Objects.requireNonNull(files, "files");
        this.destinationDir = Objects.requireNonNull(destinationDir, "destinationDir");

        if (bufferSize <= 0) {
            throw new IllegalArgumentException("bufferSize must be positive");
        }

        this.bufferSize = bufferSize;
        this.store = store;
    }

    @Override
    public void run() {

        Path partFile = null;
        Path finalizedFile = null;
        boolean completed = false;

        try {
            if (!transitionToRunning()) {
                if (!session.status().isTerminal()) {
                    fail("Unable to start download: status transition was rejected");
                }
                return;
            }

            session.progress().start();

            partFile = files.partFileFor(
                    destinationDir,
                    session.file().fileName());

            MessageDigest digest = createSha256Digest();

            try (OutputStream output = java.nio.file.Files.newOutputStream(
                    partFile,
                    StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS)) {

                InputStream input = connection.rawInput();

                byte[] buffer = new byte[bufferSize];
                long remaining = session.file().sizeBytes();

                while (remaining > 0) {

                    checkCancellation();

                    int bytesToRead = (int) Math.min(buffer.length, remaining);
                    int bytesRead = input.read(buffer, 0, bytesToRead);

                    if (bytesRead == -1) {
                        throw new EOFException(
                                "Connection closed before all file bytes were received");
                    }

                    if (bytesRead == 0) {
                        int singleByte = input.read();

                        if (singleByte == -1) {
                            throw new EOFException(
                                    "Connection closed before all file bytes were received");
                        }

                        output.write(singleByte);
                        digest.update((byte) singleByte);
                        session.progress().add(1);
                        remaining--;
                    } else {
                        output.write(buffer, 0, bytesRead);
                        digest.update(buffer, 0, bytesRead);
                        session.progress().add(bytesRead);
                        remaining -= bytesRead;
                    }

                    publishProgress();
                }
            }

            checkCancellation();

            ProtocolMessage completion;

            try {
                completion = connection.receive();
                if (completion.type() == MessageType.TRANSFER_COMPLETE) {
                    completion.validate();
                }
            } catch (com.fileshare.contracts.protocol.ProtocolException exception) {
                throw new IOException(
                        "Failed to receive transfer completion message",
                        exception);
            }

            if (completion.type() == MessageType.CANCEL) {
                throw new CancellationException("Transfer cancelled by sender");
            }

            if (completion.type() != MessageType.TRANSFER_COMPLETE) {
                throw new IOException(
                        "Expected TRANSFER_COMPLETE but received " + completion.type());
            }

            if (!session.transferId().equals(completion.transferId())) {
                throw new IOException("Transfer ID mismatch");
            }

            if (!transitionToVerifying()) {
                throw new CancellationException("Transfer is no longer active");
            }

            byte[] calculatedBytes = digest.digest();
            String calculatedHash = HexFormat.of().formatHex(calculatedBytes);
            String expectedHash = session.file().sha256();

            if (!hashesEqual(calculatedBytes, expectedHash)) {

                fail("integrity check failed");

                connection.send(
                        ProtocolMessage.hashResult(
                                session.transferId(),
                                false,
                                calculatedHash));

                return;
            }

            checkCancellation();

            // Publish the verified file and retain its ownership for rollback.
            finalizedFile = files.finalizeDownload(
                    partFile,
                    destinationDir,
                    session.file().fileName());

            connection.send(
                    ProtocolMessage.hashResult(
                            session.transferId(),
                            true,
                            calculatedHash));

            session.setMessage("SHA-256 verified");

            if (!transitionTo(TransferStatus.COMPLETED)) {
                throw new IllegalStateException(
                        "Failed to mark transfer as COMPLETED");
            }

            completed = true;

        } catch (CancellationException exception) {

            cancel();

        } catch (IOException | RuntimeException exception) {

            fail(exception.getMessage() == null
                    ? "Download failed"
                    : exception.getMessage());

        } finally {

            try {
                if (finalizedFile != null) {

                    if (completed) {
                        confirmCompletedDownload(finalizedFile);
                    } else {
                        files.rollbackFinalizedDownload(finalizedFile);
                    }

                } else if (partFile != null) {
                    files.deletePartFile(partFile);
                }

            } catch (IOException | RuntimeException cleanupException) {

                session.setMessage(
                        session.message().map(message -> message + "; ").orElse("")
                                + "File cleanup failed: "
                                + cleanupException.getMessage());

                publishProgress();

            } finally {
                connection.close();
            }
        }
    }

    private static boolean hashesEqual(byte[] calculatedBytes, String expectedHex) {
        if (!isLowerHex64(expectedHex)) {
            return false;
        }
        return MessageDigest.isEqual(calculatedBytes, HexFormat.of().parseHex(expectedHex));
    }

    private static boolean isLowerHex64(String value) {
        if (value == null || value.length() != 64) {
            return false;
        }
        for (int i = 0; i < 64; i++) {
            char c = value.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
                return false;
            }
        }
        return true;
    }

    private void confirmCompletedDownload(Path finalizedFile) throws IOException {
        try {
            files.confirmFinalizedDownload(finalizedFile);
        } catch (IOException firstFailure) {
            // Acknowledgment and completion succeeded. Never roll back verified
            // data just because its private ownership cleanup failed.
            try {
                files.confirmFinalizedDownload(finalizedFile);
            } catch (IOException retryFailure) {
                IOException failure = new IOException(
                        "Confirmation failed for " + finalizedFile
                                + " after retry: " + retryFailure.getMessage()
                                + ". Retry confirmation using the same file service and path.",
                        retryFailure);
                failure.addSuppressed(firstFailure);
                throw failure;
            }

            session.setMessage(
                    session.message().map(message -> message + "; ").orElse("")
                            + "File cleanup initially failed for " + finalizedFile
                            + ": " + firstFailure.getMessage() + "; retry succeeded");
            publishProgress();
        }
    }

    private MessageDigest createSha256Digest() {

        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(
                    "SHA-256 algorithm is unavailable",
                    exception);
        }
    }

    private boolean transitionToRunning() {

        TransferStatus current = session.status();

        if (current.isTerminal()) {
            return false;
        }

        if (store == null) {
            session.setStatus(TransferStatus.RUNNING);
            return true;
        }

        if (current == TransferStatus.PENDING) {
            if (!store.transition(session, TransferStatus.CONNECTING)) {
                return false;
            }
        }

        if (session.status() == TransferStatus.CONNECTING) {
            return store.transition(session, TransferStatus.RUNNING);
        }

        return session.status() == TransferStatus.RUNNING;
    }

    private boolean transitionToVerifying() {

        if (session.status().isTerminal()) {
            return false;
        }

        if (store == null) {
            session.setStatus(TransferStatus.VERIFYING);
            return true;
        }

        return store.transition(session, TransferStatus.VERIFYING);
    }

    private boolean transitionTo(TransferStatus status) {

        if (session.status().isTerminal()) {
            return session.status() == status;
        }

        if (store == null) {
            session.setStatus(status);
            return true;
        }

        return store.transition(session, status);
    }

    private void publishProgress() {

        if (store != null) {
            store.publish(session);
        }
    }

    private void checkCancellation() {

        if (Thread.currentThread().isInterrupted()
                || session.status() == TransferStatus.CANCELLED) {

            throw new CancellationException("Download cancelled");
        }
    }

    private void fail(String reason) {

        if (session.status().isTerminal()) {
            return;
        }

        session.setMessage(reason);

        if (!transitionTo(TransferStatus.FAILED)) {
            // Preserve the store's state instead of forcing an invalid transition.
            publishProgress();
        }
    }

    private void cancel() {

        if (session.status().isTerminal()) {
            return;
        }

        if (!transitionTo(TransferStatus.CANCELLED)) {
            session.setMessage(
                    "Cancellation requested but status transition was rejected");
            publishProgress();
        }
    }
}
