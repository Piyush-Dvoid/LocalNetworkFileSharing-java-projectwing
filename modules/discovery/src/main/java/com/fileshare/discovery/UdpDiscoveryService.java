package com.fileshare.discovery;

import com.fileshare.contracts.config.AppConfig;
import com.fileshare.contracts.port.DiscoveryService;
import com.fileshare.contracts.port.PeerDirectory;
import com.fileshare.contracts.port.TaskRunner;
import com.fileshare.contracts.util.AppLog;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.logging.Level;
import java.util.logging.Logger;

/** UDP discovery backend with managed listener, broadcaster and stale-peer sweeper. */
public class UdpDiscoveryService implements DiscoveryService {

    private static final Logger LOGGER = AppLog.get(UdpDiscoveryService.class);
    private static final long SWEEPER_INTERVAL_MS = 1_000L;

    private final AppConfig config;
    private final PeerDirectory directory;
    private final TaskRunner executor;
    private final InetAddress bindAddress;
    private final List<InetAddress> announcementTargets;

    private DatagramSocket socket;
    private Future<?> listenerFuture;
    private ScheduledFuture<?> broadcasterFuture;
    private ScheduledFuture<?> sweeperFuture;

    public UdpDiscoveryService(AppConfig config, PeerDirectory directory, TaskRunner executor) {
        this(config, directory, executor, null, null);
    }

    UdpDiscoveryService(
            AppConfig config,
            PeerDirectory directory,
            TaskRunner executor,
            InetAddress bindAddress,
            List<InetAddress> announcementTargets) {
        this.config = config;
        this.directory = directory;
        this.executor = executor;
        this.bindAddress = bindAddress;
        this.announcementTargets = announcementTargets;
    }

    @Override
    public synchronized void start() throws IOException {
        if (socket != null && !socket.isClosed()) {
            return;
        }

        DatagramSocket newSocket = new DatagramSocket(null);
        socket = newSocket;

        try {
            newSocket.setReuseAddress(true);
            newSocket.setBroadcast(true);

            InetSocketAddress endpoint = bindAddress == null
                    ? new InetSocketAddress(config.discoveryPort())
                    : new InetSocketAddress(bindAddress, config.discoveryPort());

            newSocket.bind(endpoint);

            listenerFuture = executor.submit(
                    new DiscoveryListener(config, directory, newSocket));

            broadcasterFuture = executor.scheduleAtFixedRate(
                    new DiscoveryBroadcaster(config, newSocket, announcementTargets),
                    0,
                    config.discoveryIntervalMs());

            long sweeperIntervalMs = Math.min(
                    SWEEPER_INTERVAL_MS,
                    Math.max(1L, config.peerTimeoutMs() / 4));

            sweeperFuture = executor.scheduleAtFixedRate(
                    this::markStalePeers,
                    sweeperIntervalMs,
                    sweeperIntervalMs);

            LOGGER.info("UDP discovery service started on port " + config.discoveryPort());
        } catch (IOException exception) {
            cleanup();
            throw exception;
        } catch (RuntimeException exception) {
            cleanup();
            throw new IOException("Unable to start UDP discovery service", exception);
        }
    }

    private void markStalePeers() {
        try {
            int changed = directory.markStaleOffline(
                    Duration.ofMillis(config.peerTimeoutMs()),
                    Instant.now());

            if (changed > 0) {
                LOGGER.fine("Marked " + changed + " stale peer(s) offline");
            }
        } catch (RuntimeException exception) {
            LOGGER.log(Level.WARNING, "Unable to mark stale peers offline", exception);
        }
    }

    @Override
    public synchronized void stop() {
        cleanup();
        LOGGER.info("UDP discovery service stopped");
    }

    private void cleanup() {
        if (broadcasterFuture != null) {
            broadcasterFuture.cancel(true);
            broadcasterFuture = null;
        }

        if (sweeperFuture != null) {
            sweeperFuture.cancel(true);
            sweeperFuture = null;
        }

        if (listenerFuture != null) {
            listenerFuture.cancel(true);
            listenerFuture = null;
        }

        if (socket != null) {
            socket.close();
            socket = null;
        }
    }

    @Override
    public PeerDirectory peers() {
        return directory;
    }
}
