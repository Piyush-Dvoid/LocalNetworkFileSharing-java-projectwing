package com.fileshare.contracts;

import com.fileshare.contracts.config.AppConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AppConfigTest {
    @TempDir
    Path tempDir;

    @Test
    void rejectsInvalidPortsAndBufferSizes() {
        AppConfig base = AppConfig.defaults();
        assertThrows(IllegalArgumentException.class, () -> config(base, 0, base.tcpPort(), 1,
                base.discoveryIntervalMs(), base.peerTimeoutMs(), base.downloadDir(), base.maxFileSizeBytes()));
        assertThrows(IllegalArgumentException.class, () -> config(base, 65_536, base.tcpPort(), 1,
                base.discoveryIntervalMs(), base.peerTimeoutMs(), base.downloadDir(), base.maxFileSizeBytes()));
        assertThrows(IllegalArgumentException.class, () -> config(base, base.discoveryPort(), 0, 1,
                base.discoveryIntervalMs(), base.peerTimeoutMs(), base.downloadDir(), base.maxFileSizeBytes()));
        assertThrows(IllegalArgumentException.class, () -> config(base, base.discoveryPort(), 65_536, 1,
                base.discoveryIntervalMs(), base.peerTimeoutMs(), base.downloadDir(), base.maxFileSizeBytes()));
        assertThrows(IllegalArgumentException.class, () -> config(base, base.discoveryPort(), base.tcpPort(), 0,
                base.discoveryIntervalMs(), base.peerTimeoutMs(), base.downloadDir(), base.maxFileSizeBytes()));
        assertThrows(IllegalArgumentException.class, () -> config(base, base.discoveryPort(), base.tcpPort(), -1,
                base.discoveryIntervalMs(), base.peerTimeoutMs(), base.downloadDir(), base.maxFileSizeBytes()));
    }

    @Test
    void rejectsInvalidTimeoutsAndRelationships() {
        AppConfig base = AppConfig.defaults();
        assertThrows(IllegalArgumentException.class, () -> config(base, base.discoveryPort(), base.tcpPort(),
                base.bufferSizeBytes(), 0, base.peerTimeoutMs(), base.downloadDir(), base.maxFileSizeBytes()));
        assertThrows(IllegalArgumentException.class, () -> config(base, base.discoveryPort(), base.tcpPort(),
                base.bufferSizeBytes(), base.discoveryIntervalMs(), 0, base.downloadDir(), base.maxFileSizeBytes()));
        assertThrows(IllegalArgumentException.class, () -> config(base, base.discoveryPort(), base.tcpPort(),
                base.bufferSizeBytes(), base.peerTimeoutMs(), base.peerTimeoutMs(), base.downloadDir(), base.maxFileSizeBytes()));
        assertThrows(IllegalArgumentException.class, () -> config(base, base.discoveryPort(), base.tcpPort(),
                base.bufferSizeBytes(), base.peerTimeoutMs() + 1, base.peerTimeoutMs(), base.downloadDir(), base.maxFileSizeBytes()));
    }

    @Test
    void rejectsNegativeMaxFileSizeNullDownloadDirAndBlankDeviceDetails() {
        AppConfig base = AppConfig.defaults();
        assertThrows(IllegalArgumentException.class, () -> config(base, base.discoveryPort(), base.tcpPort(),
                base.bufferSizeBytes(), base.discoveryIntervalMs(), base.peerTimeoutMs(), base.downloadDir(), -1));
        assertThrows(IllegalArgumentException.class, () -> config(base, base.discoveryPort(), base.tcpPort(),
                base.bufferSizeBytes(), base.discoveryIntervalMs(), base.peerTimeoutMs(), null, base.maxFileSizeBytes()));
        assertThrows(IllegalArgumentException.class, () -> new AppConfig(" ", base.deviceName(), base.discoveryPort(),
                base.tcpPort(), base.discoveryIntervalMs(), base.peerTimeoutMs(), base.bufferSizeBytes(),
                base.downloadDir(), base.maxFileSizeBytes()));
        assertThrows(IllegalArgumentException.class, () -> new AppConfig(base.deviceId(), "\t", base.discoveryPort(),
                base.tcpPort(), base.discoveryIntervalMs(), base.peerTimeoutMs(), base.bufferSizeBytes(),
                base.downloadDir(), base.maxFileSizeBytes()));
    }

    @Test
    void defaultsAndPartialLoadUseDefaultsWithoutCreatingDownloadDirectory() throws IOException {
        Path downloadDir = tempDir.resolve("not-created");
        Path file = tempDir.resolve("partial.properties");
        Properties properties = new Properties();
        properties.setProperty("deviceName", "test-device");
        properties.setProperty("downloadDir", downloadDir.toString());
        try (var output = Files.newOutputStream(file)) {
            properties.store(output, "test settings");
        }

        AppConfig defaults = AppConfig.defaults();
        AppConfig loaded = AppConfig.load(file);

        assertEquals("test-device", loaded.deviceName());
        assertEquals(AppConfig.DEFAULT_DISCOVERY_PORT, loaded.discoveryPort());
        assertEquals(AppConfig.DEFAULT_TCP_PORT, loaded.tcpPort());
        assertEquals(AppConfig.DEFAULT_BUFFER_SIZE, loaded.bufferSizeBytes());
        assertEquals(defaults.discoveryIntervalMs(), loaded.discoveryIntervalMs());
        assertEquals(defaults.peerTimeoutMs(), loaded.peerTimeoutMs());
        assertEquals(0, loaded.maxFileSizeBytes());
        assertEquals(downloadDir, loaded.downloadDir());
        assertFalse(Files.exists(downloadDir));

        assertEquals(downloadDir, loaded.ensureDownloadDirExists());
        assertTrue(Files.isDirectory(downloadDir));
    }

    @Test
    void defaultDownloadDirectoryUsesPlatformHomePath() {
        AppConfig defaults = AppConfig.defaults();
        Path expected = Path.of(System.getProperty("user.home"), "FileShare", "Downloads");

        assertEquals(expected, defaults.downloadDir());
        assertTrue(defaults.downloadDir().isAbsolute());
    }

    @Test
    void savesAndLoadsAllSettings() throws IOException {
        AppConfig config = new AppConfig("device-123", "test-device", 12_345, 23_456, 1_000, 5_000,
                32_768, tempDir.resolve("received"), 10_000_000);
        Path file = tempDir.resolve("nested").resolve("settings.properties");

        config.save(file);

        assertEquals(config, AppConfig.load(file));
        assertTrue(Files.exists(file));
    }

    @Test
    void rejectsMalformedPropertiesWithTheSettingName() throws IOException {
        Path file = tempDir.resolve("invalid.properties");
        Files.writeString(file, "tcpPort=not-a-port\n");

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> AppConfig.load(file));
        assertTrue(error.getMessage().contains("tcpPort"));
    }

    private static AppConfig config(AppConfig base, int discoveryPort, int tcpPort, int bufferSize,
                                    long discoveryInterval, long peerTimeout, Path downloadDir, long maxFileSize) {
        return new AppConfig(base.deviceId(), base.deviceName(), discoveryPort, tcpPort, discoveryInterval,
                peerTimeout, bufferSize, downloadDir, maxFileSize);
    }
}
