package com.fileshare.file;

import com.fileshare.contracts.config.AppConfig;
import com.fileshare.contracts.model.FileMetadata;
import com.fileshare.contracts.port.FileService;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Real local filesystem implementation of FileService.
 * Provides file metadata, safe temporary paths, and download finalization.
 */
public class LocalFileService implements FileService {

    private final AppConfig config;

    /**
     * Maps each reserved .part path to a hard link in a private ownership
     * directory.
     * The reference survives removal or replacement of the public temporary name.
     * As with final publication, this requires a hard-link-capable filesystem and
     * a trusted local destination directory (path checks are not race-free).
     */
    private final Map<Path, Path> ownedPartFiles = new ConcurrentHashMap<>();
    /**
     * Maps each published download path to its private ownership reference.
     * The reference is retained until the transfer is confirmed or rolled back.
     */
    private final Map<Path, Path> ownedFinalizedFiles = new ConcurrentHashMap<>();

    public LocalFileService(AppConfig config) {
        this.config = config;
    }

    @Override
    public FileMetadata describe(Path file, String transferId) throws IOException {
        if (file == null || !Files.isRegularFile(file) || !Files.isReadable(file)) {
            throw new IOException("Not a readable regular file: " + file);
        }

        long size = Files.size(file);

        if (config.maxFileSizeBytes() > 0 && size > config.maxFileSizeBytes()) {
            throw new IOException("File exceeds maximum allowed size");
        }

        String sha256 = FileHasher.sha256(file);

        return new FileMetadata(
                transferId,
                file.getFileName().toString(),
                size,
                sha256);
    }

    @Override
    public void deletePartFile(Path partFile) {
        if (partFile == null) {
            return;
        }

        try {
            Path candidate = partFile.toAbsolutePath().normalize();
            Path reference = ownedPartFiles.get(candidate);
            if (reference == null) {
                return;
            }

            // Only unlink the original file, not a replacement at its old name.
            if (isOwnedFile(candidate, reference)) {
                Files.deleteIfExists(candidate);
            }
            releaseOwnership(candidate, reference);
        } catch (IOException | SecurityException | IllegalArgumentException ignored) {
            // Best-effort cleanup: never throw.
        }
    }

