package com.fileshare.file;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

/** Computes SHA-256 hashes using bounded memory and lowercase hexadecimal output. */
public final class FileHasher {

    private static final int BUFFER_SIZE = 64 * 1024;

    private FileHasher() {}

    /**
     * Computes the SHA-256 hash of a file by streaming it through a fixed-size buffer.
     *
     * @param file file to hash
     * @return lowercase hexadecimal SHA-256 digest
     * @throws IOException if the file cannot be read
     */
    public static String sha256(Path file) throws IOException {
        Objects.requireNonNull(file, "file");

        Sha256Accumulator accumulator = new Sha256Accumulator();
        byte[] buffer = new byte[BUFFER_SIZE];

        try (InputStream input = Files.newInputStream(file)) {
            int bytesRead;
            while ((bytesRead = input.read(buffer)) != -1) {
                accumulator.update(buffer, 0, bytesRead);
            }
        }

        return accumulator.hexDigest();
    }

    /**
     * Incrementally computes a SHA-256 digest from supplied byte arrays.
     * This accumulator is not thread-safe; create a separate instance for each transfer.
     */
    public static final class Sha256Accumulator {

        private final MessageDigest digest;
        private boolean finished;
        private String result;

        public Sha256Accumulator() {
            try {
                this.digest = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException exception) {
                throw new IllegalStateException("SHA-256 is not available", exception);
            }
        }

        /**
         * Adds a range of bytes to this digest.
         *
         * @param data source byte array
         * @param offset starting offset
         * @param length number of bytes to add
         */
        public void update(byte[] data, int offset, int length) {
            Objects.requireNonNull(data, "data");

            if (finished) {
                throw new IllegalStateException("Digest has already been finalized");
            }

            Objects.checkFromIndexSize(offset, length, data.length);
            digest.update(data, offset, length);
        }

        /** Finalizes and returns the lowercase hexadecimal digest. */
        public String hexDigest() {
            if (!finished) {
                result = HexFormat.of().formatHex(digest.digest());
                finished = true;
            }
            return result;
        }
    }
}
