package com.fileshare.contracts.config;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;

/**
 * Central, immutable application settings. Defaults follow Appendix A of the project proposal.
 * Anything that is a tunable value must live here - do not hard-code ports or sizes elsewhere.
 *
 * @param deviceId            random ID of this running instance (used to ignore our own broadcasts)
 * @param deviceName          human-readable name shown to other peers
 * @param discoveryPort       UDP port used for discovery
 * @param tcpPort             TCP port the transfer server listens on
 * @param discoveryIntervalMs delay between discovery broadcasts
 * @param peerTimeoutMs       a peer not heard from for this long is marked OFFLINE
 * @param bufferSizeBytes     chunk size used when streaming files
 * @param downloadDir         directory where received files are stored
 * @param maxFileSizeBytes    largest file we agree to receive; 0 means "no limit"
 */
public record AppConfig(
        String deviceId,
        String deviceName,
        int discoveryPort,
        int tcpPort,
        long discoveryIntervalMs,
        long peerTimeoutMs,
        int bufferSizeBytes,
        Path downloadDir,
        long maxFileSizeBytes) {

    private static final String DEVICE_ID = "deviceId";
    private static final String DEVICE_NAME = "deviceName";
    private static final String DISCOVERY_PORT = "discoveryPort";
    private static final String TCP_PORT = "tcpPort";
    private static final String DISCOVERY_INTERVAL_MS = "discoveryIntervalMs";
    private static final String PEER_TIMEOUT_MS = "peerTimeoutMs";
    private static final String BUFFER_SIZE_BYTES = "bufferSizeBytes";
    private static final String DOWNLOAD_DIR = "downloadDir";
    private static final String MAX_FILE_SIZE_BYTES = "maxFileSizeBytes";

    public static final int DEFAULT_DISCOVERY_PORT = 37020;
    public static final int DEFAULT_TCP_PORT = 37021;
    public static final int DEFAULT_BUFFER_SIZE = 64 * 1024;

    public AppConfig {
        requireText(deviceId, DEVICE_ID);
        requireText(deviceName, DEVICE_NAME);
        validatePort(discoveryPort, DISCOVERY_PORT);
        validatePort(tcpPort, TCP_PORT);
        if (bufferSizeBytes <= 0) {
            throw new IllegalArgumentException("bufferSizeBytes must be positive");
        }
        if (discoveryIntervalMs <= 0) {
            throw new IllegalArgumentException("discoveryIntervalMs must be positive");
        }
        if (peerTimeoutMs <= 0) {
            throw new IllegalArgumentException("peerTimeoutMs must be positive");
        }
        if (discoveryIntervalMs >= peerTimeoutMs) {
            throw new IllegalArgumentException("discoveryIntervalMs must be less than peerTimeoutMs");
        }
        if (downloadDir == null) {
            throw new IllegalArgumentException("downloadDir must not be null");
        }
        if (maxFileSizeBytes < 0) {
            throw new IllegalArgumentException("maxFileSizeBytes must be zero or positive");
        }
    }

    private static void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
    }

    private static void validatePort(int port, String name) {
        if (port < 1 || port > 65_535) {
            throw new IllegalArgumentException(name + " must be between 1 and 65535");
        }
    }

    public static AppConfig defaults() {
        return new AppConfig(
                UUID.randomUUID().toString(),
                localHostName(),
                DEFAULT_DISCOVERY_PORT,
                DEFAULT_TCP_PORT,
                2_500,
                8_000,
                DEFAULT_BUFFER_SIZE,
                defaultDownloadDir(),
                0);
    }

    private static Path defaultDownloadDir() {
        return Path.of(System.getProperty("user.home"), "FileShare", "Downloads");
    }

    /** Loads settings from a Java properties file; omitted settings keep their defaults. */
    public static AppConfig load(Path path) throws IOException {
        Objects.requireNonNull(path, "path must not be null");
        AppConfig defaults = defaults();
        Properties properties = new Properties();
        try (InputStream input = Files.newInputStream(path)) {
            properties.load(input);
        }
        return new AppConfig(
                properties.getProperty(DEVICE_ID, defaults.deviceId),
                properties.getProperty(DEVICE_NAME, defaults.deviceName),
                intProperty(properties, DISCOVERY_PORT, defaults.discoveryPort),
                intProperty(properties, TCP_PORT, defaults.tcpPort),
                longProperty(properties, DISCOVERY_INTERVAL_MS, defaults.discoveryIntervalMs),
                longProperty(properties, PEER_TIMEOUT_MS, defaults.peerTimeoutMs),
                intProperty(properties, BUFFER_SIZE_BYTES, defaults.bufferSizeBytes),
                Path.of(properties.getProperty(DOWNLOAD_DIR, defaults.downloadDir.toString())),
                longProperty(properties, MAX_FILE_SIZE_BYTES, defaults.maxFileSizeBytes));
    }

    /** Saves all settings to a Java properties file, creating its parent directory when needed. */
    public void save(Path path) throws IOException {
        Objects.requireNonNull(path, "path must not be null");
        Path absolutePath = path.toAbsolutePath();
        Path parent = absolutePath.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        Properties properties = new Properties();
        properties.setProperty(DEVICE_ID, deviceId);
        properties.setProperty(DEVICE_NAME, deviceName);
        properties.setProperty(DISCOVERY_PORT, Integer.toString(discoveryPort));
        properties.setProperty(TCP_PORT, Integer.toString(tcpPort));
        properties.setProperty(DISCOVERY_INTERVAL_MS, Long.toString(discoveryIntervalMs));
        properties.setProperty(PEER_TIMEOUT_MS, Long.toString(peerTimeoutMs));
        properties.setProperty(BUFFER_SIZE_BYTES, Integer.toString(bufferSizeBytes));
        properties.setProperty(DOWNLOAD_DIR, downloadDir.toString());
        properties.setProperty(MAX_FILE_SIZE_BYTES, Long.toString(maxFileSizeBytes));

        try (OutputStream output = Files.newOutputStream(absolutePath)) {
            properties.store(output, "Local Network File Sharing settings");
        }
    }

    /** Creates the download directory only when the application is ready to receive files. */
    public Path ensureDownloadDirExists() throws IOException {
        return Files.createDirectories(downloadDir);
    }

    private static int intProperty(Properties properties, String name, int defaultValue) {
        String value = properties.getProperty(name);
        if (value == null) return defaultValue;
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(name + " must be a valid integer", e);
        }
    }

    private static long longProperty(Properties properties, String name, long defaultValue) {
        String value = properties.getProperty(name);
        if (value == null) return defaultValue;
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(name + " must be a valid integer", e);
        }
    }

    private static String localHostName() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            return "unknown-device";
        }
    }
}
