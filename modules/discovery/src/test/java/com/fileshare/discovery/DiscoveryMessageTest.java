package com.fileshare.discovery;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.Optional;
import java.util.Random;
import org.junit.jupiter.api.Test;

class DiscoveryMessageTest {

    @Test
    void encodeAndDecodeRoundTrip() {
        DiscoveryMessage original = new DiscoveryMessage(
                DiscoveryMessage.Type.DISCOVER, "device-123", "My Laptop", 37021);
        byte[] encoded = original.encode();

        assertEquals(Optional.of(original),
                DiscoveryMessage.decode(encoded, encoded.length));
    }

    @Test
    void discoverResponseRoundTrips() {
        DiscoveryMessage original = new DiscoveryMessage(
                DiscoveryMessage.Type.DISCOVER_RESPONSE, "device-456", "Desktop", 65535);
        byte[] encoded = original.encode();

        assertEquals(Optional.of(original),
                DiscoveryMessage.decode(encoded, encoded.length));
    }

    @Test
    void rejectsWrongMagic() {
        DiscoveryMessage message = new DiscoveryMessage(
                DiscoveryMessage.Type.DISCOVER, "device-123", "Laptop", 37021);
        byte[] packet = message.encode();
        packet[2] = 'X';

        assertTrue(DiscoveryMessage.decode(packet, packet.length).isEmpty());
    }

    @Test
    void rejectsTruncatedPacket() {
        byte[] packet = new DiscoveryMessage(
                DiscoveryMessage.Type.DISCOVER, "device-123", "Laptop", 37021).encode();

        assertTrue(DiscoveryMessage.decode(packet, packet.length - 1).isEmpty());
    }

    @Test
    void rejectsOversizedDeviceName() {
        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> new DiscoveryMessage(
                        DiscoveryMessage.Type.DISCOVER, "device-123", "A".repeat(65), 37021));
    }

    @Test
    void rejectsGarbageBytes() {
        byte[] garbage = {0, 1, 2, 3, 4, 5, 6, 7};

        assertTrue(DiscoveryMessage.decode(garbage, garbage.length).isEmpty());
    }

    @Test
    void rejectsTrailingBytes() {
        byte[] packet = new DiscoveryMessage(
                DiscoveryMessage.Type.DISCOVER, "device-123", "Laptop", 37021).encode();
        byte[] extended = Arrays.copyOf(packet, packet.length + 1);

        assertTrue(DiscoveryMessage.decode(extended, extended.length).isEmpty());
    }

    @Test
    void rejectsInvalidLengthArguments() {
        assertTrue(DiscoveryMessage.decode(null, 0).isEmpty());
        assertTrue(DiscoveryMessage.decode(new byte[8], -1).isEmpty());
        assertTrue(DiscoveryMessage.decode(new byte[8], 9).isEmpty());
        assertTrue(DiscoveryMessage.decode(new byte[513], 513).isEmpty());
    }

    @Test
    void randomPacketsNeverThrowUnexpectedExceptions() {
        Random random = new Random(42);

        for (int i = 0; i < 5000; i++) {
            byte[] packet = new byte[random.nextInt(600)];
            random.nextBytes(packet);

            Optional<DiscoveryMessage> result =
                    DiscoveryMessage.decode(packet, packet.length);

            assertNotNull(result);
        }
    }

    @Test
    void rejectsUnknownMessageId() {
        byte[] packet = new DiscoveryMessage(
                DiscoveryMessage.Type.DISCOVER, "device-123", "Laptop", 37021).encode();
        packet[9] = 2;

        assertTrue(DiscoveryMessage.decode(packet, packet.length).isEmpty());
    }

    @Test
    void acceptsBoundaryTcpPorts() {
        for (int port : new int[] {1, 65535}) {
            DiscoveryMessage message = new DiscoveryMessage(
                    DiscoveryMessage.Type.DISCOVER, "device-123", "Laptop", port);
            byte[] encoded = message.encode();

            assertEquals(Optional.of(message),
                    DiscoveryMessage.decode(encoded, encoded.length));
        }
    }

    @Test
    void rejectsInvalidTcpPorts() {
        for (int port : new int[] {0, -1, 65536}) {
            org.junit.jupiter.api.Assertions.assertThrows(
                    IllegalArgumentException.class,
                    () -> new DiscoveryMessage(
                            DiscoveryMessage.Type.DISCOVER, "device-123", "Laptop", port));
        }
    }

    @Test
    void rejectsNullAndBlankFields() {
        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> new DiscoveryMessage(null, "device-123", "Laptop", 37021));
        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> new DiscoveryMessage(
                        DiscoveryMessage.Type.DISCOVER, null, "Laptop", 37021));
        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> new DiscoveryMessage(
                        DiscoveryMessage.Type.DISCOVER, " ", "Laptop", 37021));
        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> new DiscoveryMessage(
                        DiscoveryMessage.Type.DISCOVER, "device-123", null, 37021));
        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> new DiscoveryMessage(
                        DiscoveryMessage.Type.DISCOVER, "device-123", " ", 37021));
    }

    @Test
    void unicodeDeviceNameRoundTrips() {
        DiscoveryMessage original = new DiscoveryMessage(
                DiscoveryMessage.Type.DISCOVER,
                "device-123",
                "\u6771\u4EAC\uD83D\uDCBB",
                37021);
        byte[] encoded = original.encode();

        assertEquals(Optional.of(original),
                DiscoveryMessage.decode(encoded, encoded.length));
    }

    @Test
    void acceptsPacketAtMaximumSize() {
        DiscoveryMessage message = new DiscoveryMessage(
                DiscoveryMessage.Type.DISCOVER, "D".repeat(493), "N", 37021);
        byte[] encoded = message.encode();

        assertEquals(DiscoveryMessage.MAX_PACKET_SIZE, encoded.length);
        assertEquals(Optional.of(message),
                DiscoveryMessage.decode(encoded, encoded.length));
    }

    @Test
    void rejectsPacketAboveMaximumSize() {
        DiscoveryMessage message = new DiscoveryMessage(
                DiscoveryMessage.Type.DISCOVER, "D".repeat(494), "N", 37021);

        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class, message::encode);
    }

    @Test
    void encodingMatchesExpectedWireBytes() {
        DiscoveryMessage message = new DiscoveryMessage(
                DiscoveryMessage.Type.DISCOVER, "id", "PC", 37021);

        byte[] expected = {
                0, 7, 'F', 'S', 'H', 'A', 'R', 'E', '1',
                0,
                0, 2, 'i', 'd',
                0, 2, 'P', 'C',
                0, 0, (byte) 0x90, (byte) 0x9D
        };

        assertArrayEquals(expected, message.encode());
    }
}
