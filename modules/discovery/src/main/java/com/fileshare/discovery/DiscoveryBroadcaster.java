package com.fileshare.discovery;

import com.fileshare.contracts.config.AppConfig;
import com.fileshare.contracts.util.AppLog;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Sends periodic UDP DISCOVER announcements using the service socket. */
public class DiscoveryBroadcaster implements Runnable {

    private static final Logger LOGGER = AppLog.get(DiscoveryBroadcaster.class);

    private final AppConfig config;
    private final DatagramSocket socket;
    private final List<InetAddress> destinations;

    public DiscoveryBroadcaster(AppConfig config, DatagramSocket socket) {
        this(config, socket, null);
    }

    DiscoveryBroadcaster(
            AppConfig config,
            DatagramSocket socket,
            List<InetAddress> destinations) {
        this.config = config;
        this.socket = socket;
        this.destinations = destinations;
    }

    @Override
    public void run() {
        if (socket.isClosed()) {
            return;
        }

        byte[] payload = new DiscoveryMessage(
                DiscoveryMessage.Type.DISCOVER,
                config.deviceId(),
                config.deviceName(),
                config.tcpPort()
        ).encode();

        List<InetAddress> targets = destinations == null
                ? NetworkUtils.broadcastAddresses()
                : destinations;

        for (InetAddress address : targets) {
            if (socket.isClosed()) {
                return;
            }

            try {
                DatagramPacket packet = new DatagramPacket(
                        payload,
                        payload.length,
                        address,
                        config.discoveryPort()
                );
                socket.send(packet);
            } catch (IOException exception) {
                if (!socket.isClosed()) {
                    LOGGER.log(Level.WARNING,
                            "Unable to send discovery announcement to " + address,
                            exception);
                }
            }
        }
    }
}
