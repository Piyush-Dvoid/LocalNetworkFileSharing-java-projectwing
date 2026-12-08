package com.fileshare.discovery;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Optional;

/**
 * Encodes and decodes UDP discovery announcements.
 *
 * Wire format: magic (UTF), type (unsigned byte), deviceId (UTF),
 * deviceName (UTF), tcpPort (int), using big-endian numeric values.
 */
public record DiscoveryMessage(Type type, String deviceId, String deviceName, int tcpPort) {

    public static final String MAGIC = "FSHARE1";
    public static final int MAX_PACKET_SIZE = 512;
    public static final int MAX_DEVICE_NAME_LENGTH = 64;

    public enum Type {
        DISCOVER(0),
        DISCOVER_RESPONSE(1);

        private final int wireId;

        Type(int wireId) {
            this.wireId = wireId;
        }

        public int wireId() {
            return wireId;
        }

        private static Optional<Type> fromWireId(int wireId) {
            for (Type type : values()) {
                if (type.wireId == wireId) {
                    return Optional.of(type);
                }
            }
            return Optional.empty();
        }
    }

    public DiscoveryMessage {
        if (type == null) {
            throw new IllegalArgumentException("type must not be null");
        }
        if (deviceId == null || deviceId.isBlank()) {
            throw new IllegalArgumentException("deviceId must not be blank");
        }
        if (deviceName == null || deviceName.isBlank()
                || deviceName.length() > MAX_DEVICE_NAME_LENGTH) {
            throw new IllegalArgumentException("deviceName must contain 1 to 64 characters");
        }
        if (tcpPort < 1 || tcpPort > 65_535) {
            throw new IllegalArgumentException("tcpPort out of range: " + tcpPort);
        }
    }

    public byte[] encode() {
        try {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            DataOutputStream output = new DataOutputStream(buffer);

            output.writeUTF(MAGIC);
            output.writeByte(type.wireId());
            output.writeUTF(deviceId);
            output.writeUTF(deviceName);
            output.writeInt(tcpPort);
            output.flush();

            byte[] packet = buffer.toByteArray();
            if (packet.length > MAX_PACKET_SIZE) {
                throw new IllegalArgumentException("Discovery packet exceeds 512 bytes");
            }
            return packet;
        } catch (IOException exception) {
            throw new IllegalArgumentException("Unable to encode discovery packet", exception);
        }
    }

    /**
     * Decodes exactly the first {@code length} bytes.
     * Invalid packets are represented by Optional.empty().
     */
    public static Optional<DiscoveryMessage> decode(byte[] data, int length) {
        if (data == null || length <= 0 || length > data.length
                || length > MAX_PACKET_SIZE) {
            return Optional.empty();
        }

        try {
            ByteArrayInputStream buffer = new ByteArrayInputStream(data, 0, length);
            DataInputStream input = new DataInputStream(buffer);

            if (!MAGIC.equals(input.readUTF())) {
                return Optional.empty();
            }

            Optional<Type> type = Type.fromWireId(input.readUnsignedByte());
            if (type.isEmpty()) {
                return Optional.empty();
            }

            String deviceId = input.readUTF();
            String deviceName = input.readUTF();
            int tcpPort = input.readInt();

            if (input.available() != 0) {
                return Optional.empty();
            }

            return Optional.of(new DiscoveryMessage(
                    type.get(), deviceId, deviceName, tcpPort));
        } catch (IOException | IllegalArgumentException exception) {
            return Optional.empty();
        }
    }
}
