import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;

/**
 * Throughput benchmark (#49). Not part of the Maven build. Standalone copy of the upload/download loop.
 *
 * <p>SHA-256 is computed on both sides only to measure its CPU cost. The digests are not exchanged or
 * compared, so this does not verify file integrity.
 *
 * <pre>
 *   java TransferBenchmark.java loopback [sizeMiB]
 *   java TransferBenchmark.java server                  (receiving machine)
 *   java TransferBenchmark.java client HOST [sizeMiB]   (sending machine)
 * </pre>
 */
public class TransferBenchmark {
    private static final int PORT = 37099;
    private static final int RUNS = 3;
    private static final int[] CHUNKS_KIB = {8, 16, 32, 64, 128, 256, 512, 1024};

    public static void main(String[] args) throws Exception {
        String mode = args.length > 0 ? args[0] : "loopback";
        switch (mode) {
            case "server" -> {
                try (ServerSocket server = new ServerSocket(PORT)) {
                    System.out.println("Listening on " + PORT + " (Ctrl+C to stop)");
                    serve(server);
                }
            }
            case "client" -> {
                if (args.length < 2) throw new IllegalArgumentException("client needs HOST");
                run(args[1], PORT, args.length > 2 ? Integer.parseInt(args[2]) : 100);
            }
            case "loopback" -> {
                try (ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
                    Thread acceptor = new Thread(() -> serve(server));
                    acceptor.setDaemon(true);
                    acceptor.start();
                    run(InetAddress.getLoopbackAddress().getHostAddress(), server.getLocalPort(),
                            args.length > 1 ? Integer.parseInt(args[1]) : 256);
                }
            }
            default -> throw new IllegalArgumentException("Unknown mode: " + mode);
        }
    }

    private static void run(String host, int port, int sizeMiB) throws Exception {
        Path source = Files.createTempFile("bench-src", ".bin");
        try {
            byte[] block = new byte[1 << 20];
            new Random(49).nextBytes(block);
            try (OutputStream out = Files.newOutputStream(source)) {
                for (int i = 0; i < sizeMiB; i++) out.write(block);
            }
            send(host, port, source, 64 * 1024, false, true); // warm-up

            System.out.println("\nFile: " + sizeMiB + " MiB, median of " + RUNS + " runs, MiB/s\n");
            System.out.println("| Chunk | Stream + hash | Stream, no hash | Channel + hash | Channel, no hash |");
            System.out.println("|---|---|---|---|---|");
            for (int kib : CHUNKS_KIB) {
                StringBuilder row = new StringBuilder("| " + kib + " KiB |");
                for (boolean channel : new boolean[] {false, true}) {
                    for (boolean hash : new boolean[] {true, false}) {
                        row.append(String.format(" %.1f |",
                                median(host, port, source, kib * 1024, channel, hash, 1, sizeMiB)));
                    }
                }
                System.out.println(row);
            }

            System.out.println("\nAggregate MiB/s, channel + hash\n");
            System.out.println("| Chunk | 1 transfer | 2 | 3 | 4 |");
            System.out.println("|---|---|---|---|---|");
            for (int kib : new int[] {32, 64, 128, 256}) {
                StringBuilder row = new StringBuilder("| " + kib + " KiB |");
                for (int n = 1; n <= 4; n++) {
                    row.append(String.format(" %.1f |",
                            median(host, port, source, kib * 1024, true, true, n, sizeMiB)));
                }
                System.out.println(row);
            }
        } finally {
            Files.deleteIfExists(source);
        }
    }

    private static double median(String host, int port, Path source, int chunk, boolean channel,
            boolean hash, int parallel, int sizeMiB) throws Exception {
        double[] results = new double[RUNS];
        ExecutorService pool = Executors.newFixedThreadPool(parallel);
        try {
            for (int r = 0; r < RUNS; r++) {
                List<Callable<Void>> jobs = Collections.nCopies(parallel, () -> {
                    send(host, port, source, chunk, channel, hash);
                    return null;
                });
                long start = System.nanoTime();
                for (Future<Void> f : pool.invokeAll(jobs)) f.get();
                results[r] = (double) sizeMiB * parallel / ((System.nanoTime() - start) / 1e9);
            }
        } finally {
            pool.shutdown();
        }
        Arrays.sort(results);
        return results[RUNS / 2];
    }

    private static void send(String host, int port, Path source, int chunk, boolean channel, boolean hash)
            throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (Socket socket = new Socket(host, port)) {
            socket.setSoTimeout(60_000);
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
            out.writeInt(chunk);
            out.writeBoolean(channel);
            out.writeBoolean(hash);
            out.writeLong(Files.size(source));
            byte[] buffer = new byte[chunk];
            if (channel) {
                try (FileChannel file = FileChannel.open(source)) {
                    int n;
                    while ((n = file.read(ByteBuffer.wrap(buffer))) != -1) {
                        if (hash) digest.update(buffer, 0, n);
                        out.write(buffer, 0, n);
                    }
                }
            } else {
                try (InputStream file = new BufferedInputStream(Files.newInputStream(source), chunk)) {
                    int n;
                    while ((n = file.read(buffer)) != -1) {
                        if (hash) digest.update(buffer, 0, n);
                        out.write(buffer, 0, n);
                    }
                }
            }
            out.flush();
            if (socket.getInputStream().read() != 1) throw new IOException("Receiver did not confirm");
        }
    }

    private static void serve(ServerSocket server) {
        while (!server.isClosed()) {
            try {
                Socket socket = server.accept();
                Thread worker = new Thread(() -> receive(socket));
                worker.setDaemon(true);
                worker.start();
            } catch (IOException e) {
                if (!server.isClosed()) System.err.println("Accept failed: " + e);
            }
        }
    }

    private static void receive(Socket socket) {
        Path target = null;
        try (socket) {
            socket.setSoTimeout(60_000);
            DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
            int chunk = in.readInt();
            boolean channel = in.readBoolean();
            boolean hash = in.readBoolean();
            long remaining = in.readLong();
            if (chunk < 1 || chunk > (1 << 20) || remaining < 0 || remaining > (4L << 30)) {
                throw new IOException("Bad header");
            }
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            target = Files.createTempFile("bench-dst", ".part");
            byte[] buffer = new byte[chunk];
            try (FileChannel file = FileChannel.open(target, StandardOpenOption.WRITE);
                    OutputStream stream = new BufferedOutputStream(
                            java.nio.channels.Channels.newOutputStream(file), chunk)) {
                while (remaining > 0) {
                    int n = in.read(buffer, 0, (int) Math.min(chunk, remaining));
                    if (n < 0) throw new EOFException("Sender closed early");
                    if (hash) digest.update(buffer, 0, n);
                    if (channel) {
                        ByteBuffer data = ByteBuffer.wrap(buffer, 0, n);
                        while (data.hasRemaining()) file.write(data);
                    } else {
                        stream.write(buffer, 0, n);
                    }
                    remaining -= n;
                }
            }
            socket.getOutputStream().write(1);
        } catch (IOException | NoSuchAlgorithmException e) {
            System.err.println("Receive failed: " + e);
        } finally {
            if (target != null) {
                try {
                    Files.deleteIfExists(target);
                } catch (IOException e) {
                    System.err.println("Could not delete " + target);
                }
            }
        }
    }
}
