package dev.litmus.server.core;

import dev.litmus.server.core.net.FrameCodec;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;

/**
 * Resolved runtime settings for the embedded IPC bridge.
 *
 * <p>Platform layers read environment or config files and build this record; core never
 * looks at the environment itself. At least one transport must be enabled.</p>
 *
 * @param unixSocketPath  unix domain socket to listen on, or {@code null} to disable UDS.
 * @param tcpBindAddress  interface address for the TCP listener; defaults to loopback.
 * @param tcpPort         TCP port, or {@code null} to disable TCP.
 * @param handshakeTimeout maximum time a client may take to send its first frame.
 * @param commandTimeout   maximum time to wait for the server thread to answer a command.
 * @param maxFrameBytes    largest accepted decompressed frame payload.
 */
public record LitmusServerConfig(Path unixSocketPath,
                                 String tcpBindAddress,
                                 Integer tcpPort,
                                 Duration handshakeTimeout,
                                 Duration commandTimeout,
                                 int maxFrameBytes) {
    public static final String DEFAULT_TCP_BIND_ADDRESS = "127.0.0.1";
    public static final Duration DEFAULT_HANDSHAKE_TIMEOUT = Duration.ofSeconds(5);
    public static final Duration DEFAULT_COMMAND_TIMEOUT = Duration.ofSeconds(5);

    public LitmusServerConfig {
        if (unixSocketPath == null && tcpPort == null) {
            throw new IllegalArgumentException("at least one transport must be enabled");
        }
        if (tcpPort != null && (tcpPort < 1 || tcpPort > 0xFFFF)) {
            throw new IllegalArgumentException("tcpPort out of range: " + tcpPort);
        }
        tcpBindAddress = tcpBindAddress == null || tcpBindAddress.isBlank()
                ? DEFAULT_TCP_BIND_ADDRESS
                : tcpBindAddress.trim();
        requirePositive(handshakeTimeout, "handshakeTimeout");
        requirePositive(commandTimeout, "commandTimeout");
        if (maxFrameBytes <= 0) {
            throw new IllegalArgumentException("maxFrameBytes must be positive: " + maxFrameBytes);
        }
    }

    /**
     * UDS-only configuration with default timeouts.
     */
    public static LitmusServerConfig unixSocket(Path socketPath) {
        return new LitmusServerConfig(socketPath, DEFAULT_TCP_BIND_ADDRESS, null,
                DEFAULT_HANDSHAKE_TIMEOUT, DEFAULT_COMMAND_TIMEOUT, FrameCodec.DEFAULT_MAX_PAYLOAD);
    }

    /**
     * @return a copy of this configuration that also listens on TCP.
     */
    public LitmusServerConfig withTcp(String bindAddress, int port) {
        return new LitmusServerConfig(unixSocketPath, bindAddress, port,
                handshakeTimeout, commandTimeout, maxFrameBytes);
    }

    private static void requirePositive(Duration value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isNegative() || value.isZero()) {
            throw new IllegalArgumentException(name + " must be positive: " + value);
        }
    }
}
