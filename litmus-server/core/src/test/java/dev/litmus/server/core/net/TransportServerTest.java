package dev.litmus.server.core.net;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TransportServerTest {
    private static final byte[] PING = "ping".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] PONG = "pong".getBytes(StandardCharsets.US_ASCII);

    @Test
    void tcpDeliversConnections() throws Exception {
        AtomicReference<String> received = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        TcpTransportServer server = new TcpTransportServer("127.0.0.1", 0, echoHandler(received, done));
        server.start();
        try {
            assertTrue(server.describe().startsWith("tcp://127.0.0.1:"));
            assertTrue(server.boundPort() > 0);

            try (Socket client = new Socket("127.0.0.1", server.boundPort())) {
                client.getOutputStream().write(PING);
                client.getOutputStream().flush();
                assertArrayEquals(PONG, client.getInputStream().readNBytes(PONG.length));
            }

            assertTrue(done.await(5, TimeUnit.SECONDS), "handler did not run");
            assertEquals("ping", received.get());
        } finally {
            server.close();
        }
    }

    @Test
    void tcpStopsAcceptingAfterClose() throws Exception {
        TcpTransportServer server = new TcpTransportServer("127.0.0.1", 0, connection -> connection.close());
        server.start();
        int port = server.boundPort();
        server.close();

        assertThrows(IOException.class, () -> {
            try (Socket client = new Socket()) {
                client.connect(new InetSocketAddress("127.0.0.1", port), 1000);
            }
        });
    }

    @Test
    void udsDeliversConnections(@TempDir Path directory) throws Exception {
        Path socketPath = directory.resolve("litmus.sock");
        AtomicReference<String> received = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        UdsTransportServer server = new UdsTransportServer(socketPath, echoHandler(received, done));
        server.start();
        try {
            assertTrue(Files.exists(socketPath));
            assertEquals("uds://" + socketPath.toAbsolutePath().normalize(), server.describe());

            try (SocketChannel client = SocketChannel.open(StandardProtocolFamily.UNIX)) {
                client.connect(UnixDomainSocketAddress.of(socketPath));
                OutputStream out = Channels.newOutputStream(client);
                out.write(PING);
                out.flush();
                assertArrayEquals(PONG, Channels.newInputStream(client).readNBytes(PONG.length));
            }

            assertTrue(done.await(5, TimeUnit.SECONDS), "handler did not run");
            assertEquals("ping", received.get());
        } finally {
            server.close();
        }
        assertFalse(Files.exists(socketPath), "socket file must be removed on close");
    }

    @Test
    void udsReplacesStaleSocketFile(@TempDir Path directory) throws Exception {
        Path socketPath = directory.resolve("litmus.sock");
        Files.writeString(socketPath, "leftover from an unclean shutdown");

        UdsTransportServer server = new UdsTransportServer(socketPath, connection -> connection.close());
        server.start();
        try {
            assertTrue(Files.exists(socketPath));
        } finally {
            server.close();
        }
    }

    @Test
    void udsRejectsAnotherListenerOnTheSamePath(@TempDir Path directory) throws Exception {
        Path socketPath = directory.resolve("litmus.sock");
        UdsTransportServer first = new UdsTransportServer(socketPath, connection -> connection.close());
        first.start();
        try {
            UdsTransportServer second = new UdsTransportServer(socketPath, connection -> connection.close());
            assertThrows(IOException.class, second::start);
        } finally {
            first.close();
        }
    }

    @Test
    void closeDoesNotRemoveASocketItNeverBound(@TempDir Path directory) throws Exception {
        Path socketPath = directory.resolve("litmus.sock");
        Files.writeString(socketPath, "owned by another process");

        UdsTransportServer server = new UdsTransportServer(socketPath, connection -> connection.close());
        server.close();

        assertTrue(Files.exists(socketPath), "a transport that never bound must not delete the path");
    }

    private static Consumer<Connection> echoHandler(AtomicReference<String> received, CountDownLatch done) {
        return connection -> {
            try {
                received.set(new String(connection.in().readNBytes(PING.length), StandardCharsets.US_ASCII));
                connection.out().write(PONG);
                connection.out().flush();
            } catch (IOException e) {
                // The assertion in the test body reports a failed exchange.
            } finally {
                connection.close();
                done.countDown();
            }
        };
    }
}
