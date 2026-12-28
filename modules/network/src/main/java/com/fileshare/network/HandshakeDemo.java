package com.fileshare.network;

import com.fileshare.contracts.config.AppConfig;
import com.fileshare.contracts.model.FileMetadata;
import com.fileshare.contracts.port.PeerConnection;
import com.fileshare.contracts.protocol.MessageType;
import com.fileshare.contracts.protocol.ProtocolException;
import com.fileshare.contracts.protocol.ProtocolMessage;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** Single-request TCP console demonstration. No file bytes are transferred. */
public final class HandshakeDemo {
    private static final String EMPTY_SHA256 =
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

    private HandshakeDemo() {}

    public static void main(String[] args) {
        int status = run(args);
        if (status != 0) System.exit(status);
    }

    static int run(String[] args) {
        try {
            if (args.length >= 1 && args[0].equals("listen") && args.length <= 2) {
                int port = args.length == 2 ? parsePort(args[1]) : AppConfig.DEFAULT_TCP_PORT;
                try (ServerSocket server = new ServerSocket(port)) {
                    System.out.println("Listening on TCP port " + port);
                    try (PeerConnection connection = TcpConnection.accept(server.accept())) {
                        listen(connection, new BufferedReader(new InputStreamReader(
                                System.in, StandardCharsets.UTF_8)), System.out);
                    }
                }
            } else if (args.length == 3 && args[0].equals("send")) {
                int port = parsePort(args[2]);
                FileMetadata file = new FileMetadata(UUID.randomUUID().toString(),
                        "demo.txt", 0, EMPTY_SHA256);
                try (PeerConnection connection = TcpConnection.connect(InetAddress.getByName(args[1]), port, 5000)) {
                    send(connection, file, System.out);
                }
            } else {
                usage();
                return 2;
            }
        } catch (IOException | ProtocolException | IllegalArgumentException exception) {
            System.err.println("Handshake failed: " + exception.getMessage());
            return exception instanceof IllegalArgumentException ? 2 : 1;
        }
        return 0;
    }

    private static int parsePort(String value) {
        int port = Integer.parseInt(value);
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Port must be 1 to 65535");
        return port;
    }

    private static void usage() {
        System.err.println("Usage: HandshakeDemo listen [port] | HandshakeDemo send <ip> <port>");
    }

    static void listen(PeerConnection connection, BufferedReader console, PrintStream out)
            throws IOException, ProtocolException {
        ProtocolMessage request = receive(connection, out);
        if (request.type() != MessageType.TRANSFER_REQUEST) {
            throw new ProtocolException("Expected TRANSFER_REQUEST");
        }
        FileMetadata file = request.toFileMetadata();
        out.println("Accept " + file.fileName() + " (" + file.sizeBytes() + " bytes)? [y/n]");
        String answer;
        while (true) {
            answer = console.readLine();
            if (answer == null || answer.trim().equalsIgnoreCase("n") || answer.trim().equalsIgnoreCase("y")) break;
            out.println("Please enter y or n.");
        }
        ProtocolMessage response = answer != null && answer.trim().equalsIgnoreCase("y")
                ? ProtocolMessage.accept(file.transferId())
                : ProtocolMessage.reject(file.transferId(), "Declined by receiver");
        transmit(connection, response, out);
    }

    static void send(PeerConnection connection, FileMetadata file, PrintStream out)
            throws IOException, ProtocolException {
        transmit(connection, ProtocolMessage.request(file), out);
        ProtocolMessage reply = receive(connection, out);
        if (!reply.transferId().equals(file.transferId())
                || (reply.type() != MessageType.TRANSFER_ACCEPT && reply.type() != MessageType.TRANSFER_REJECT)) {
            throw new ProtocolException("Expected matching ACCEPT or REJECT");
        }
    }

    private static void transmit(PeerConnection connection, ProtocolMessage message, PrintStream out)
            throws IOException {
        connection.send(message);
        out.println("Sent: " + message);
    }

    private static ProtocolMessage receive(PeerConnection connection, PrintStream out)
            throws IOException, ProtocolException {
        ProtocolMessage message = connection.receive();
        message.validate();
        out.println("Received: " + message);
        return message;
    }
}
