package dev.litmus.server.core;

import java.nio.file.Files;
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
        int maxPendingOutboundFrames,
        Path shmPath,
        int shmSlotCount) {

    public static final int DEFAULT_MAX_COMMANDS_PER_TICK = 256;
    public static final int DEFAULT_MAX_CHUNK_EXTRACTIONS_PER_TICK = 256;
    public static final int DEFAULT_MAX_PENDING_OUTBOUND_FRAMES = 512;
    public static final long DEFAULT_AUTH_TIMEOUT_MILLIS = 5_000L;
    public static final int DEFAULT_SHM_SLOT_COUNT = 16_384; // 256 MB data ring

    public LitmusServerConfig(
            Path socketPath,
            String authToken,
            long authTimeoutMillis,
            int maxCommandsPerTick,
            int maxChunkExtractionsPerTick,
            int maxPendingOutboundFrames) {
        this(
                socketPath,
                authToken,
                authTimeoutMillis,
                maxCommandsPerTick,
                maxChunkExtractionsPerTick,
                maxPendingOutboundFrames,
                null,
                DEFAULT_SHM_SLOT_COUNT);
    }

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
        if (shmSlotCount <= 0 || (shmSlotCount & (shmSlotCount - 1)) != 0) {
            throw new IllegalArgumentException("shmSlotCount must be a positive power of two");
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

        int maxExtractions = parsePositiveIntEnv(
                "LITMUS_MAX_CHUNK_EXTRACTIONS_PER_TICK", DEFAULT_MAX_CHUNK_EXTRACTIONS_PER_TICK);
        int shmSlots = parsePowerOfTwoEnv("LITMUS_SHM_SLOTS", DEFAULT_SHM_SLOT_COUNT);

        String envShmPath = System.getenv("LITMUS_SHM_PATH");
        Path shmPath;
        if ("none".equalsIgnoreCase(envShmPath) || "off".equalsIgnoreCase(envShmPath)) {
            shmPath = null;
        } else if (envShmPath != null && !envShmPath.isBlank()) {
            shmPath = Path.of(envShmPath);
        } else {
            Path devShm = Path.of("/dev/shm");
            Path shmDir = Files.isDirectory(devShm) ? devShm : defaultSocketDir;
            shmPath = shmDir.resolve("litmus-" + ProcessHandle.current().pid() + ".shm");
        }

        return new LitmusServerConfig(
                socketPath,
                token,
                DEFAULT_AUTH_TIMEOUT_MILLIS,
                DEFAULT_MAX_COMMANDS_PER_TICK,
                maxExtractions,
                DEFAULT_MAX_PENDING_OUTBOUND_FRAMES,
                shmPath,
                shmSlots);
    }

    private static int parsePositiveIntEnv(String name, int defaultValue) {
        String raw = System.getenv(name);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        int parsed = Integer.parseInt(raw.trim());
        if (parsed <= 0) {
            throw new IllegalArgumentException(name + " must be positive, got: " + parsed);
        }
        return parsed;
    }

    private static int parsePowerOfTwoEnv(String name, int defaultValue) {
        int val = parsePositiveIntEnv(name, defaultValue);
        if ((val & (val - 1)) != 0) {
            throw new IllegalArgumentException(name + " must be a power of two, got: " + val);
        }
        return val;
    }
}
