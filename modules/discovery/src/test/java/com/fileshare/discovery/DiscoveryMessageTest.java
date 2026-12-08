package com.fileshare.discovery;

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
                DiscoveryMessage.Type.DISCOVER,
                "device-123",
                "My Laptop",
                37021);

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
        String oversizedName = "A".repeat(65);

        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> new DiscoveryMessage(
                        DiscoveryMessage.Type.DISCOVER,
                        "device-123",
                        oversizedName,
                        37021));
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
}
