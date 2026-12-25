
package com.fileshare.discovery;

import com.fileshare.contracts.config.AppConfig;
import com.fileshare.contracts.util.AppLog;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.List;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

public class DiscoveryBroadcaster implements Runnable {

    private static final Logger LOGGER =
            AppLog.get(DiscoveryBroadcaster.class);

    private final AppConfig config;
    private final Supplier<List<InetAddress>> addressProvider;
    private final SocketProvider socketProvider;
    private final boolean sharedSocket;

    @FunctionalInterface
    interface SocketProvider {
        DatagramSocket open() throws IOException;
    }

    public DiscoveryBroadcaster(AppConfig config) {
        this(config, NetworkUtils::broadcastAddresses, DatagramSocket::new);
    }

    DiscoveryBroadcaster(
            AppConfig config,
            Supplier<List<InetAddress>> addressProvider,
            SocketProvider socketProvider) {
        this(config, addressProvider, socketProvider, false);
    }

    DiscoveryBroadcaster(AppConfig config,
            Supplier<List<InetAddress>> addressProvider,
            SocketProvider socketProvider, boolean sharedSocket) {
        this.config = config;
        this.addressProvider = addressProvider;
        this.socketProvider = socketProvider;
        this.sharedSocket = sharedSocket;
    }
    @Override
    public void run() {
        byte[] data;

        try {
            DiscoveryMessage message = new DiscoveryMessage(
                    DiscoveryMessage.Type.DISCOVER,
                    config.deviceId(),
                    config.deviceName(),
                    config.tcpPort()
            );

            data = message.encode();

        } catch (IllegalArgumentException exception) {
            LOGGER.log(Level.WARNING,
                    "Unable to create or encode discovery announcement",
                    exception);
            return;
        }

        List<InetAddress> broadcastAddresses = addressProvider.get();

        DatagramSocket socket = null;
        try {
            socket = socketProvider.open();
            if (socket == null) return;
            socket.setBroadcast(true);

            for (InetAddress address : broadcastAddresses) {
                try {
                    DatagramPacket packet = new DatagramPacket(
                            data,
                            data.length,
                            address,
                            config.discoveryPort()
                    );

                    socket.send(packet);

                } catch (IOException exception) {
                    LOGGER.log(Level.WARNING,
                            "Failed to send discovery announcement to " + address,
                            exception);
                }
            }

        } catch (IOException exception) {
            LOGGER.log(Level.WARNING,
                    "Unable to create or use UDP broadcast socket",
                    exception);
        } finally {
            if (!sharedSocket && socket != null) socket.close();
        }
    }
}
