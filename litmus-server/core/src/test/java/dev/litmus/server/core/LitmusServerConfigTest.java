package dev.litmus.server.core;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class LitmusServerConfigTest {
    private static final Path SOCKET = Path.of("/tmp/litmus.sock");

    @Test
    void unixSocketOnlyConfiguration() {
        LitmusServerConfig config = LitmusServerConfig.unixSocket(SOCKET);

        assertEquals(SOCKET, config.unixSocketPath());
        assertNull(config.tcpPort());
        assertEquals(LitmusServerConfig.DEFAULT_TCP_BIND_ADDRESS, config.tcpBindAddress());
        assertEquals(LitmusServerConfig.DEFAULT_HANDSHAKE_TIMEOUT, config.handshakeTimeout());
    }

    @Test
    void withTcpKeepsTheUnixSocket() {
        LitmusServerConfig config = LitmusServerConfig.unixSocket(SOCKET).withTcp("10.0.0.5", 25575);

        assertEquals(SOCKET, config.unixSocketPath());
        assertEquals("10.0.0.5", config.tcpBindAddress());
        assertEquals(25575, config.tcpPort());
    }

    @Test
    void requiresAtLeastOneTransport() {
        assertThrows(IllegalArgumentException.class, () -> new LitmusServerConfig(
                null, "127.0.0.1", null, Duration.ofSeconds(1), Duration.ofSeconds(1), 1024));
    }

    @Test
    void rejectsOutOfRangeTcpPort() {
        assertThrows(IllegalArgumentException.class, () -> new LitmusServerConfig(
                SOCKET, "127.0.0.1", 0, Duration.ofSeconds(1), Duration.ofSeconds(1), 1024));
        assertThrows(IllegalArgumentException.class, () -> new LitmusServerConfig(
                SOCKET, "127.0.0.1", 70000, Duration.ofSeconds(1), Duration.ofSeconds(1), 1024));
    }

    @Test
    void rejectsNonPositiveTimeoutsAndFrameLimit() {
        assertThrows(IllegalArgumentException.class, () -> new LitmusServerConfig(
                SOCKET, null, null, Duration.ZERO, Duration.ofSeconds(1), 1024));
        assertThrows(IllegalArgumentException.class, () -> new LitmusServerConfig(
                SOCKET, null, null, Duration.ofSeconds(1), Duration.ZERO, 1024));
        assertThrows(IllegalArgumentException.class, () -> new LitmusServerConfig(
                SOCKET, null, null, Duration.ofSeconds(1), Duration.ofSeconds(1), 0));
    }

    @Test
    void defaultsTcpBindAddressToLoopback() {
        LitmusServerConfig config = new LitmusServerConfig(
                SOCKET, "  ", 25575, Duration.ofSeconds(1), Duration.ofSeconds(1), 1024);

        assertEquals(LitmusServerConfig.DEFAULT_TCP_BIND_ADDRESS, config.tcpBindAddress());
    }
}
