package com.fileshare.discovery;

import com.fileshare.contracts.config.AppConfig;
import com.fileshare.contracts.model.Peer;
import com.fileshare.contracts.model.PeerStatus;
import com.fileshare.contracts.port.PeerDirectory;
import com.fileshare.contracts.util.AppLog;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.SocketException;
import java.time.Instant;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Receives, validates and answers UDP discovery announcements. */
public class DiscoveryListener implements Runnable {

    private static final Logger LOGGER = AppLog.get(DiscoveryListener.class);

    private final AppConfig config;
    private final PeerDirectory directory;
    private final DatagramSocket socket;

    public DiscoveryListener(
            AppConfig config,
            PeerDirectory directory,
            DatagramSocket socket) {
        this.config = config;
        this.directory = directory;
        this.socket = socket;
    }

    @Override
    public void run() {
        byte[] buffer = new byte[DiscoveryMessage.MAX_PACKET_SIZE + 1];

        while (!socket.isClosed()) {
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);

            try {
                socket.receive(packet);
                process(packet);
            } catch (SocketException exception) {
                if (!socket.isClosed()) {
                    LOGGER.log(Level.WARNING, "Discovery socket error", exception);
                }
                return;
            } catch (IOException exception) {
                if (!socket.isClosed()) {
                    LOGGER.log(Level.WARNING, "Unable to receive discovery packet", exception);
                }
            }
        }
    }

    private void process(DatagramPacket packet) {
        Optional<DiscoveryMessage> decoded =
                DiscoveryMessage.decode(packet.getData(), packet.getLength());

        if (decoded.isEmpty()) {
            LOGGER.fine("Ignoring invalid discovery packet");
            return;
        }

        DiscoveryMessage message = decoded.get();

        if (config.deviceId().equals(message.deviceId())) {
            return;
        }

        directory.upsert(new Peer(
                message.deviceId(),
                message.deviceName(),
                packet.getAddress(),
                message.tcpPort(),
                Instant.now(),
                PeerStatus.ONLINE
        ));

        if (message.type() == DiscoveryMessage.Type.DISCOVER) {
            sendResponse(packet);
        }
    }

    private void sendResponse(DatagramPacket request) {
        try {
            byte[] payload = new DiscoveryMessage(
                    DiscoveryMessage.Type.DISCOVER_RESPONSE,
                    config.deviceId(),
                    config.deviceName(),
                    config.tcpPort()
            ).encode();

            DatagramPacket response = new DatagramPacket(
                    payload,
                    payload.length,
                    request.getAddress(),
                    request.getPort()
            );

            socket.send(response);
        } catch (IOException exception) {
            LOGGER.log(Level.WARNING, "Unable to send discovery response", exception);
        }
    }
}
