package com.fileshare.discovery;

import com.fileshare.contracts.config.AppConfig;
import com.fileshare.contracts.model.Peer;
import com.fileshare.contracts.model.PeerStatus;
import com.fileshare.contracts.port.PeerDirectory;
import com.fileshare.contracts.util.AppLog;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

public class DiscoveryListener implements Runnable {

    private static final Logger LOGGER = AppLog.get(DiscoveryListener.class);

    private final AppConfig config;
    private final PeerDirectory directory;
    private final SocketProvider socketProvider;
    private final AtomicBoolean stopped = new AtomicBoolean();

    private volatile DatagramSocket socket;

    @FunctionalInterface
    interface SocketProvider {
        DatagramSocket open(int port) throws IOException;
    }

    public DiscoveryListener(AppConfig config, PeerDirectory directory) {
        this(config, directory, DiscoveryListener::openSocket);
    }

    DiscoveryListener(
            AppConfig config,
            PeerDirectory directory,
            SocketProvider socketProvider) {
        this.config = config;
        this.directory = directory;
        this.socketProvider = socketProvider;
    }

    private static DatagramSocket openSocket(int port) throws SocketException {
        DatagramSocket socket = new DatagramSocket(null);

        try {
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(port));
            return socket;
        } catch (SocketException | RuntimeException exception) {
            socket.close();
            throw exception;
        }
    }

    void prepare() throws IOException {
        synchronized (this) {
            if (stopped.get()) {
                throw new IOException("Discovery listener is stopped");
            }
            if (socket != null) {
                return;
            }
        }

        DatagramSocket opened = socketProvider.open(config.discoveryPort());

        synchronized (this) {
            if (stopped.get()) {
                opened.close();
                throw new IOException("Discovery listener is stopped");
            }
            if (socket == null) {
                socket = opened;
            } else {
                opened.close();
            }
        }
    }

    @Override
    public void run() {
        try {
            prepare();
        } catch (IOException exception) {
            if (stopped.get()) {
                return;
            }
            throw new IllegalStateException(
                    "Unable to bind UDP discovery listener to port "
                            + config.discoveryPort(), exception);
        }

        DatagramSocket activeSocket;
        synchronized (this) {
            if (stopped.get()) {
                return;
            }
            activeSocket = socket;
        }

        try {
            receiveLoop(activeSocket);
        } finally {
            activeSocket.close();
            synchronized (this) {
                if (socket == activeSocket) {
                    socket = null;
                }
            }
        }
    }

    private void receiveLoop(DatagramSocket activeSocket) {
        while (!stopped.get() && !activeSocket.isClosed()) {
            byte[] buffer = new byte[DiscoveryMessage.MAX_PACKET_SIZE + 1];
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);

            try {
                activeSocket.receive(packet);
            } catch (SocketException exception) {
                if (!stopped.get()) {
                    LOGGER.log(Level.WARNING,
                            "UDP discovery listener socket failed", exception);
                }
                return;
            } catch (IOException exception) {
                LOGGER.log(Level.WARNING,
                        "Failed to receive UDP discovery packet", exception);
                continue;
            }

            if (packet.getLength() > DiscoveryMessage.MAX_PACKET_SIZE) {
                continue;
            }

            Optional<DiscoveryMessage> decoded = DiscoveryMessage.decode(packet.getData(), packet.getLength());

            if (decoded.isEmpty()) {
                LOGGER.fine("Ignoring invalid UDP discovery packet");
                continue;
            }

            DiscoveryMessage message = decoded.get();

            if (message.deviceId().equals(config.deviceId())) {
                continue;
            }

            try {
                Peer peer = new Peer(
                        message.deviceId(),
                        message.deviceName(),
                        packet.getAddress(),
                        message.tcpPort(),
                        Instant.now(),
                        PeerStatus.ONLINE);

                directory.upsert(peer);
            } catch (RuntimeException exception) {
                LOGGER.log(Level.WARNING,
                        "Failed to update peer directory for " + message.deviceId(),
                        exception);
                continue;
            }

            if (message.type() == DiscoveryMessage.Type.DISCOVER) {
                sendResponse(activeSocket, packet);
            }
        }
    }

    private void sendResponse(DatagramSocket activeSocket, DatagramPacket request) {
        try {
            byte[] data = new DiscoveryMessage(
                    DiscoveryMessage.Type.DISCOVER_RESPONSE,
                    config.deviceId(),
                    config.deviceName(),
                    config.tcpPort()).encode();

            DatagramPacket response = new DatagramPacket(
                    data,
                    data.length,
                    request.getAddress(),
                    request.getPort());

            activeSocket.send(response);
        } catch (IllegalArgumentException exception) {
            LOGGER.log(Level.WARNING,
                    "Unable to encode UDP discovery response", exception);
        } catch (IOException exception) {
            if (!activeSocket.isClosed()) {
                LOGGER.log(Level.WARNING,
                        "Failed to send UDP discovery response", exception);
            }
        }
    }

    DatagramSocket activeSocket() {
        return socket;
    }

    public synchronized void stop() {
        stopped.set(true);

        DatagramSocket activeSocket = socket;
        if (activeSocket != null) {
            activeSocket.close();
        }
    }
}
