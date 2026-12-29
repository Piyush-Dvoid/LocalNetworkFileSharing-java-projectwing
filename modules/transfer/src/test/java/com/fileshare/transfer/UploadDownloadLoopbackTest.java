package com.fileshare.transfer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fileshare.contracts.model.FileMetadata;
import com.fileshare.contracts.model.TransferDirection;
import com.fileshare.contracts.model.TransferSession;
import com.fileshare.contracts.model.TransferStatus;
import com.fileshare.contracts.port.FileService;
import com.fileshare.contracts.port.PeerConnection;
import com.fileshare.contracts.protocol.MessageType;
import com.fileshare.contracts.protocol.ProtocolMessage;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** UploadTask and DownloadTask over a real loopback socket. */
class UploadDownloadLoopbackTest {

    @TempDir
    Path dir;

    @Test
    @Timeout(10)
    void receivedFileMatchesAndBothSessionsComplete() throws Exception {
        byte[] data = new byte[100_000];
        new Random(26).nextBytes(data);
        Path source = Files.write(dir.resolve("source.bin"), data);
        Path target = Files.createDirectory(dir.resolve("received"));
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        FileMetadata metadata = new FileMetadata("t1", "f.bin", data.length, hash);

        InMemoryTransferStore sendStore = new InMemoryTransferStore();
        InMemoryTransferStore receiveStore = new InMemoryTransferStore();
        TransferSession sending = new TransferSession(metadata, null, TransferDirection.values()[0]);
        TransferSession receiving = new TransferSession(metadata, null, TransferDirection.values()[1]);
        sendStore.register(sending);
        receiveStore.register(receiving);
        FileService files = new LocalFiles();

        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                Socket client = new Socket(server.getInetAddress(), server.getLocalPort());
                Socket accepted = server.accept()) {
            Thread download = new Thread(new DownloadTask(
                    receiving, new SocketConnection(accepted), files, target, 4096, receiveStore));
            download.start();
            new UploadTask(sending, new SocketConnection(client), source, 4096, sendStore, files).run();
            download.join(5000);
            assertFalse(download.isAlive());
        }

        assertEquals(TransferStatus.COMPLETED, sending.status());
        assertEquals(TransferStatus.COMPLETED, receiving.status());
        assertEquals("SHA-256 verified", sending.message().orElse(""));
        assertEquals("SHA-256 verified", receiving.message().orElse(""));
        assertArrayEquals(data, Files.readAllBytes(target.resolve("f.bin")));
    }

    @Test
    @Timeout(10)
    void corruptedBytesInFlightFailBothSidesAndDeletePartFile() throws Exception {
        byte[] data = new byte[100_000];
        new Random(34).nextBytes(data);
        Path source = Files.write(dir.resolve("source.bin"), data);
        Path target = Files.createDirectory(dir.resolve("received"));
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        FileMetadata metadata = new FileMetadata("t2", "f.bin", data.length, hash);

        InMemoryTransferStore sendStore = new InMemoryTransferStore();
        InMemoryTransferStore receiveStore = new InMemoryTransferStore();
        TransferSession sending = new TransferSession(metadata, null, TransferDirection.UPLOAD);
        TransferSession receiving = new TransferSession(metadata, null, TransferDirection.DOWNLOAD);
        sendStore.register(sending);
        receiveStore.register(receiving);
        FileService files = new LocalFiles();
        AtomicBoolean corrupted = new AtomicBoolean(false);

        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                Socket client = new Socket(server.getInetAddress(), server.getLocalPort());
                Socket accepted = server.accept()) {
            Thread download = new Thread(new DownloadTask(
                    receiving, new SocketConnection(accepted), files, target, 4096, receiveStore));
            download.start();
            new UploadTask(sending, new SocketConnection(client), source, 4096, sendStore, files,
                    (buffer, length) -> {
                        if (corrupted.compareAndSet(false, true) && length > 0) {
                            buffer[0] ^= 0xFF;
                        }
                    }).run();
            download.join(5000);
            assertFalse(download.isAlive());
        }

        assertTrue(corrupted.get());
        assertEquals(TransferStatus.FAILED, sending.status());
        assertEquals(TransferStatus.FAILED, receiving.status());
        assertTrue(receiving.message().orElse("").contains("integrity check failed"));
        assertTrue(sending.message().orElse("").contains("integrity check failed"));
        assertFalse(Files.exists(target.resolve("f.bin")));
        try (Stream<Path> entries = Files.list(target)) {
            assertTrue(entries.findAny().isEmpty(), "Corrupt .part file must be deleted");
        }
    }

    /** Test-only framing; transfer must not depend on the network module. */
    static class SocketConnection implements PeerConnection {
        private final Socket socket;

        SocketConnection(Socket socket) {
            this.socket = socket;
        }

        @Override public void send(ProtocolMessage message) throws IOException {
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());
            out.writeUTF(message.type().name());
            out.writeUTF(message.transferId());
            out.writeInt(message.fields().size());
            for (Map.Entry<String, String> field : message.fields().entrySet()) {
                out.writeUTF(field.getKey());
                out.writeUTF(field.getValue());
            }
            out.flush();
        }

        @Override public ProtocolMessage receive() throws IOException {
            DataInputStream in = new DataInputStream(input());
            MessageType type = MessageType.valueOf(in.readUTF());
            String transferId = in.readUTF();
            Map<String, String> fields = new HashMap<>();
            for (int i = in.readInt(); i > 0; i--) {
                fields.put(in.readUTF(), in.readUTF());
            }
            return new ProtocolMessage(type, transferId, fields);
        }

        private InputStream buffered;

        private synchronized InputStream input() throws IOException {
            if (buffered == null) {
                buffered = new java.io.BufferedInputStream(socket.getInputStream());
            }
            return buffered;
        }

        @Override public boolean awaitIncoming(int timeoutMs) throws IOException {
            InputStream in = input();
            int previous = socket.getSoTimeout();
            socket.setSoTimeout(timeoutMs);
            try {
                in.mark(1);
                if (in.read() >= 0) {
                    in.reset();
                }
                return true;
            } catch (java.net.SocketTimeoutException e) {
                return false;
            } finally {
                socket.setSoTimeout(previous);
            }
        }

        @Override public InputStream rawInput() throws IOException { return input(); }
        @Override public OutputStream rawOutput() throws IOException { return socket.getOutputStream(); }
        @Override public String remoteDescription() { return "loopback"; }

        @Override public void close() {
            try {
                socket.close();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    /** Minimal file service; transfer must not depend on the file module. */
    static final class LocalFiles implements FileService {
        @Override public ChunkReader openChunkReader(Path file, int bufferSize) throws IOException {
            InputStream in = Files.newInputStream(file);
            return new ChunkReader() {
                @Override public int read(byte[] destination) throws IOException { return in.read(destination); }
                @Override public void close() throws IOException { in.close(); }
            };
        }

        @Override public Path partFileFor(Path targetDir, String name) throws IOException {
            return Files.createTempFile(targetDir, "download", ".part");
        }

        @Override public Path finalizeDownload(Path part, Path targetDir, String name) throws IOException {
            return Files.move(part, targetDir.resolve(name));
        }

        @Override public void confirmFinalizedDownload(Path file) { }
        @Override public void rollbackFinalizedDownload(Path file) throws IOException { Files.deleteIfExists(file); }

        @Override public void deletePartFile(Path part) {
            try {
                Files.deleteIfExists(part);
            } catch (IOException e) {
                // the interface forbids throwing here
            }
        }

        @Override public FileMetadata describe(Path file, String id) { throw new UnsupportedOperationException(); }
    }
}
