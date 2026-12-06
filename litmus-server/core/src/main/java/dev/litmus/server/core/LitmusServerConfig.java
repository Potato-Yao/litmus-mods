package dev.litmus.server.core;

import java.nio.file.Path;
import java.util.Objects;

/**
 * Runtime configuration for {@code litmus-server}.
 */
public record LitmusServerConfig(
        Path socketPath,
        String authToken,
        long authTimeoutMillis,
        int maxCommandsPerTick,
        int maxChunkExtractionsPerTick,
        int maxPendingOutboundFrames) {

    public static final int DEFAULT_MAX_COMMANDS_PER_TICK = 256;
    public static final int DEFAULT_MAX_CHUNK_EXTRACTIONS_PER_TICK = 12;
    public static final int DEFAULT_MAX_PENDING_OUTBOUND_FRAMES = 512;
    public static final long DEFAULT_AUTH_TIMEOUT_MILLIS = 5_000L;

    public LitmusServerConfig {
        Objects.requireNonNull(socketPath, "socketPath");
        Objects.requireNonNull(authToken, "authToken");
        if (authToken.isBlank()) {
            throw new IllegalArgumentException("authToken must not be blank");
        }
        if (authTimeoutMillis <= 0) {
            throw new IllegalArgumentException("authTimeoutMillis must be positive");
        }
        if (maxCommandsPerTick <= 0) {
            throw new IllegalArgumentException("maxCommandsPerTick must be positive");
        }
        if (maxChunkExtractionsPerTick <= 0) {
            throw new IllegalArgumentException("maxChunkExtractionsPerTick must be positive");
        }
        if (maxPendingOutboundFrames <= 0) {
            throw new IllegalArgumentException("maxPendingOutboundFrames must be positive");
        }
    }

    public static LitmusServerConfig fromEnvironment(Path defaultSocketDir) {
        String envSocket = System.getenv("LITMUS_SOCKET_PATH");
        Path socketPath = (envSocket != null && !envSocket.isBlank())
                ? Path.of(envSocket)
                : defaultSocketDir.resolve("litmus.sock");

        String token = System.getenv("LITMUS_AUTH_TOKEN");
        if (token == null || token.isBlank()) {
            throw new IllegalStateException("LITMUS_AUTH_TOKEN environment variable must be set");
        }

        return new LitmusServerConfig(
                socketPath,
                token,
                DEFAULT_AUTH_TIMEOUT_MILLIS,
                DEFAULT_MAX_COMMANDS_PER_TICK,
                DEFAULT_MAX_CHUNK_EXTRACTIONS_PER_TICK,
                DEFAULT_MAX_PENDING_OUTBOUND_FRAMES);
    }
}