    private static boolean isOwnedFile(Path candidate, Path reference) throws IOException {
        return Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)
                && Files.isRegularFile(reference, LinkOption.NOFOLLOW_LINKS)
                && Files.isSameFile(candidate, reference);
    }

    private void releaseOwnership(Path candidate, Path reference) throws IOException {
        Files.deleteIfExists(reference);
        Files.deleteIfExists(reference.getParent());
        ownedPartFiles.remove(candidate, reference);
    }

    @Override
    public void rollbackFinalizedDownload(Path finalizedFile) throws IOException {
        if (finalizedFile == null) {
            return;
        }

        Path candidate = finalizedFile.toAbsolutePath().normalize();
        Path reference = ownedFinalizedFiles.get(candidate);

        if (reference == null) {
            return;
        }

        try {
            // Delete only if the published path still identifies our original file.
            if (isOwnedFile(candidate, reference)) {
                Files.deleteIfExists(candidate);
            }

            releaseFinalizedOwnership(candidate, reference);
        } catch (IOException | SecurityException exception) {
            throw new IOException("Unable to safely roll back finalized download", exception);
        }
    }

    @Override
    public void confirmFinalizedDownload(Path finalizedFile) throws IOException {
        if (finalizedFile == null) {
            return;
        }

        Path candidate = finalizedFile.toAbsolutePath().normalize();
        Path reference = ownedFinalizedFiles.get(candidate);

        if (reference == null) {
            return;
        }

        try {
            // Keep the published file, but release the private ownership reference.
            releaseFinalizedOwnership(candidate, reference);
        } catch (IOException | SecurityException exception) {
            throw new IOException("Unable to release finalized download ownership", exception);
        }
    }

    private void releaseFinalizedOwnership(Path candidate, Path reference) throws IOException {
        // Both deletions must succeed before forgetting this download. If the
        // directory deletion fails after the link is gone, a retry can still
        // find the directory and delete it without touching the published file.
        Files.deleteIfExists(reference);
        Files.deleteIfExists(reference.getParent());
        ownedFinalizedFiles.remove(candidate, reference);
    }

    @Override
    public Path partFileFor(Path targetDir, String untrustedFileName) throws IOException {
        if (targetDir == null) {
            throw new IOException("Target directory must not be null");
        }

        String safeName = ValidationUtils.sanitizeFileName(untrustedFileName);

        Path directory = Files.createDirectories(targetDir).toRealPath();

        if (!Files.isDirectory(directory)) {
            throw new IOException("Target path is not a directory");
        }

        if (!Files.isWritable(directory)) {
            throw new IOException("Target directory is not writable");
        }

        String suffix = "." + UUID.randomUUID() + ".part";
        int availableBytes = 255 - suffix.getBytes(StandardCharsets.UTF_8).length;

        StringBuilder prefix = new StringBuilder();
        int usedBytes = 0;

        for (int offset = 0; offset < safeName.length();) {
            int codePoint = safeName.codePointAt(offset);
            String character = new String(Character.toChars(codePoint));
            int bytes = character.getBytes(StandardCharsets.UTF_8).length;

            if (usedBytes + bytes > availableBytes) {
                break;
            }

            prefix.append(character);
            usedBytes += bytes;
            offset += Character.charCount(codePoint);
        }

        String partFileName = prefix + suffix;
        Path candidate = directory.resolve(partFileName);

        // Create the original file ourselves; registering an unused name is not
        // ownership.
        // Keep a second link so identity remains verifiable even if the name is
        // replaced.
        Path ownershipDir = Files.createTempDirectory(directory, ".fileshare-owner-");
        Path reference = null;
        try {
            reference = Files.createFile(ownershipDir.resolve("original"));
            Files.createLink(candidate, reference);
        } catch (IOException | UnsupportedOperationException | SecurityException exception) {
            try {
                if (reference != null) {
                    Files.deleteIfExists(reference);
                }
                Files.deleteIfExists(ownershipDir);
            } catch (IOException | SecurityException cleanupFailure) {
                exception.addSuppressed(cleanupFailure);
            }
            throw new IOException("Unable to reserve temporary file safely", exception);
        }
        ownedPartFiles.put(candidate, reference);
        return candidate;
    }

    @Override
    public Path finalizeDownload(
            Path partFile,
            Path targetDir,
            String untrustedFileName) throws IOException {

        if (partFile == null || targetDir == null) {
            throw new IOException("Part file and target directory must not be null");
        }

        String safeName = ValidationUtils.sanitizeFileName(untrustedFileName);
        Path directory = Files.createDirectories(targetDir).toRealPath();

        if (!Files.isDirectory(directory) || !Files.isWritable(directory)) {
            throw new IOException("Target directory is not writable");
        }

        Path safePartFile = (partFile.isAbsolute() ? partFile : directory.resolve(partFile))
                .toAbsolutePath().normalize();
        Path reference = ownedPartFiles.get(safePartFile);

        if (reference == null || !directory.equals(safePartFile.getParent())
                || !isOwnedFile(safePartFile, reference)) {
            throw new IOException("Temporary file is not owned by this service or was replaced");
        }

        int dot = safeName.lastIndexOf('.');
        String baseName = dot > 0 ? safeName.substring(0, dot) : safeName;
        String extension = dot > 0 ? safeName.substring(dot) : "";

        for (int index = 0;; index++) {
            String candidateName;

            if (index == 0) {
                candidateName = safeName;
            } else {
                String suffix = " (" + index + ")";
                int maxBaseBytes = 255
                        - suffix.getBytes(StandardCharsets.UTF_8).length
                        - extension.getBytes(StandardCharsets.UTF_8).length;

                if (maxBaseBytes < 0) {
                    throw new IOException("Filename extension is too long");
                }

                StringBuilder shortenedBase = new StringBuilder();
                int usedBytes = 0;

                for (int offset = 0; offset < baseName.length();) {
                    int codePoint = baseName.codePointAt(offset);
                    String character = new String(Character.toChars(codePoint));
                    int bytes = character.getBytes(StandardCharsets.UTF_8).length;

                    if (usedBytes + bytes > maxBaseBytes) {
                        break;
                    }

                    shortenedBase.append(character);
                    usedBytes += bytes;
                    offset += Character.charCount(codePoint);
                }

                candidateName = shortenedBase + suffix + extension;
            }

            Path destination = directory.resolve(candidateName);

            // A removed destination may still have pending ownership cleanup.
            if (ownedFinalizedFiles.containsKey(destination)) {
                continue;
            }

            try {
                // Atomically publish without replacing an existing destination.
                if (!isOwnedFile(safePartFile, reference)) {
                    throw new IOException("Temporary file was replaced before publication");
                }
                Files.createLink(destination, reference);

                // Retain ownership tracking so the published file can be rolled back
                // if acknowledgment or completion fails.
                Path finalizedPath = destination.toAbsolutePath().normalize();
                Path existingReference = ownedFinalizedFiles.putIfAbsent(finalizedPath, reference);

                if (existingReference != null) {
                    Files.deleteIfExists(destination);
                    throw new IOException("Finalized file is already being tracked");
                }

                // Remove the temporary name but preserve the private ownership reference.
                if (!isOwnedFile(safePartFile, reference)) {
                    ownedFinalizedFiles.remove(finalizedPath, reference);
                    Files.deleteIfExists(destination);
                    throw new IOException("Temporary file was replaced during finalization");
                }

                try {
                    Files.deleteIfExists(safePartFile);
                    ownedPartFiles.remove(safePartFile, reference);
                } catch (IOException cleanupException) {
                    try {
                        rollbackFinalizedDownload(destination);
                        ownedPartFiles.remove(safePartFile, reference);
                    } catch (IOException rollbackException) {
                        cleanupException.addSuppressed(rollbackException);
                    }

                    throw new IOException(
                            "Unable to complete download finalization safely",
                            cleanupException);
                }

                return destination;

            } catch (FileAlreadyExistsException ignored) {
                // Another download claimed this name. Try the next numbered name.

            } catch (UnsupportedOperationException exception) {
                // Never use a weaker move fallback that could overwrite a file.
                throw new IOException(
                        "Filesystem does not support safe hard-link publication",
                        exception);
            }
        }
    }

    @Override
    public ChunkReader openChunkReader(Path file, int bufferSize) throws IOException {
        return new FileChunkReader(file, bufferSize);
    }
}
