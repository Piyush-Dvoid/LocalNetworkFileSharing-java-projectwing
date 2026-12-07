package com.fileshare.file;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.Locale;

public final class ValidationUtils {
    private static final int MAX_FILE_NAME_BYTES = 255;

    private ValidationUtils() {}

    /**
     * Returns a safe plain file name derived from untrusted input.
     * Directory components are stripped, while traversal and unsafe names are rejected.
     */
    public static String sanitizeFileName(String untrusted) {
        if (untrusted == null || untrusted.isEmpty()) {
            throw new IllegalArgumentException("File name must not be empty");
        }

        for (int offset = 0; offset < untrusted.length();) {
            char current = untrusted.charAt(offset);
            if (Character.isSurrogate(current)
                    && (!Character.isHighSurrogate(current)
                    || offset + 1 >= untrusted.length()
                    || !Character.isLowSurrogate(untrusted.charAt(offset + 1)))) {
                throw new IllegalArgumentException("Malformed Unicode surrogate");
            }

            int codePoint = untrusted.codePointAt(offset);
            int type = Character.getType(codePoint);

            if (Character.isISOControl(codePoint) || type == Character.FORMAT) {
                throw new IllegalArgumentException("Control characters are not allowed");
            }

            offset += Character.charCount(codePoint);
        }

        String normalized = Normalizer.normalize(untrusted, Normalizer.Form.NFKC);

        if (normalized.isBlank()) {
            throw new IllegalArgumentException("File name must not be blank");
        }

        String pathForm = normalized.replace('\\', '/');
        String[] components = pathForm.split("/", -1);

        for (String component : components) {
            if (component.equals("..")) {
                throw new IllegalArgumentException("Path traversal is not allowed");
            }
            if (component.matches("(?i)^[a-z]:.*")) {
                throw new IllegalArgumentException("Drive-qualified paths are not allowed");
            }
        }

        String name = components[components.length - 1];

        if (name.isEmpty() || name.equals(".") || name.equals("..")) {
            throw new IllegalArgumentException("Invalid file name");
        }

        if (name.endsWith(".") || name.endsWith(" ")) {
            throw new IllegalArgumentException("Trailing dots and spaces are not allowed");
        }

        for (int offset = 0; offset < name.length();) {
            int codePoint = name.codePointAt(offset);
            int type = Character.getType(codePoint);

            if (Character.isISOControl(codePoint)
                    || type == Character.FORMAT
                    || codePoint == 0x2215
                    || codePoint == 0x2044
                    || codePoint == 0x29F8) {
                throw new IllegalArgumentException("Control or misleading Unicode character");
            }

            if ("<>:\"|?*".indexOf(codePoint) >= 0) {
                throw new IllegalArgumentException("Invalid file name character");
            }

            offset += Character.charCount(codePoint);
        }

        String deviceName = name.split("\\.", 2)[0].toUpperCase(Locale.ROOT);

        if (deviceName.matches("CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9]")) {
            throw new IllegalArgumentException("Reserved device name");
        }

        if (name.getBytes(StandardCharsets.UTF_8).length > MAX_FILE_NAME_BYTES) {
            throw new IllegalArgumentException("File name exceeds 255 UTF-8 bytes");
        }

        return name;
    }

    /**
     * Rejects negative sizes, invalid limits, and files exceeding the configured limit.
     */
    public static void validateSize(long size, long maxBytes) {
        if (size < 0) {
            throw new IllegalArgumentException("File size must not be negative");
        }
        if (maxBytes < 0) {
            throw new IllegalArgumentException("Maximum size must not be negative");
        }
        if (size > maxBytes) {
            throw new IllegalArgumentException("File exceeds maximum allowed size");
        }
    }

    /**
     * Returns a normalized candidate path only when it remains inside dir.
     * Existing symbolic links are resolved to prevent symlink escapes.
     */
    public static Path requireInside(Path dir, Path candidate) {
        if (dir == null || candidate == null) {
            throw new IllegalArgumentException("Directory and candidate must not be null");
        }

        try {
            Path realDir = dir.toRealPath();
            if (!Files.isDirectory(realDir)) {
                throw new IllegalArgumentException("Target must be a directory");
            }

            Path resolved = candidate.isAbsolute()
                    ? candidate.toAbsolutePath().normalize()
                    : realDir.resolve(candidate).normalize();

            if (!resolved.startsWith(realDir) || resolved.equals(realDir)) {
                throw new IllegalArgumentException("Path must be inside the target directory");
            }

            Path current = realDir;
            Path relative = realDir.relativize(resolved);
            int index = 0;

            for (Path part : relative) {
                current = current.resolve(part);
                index++;

                if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                    current = current.toRealPath();

                    if (!current.startsWith(realDir)) {
                        throw new IllegalArgumentException("Symbolic link escapes target directory");
                    }
                } else {
                    while (index < relative.getNameCount()) {
                        current = current.resolve(relative.getName(index++));
                    }
                    break;
                }
            }

            Path result = current.normalize();
            if (!result.startsWith(realDir) || result.equals(realDir)) {
                throw new IllegalArgumentException("Path must be inside the target directory");
            }
            return result;
        } catch (IOException | SecurityException exception) {
            throw new IllegalArgumentException("Unable to validate destination path", exception);
        }
    }
}
