package com.fileshare.discovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fileshare.contracts.config.AppConfig;
import com.fileshare.contracts.model.PeerStatus;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class DiscoveryListenerTest {

    @Test
    void receivesDiscoverAndSendsResponse() throws Exception {
        InMemoryPeerDirectory directory = new InMemoryPeerDirectory();

        try (DatagramSocket listenerSocket =
                     new DatagramSocket(0, InetAddress.getLoopbackAddress());
             DatagramSocket clientSocket = new DatagramSocket()) {

            listenerSocket.setSoTimeout(2000);
            clientSocket.setSoTimeout(2000);

            AppConfig config = new AppConfig(
                    "local-device",
                    "Local Device",
                    listenerSocket.getLocalPort(),
                    37021,
                    50,
                    200,
                    1024,
                    Path.of("target", "downloads"),
                    1_000_000
            );

            ExecutorService executor = Executors.newSingleThreadExecutor();

            try {
                executor.submit(new DiscoveryListener(config, directory, listenerSocket));

                byte[] payload = new DiscoveryMessage(
                        DiscoveryMessage.Type.DISCOVER,
                        "remote-device",
                        "Remote Device",
                        37022
                ).encode();

                clientSocket.send(new DatagramPacket(
                        payload,
                        payload.length,
                        InetAddress.getLoopbackAddress(),
                        listenerSocket.getLocalPort()
                ));

                byte[] responseBuffer = new byte[DiscoveryMessage.MAX_PACKET_SIZE];
                DatagramPacket responsePacket =
                        new DatagramPacket(responseBuffer, responseBuffer.length);

                clientSocket.receive(responsePacket);

                Optional<DiscoveryMessage> response = DiscoveryMessage.decode(
                        responsePacket.getData(),
                        responsePacket.getLength()
                );

                assertTrue(response.isPresent());
                assertEquals(
                        DiscoveryMessage.Type.DISCOVER_RESPONSE,
                        response.orElseThrow().type()
                );
                assertEquals("local-device", response.orElseThrow().deviceId());

                assertTrue(directory.find("remote-device").isPresent());
                assertEquals(
                        PeerStatus.ONLINE,
                        directory.find("remote-device").orElseThrow().status()
                );
            } finally {
                listenerSocket.close();
                executor.shutdownNow();
                executor.awaitTermination(2, TimeUnit.SECONDS);
            }
        }
    }
}
