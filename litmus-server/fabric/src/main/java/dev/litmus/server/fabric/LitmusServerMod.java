package dev.litmus.server.fabric;

import dev.litmus.server.core.LitmusCore;
import dev.litmus.server.core.LitmusServerConfig;
import dev.litmus.server.core.auth.AuthPolicy;
import dev.litmus.server.fabric.adapter.FabricServerAdapter;
import dev.litmus.server.fabric.adapter.FakePlayerServices;
import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.MinecraftServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;

/**
 * Fabric entrypoint: builds the core from the environment and ties it to the server
 * lifecycle.
 *
 * <p>Environment variables:</p>
 * <ul>
 *   <li>{@code LITMUS_AUTH_TOKEN} - required in production; a development default is used
 *       with a warning when unset.</li>
 *   <li>{@code LITMUS_UDS_PATH} - unix socket path; defaults to
 *       {@code $XDG_RUNTIME_DIR/litmus/litmus-server.sock} or the game directory.</li>
 *   <li>{@code LITMUS_TCP_PORT} - enables the TCP listener when set.</li>
 *   <li>{@code LITMUS_TCP_BIND} - TCP bind address, loopback by default.</li>
 * </ul>
 */
public final class LitmusServerMod implements DedicatedServerModInitializer {
    public static final String MOD_ID = "litmus-server";

    private static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    private static final String AUTH_TOKEN_ENV = "LITMUS_AUTH_TOKEN";
    private static final String UDS_PATH_ENV = "LITMUS_UDS_PATH";
    private static final String TCP_PORT_ENV = "LITMUS_TCP_PORT";
    private static final String TCP_BIND_ENV = "LITMUS_TCP_BIND";
    private static final String XDG_RUNTIME_DIR_ENV = "XDG_RUNTIME_DIR";
    private static final String DEVELOPMENT_TOKEN = "dev-token-change-me";
    private static final String SOCKET_FILE_NAME = "litmus-server.sock";

    private LitmusCore core;

    @Override
    public void onInitializeServer() {
        ServerLifecycleEvents.SERVER_STARTED.register(this::start);
        ServerLifecycleEvents.SERVER_STOPPING.register(this::stop);
    }

    private void start(MinecraftServer server) {
        LitmusServerConfig config;
        try {
            config = resolveConfig(server);
        } catch (RuntimeException e) {
            LOGGER.error("litmus-server configuration is invalid, IPC is disabled", e);
            return;
        }

        core = new LitmusCore(new FabricServerAdapter(server), new AuthPolicy(resolveToken()),
                FakePlayerServices.create(server));
        try {
            core.start(config);
        } catch (RuntimeException e) {
            LOGGER.error("litmus-server failed to start, IPC is disabled", e);
            core = null;
            return;
        }
        LOGGER.info("litmus-server initialized on MC {}, listening on {}",
                server.getServerVersion(), core.endpoints());
    }

    private void stop(MinecraftServer server) {
        LitmusCore running = core;
        core = null;
        if (running != null) {
            running.stop();
        }
    }

    private static String resolveToken() {
        String token = System.getenv(AUTH_TOKEN_ENV);
        if (token == null || token.isBlank()) {
            LOGGER.warn("{} is not set; falling back to the insecure development token", AUTH_TOKEN_ENV);
            return DEVELOPMENT_TOKEN;
        }
        return token.trim();
    }

    private static LitmusServerConfig resolveConfig(MinecraftServer server) {
        LitmusServerConfig config = LitmusServerConfig.unixSocket(resolveSocketPath());
        String port = System.getenv(TCP_PORT_ENV);
        if (port == null || port.isBlank()) {
            return config;
        }
        int tcpPort;
        try {
            tcpPort = Integer.parseInt(port.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(TCP_PORT_ENV + " is not a valid port: " + port, e);
        }
        return config.withTcp(resolveTcpBindAddress(), tcpPort);
    }

    private static Path resolveSocketPath() {
        String override = System.getenv(UDS_PATH_ENV);
        if (override != null && !override.isBlank()) {
            return Path.of(override.trim());
        }
        String runtimeDirectory = System.getenv(XDG_RUNTIME_DIR_ENV);
        if (runtimeDirectory != null && !runtimeDirectory.isBlank()) {
            return Path.of(runtimeDirectory, "litmus", SOCKET_FILE_NAME);
        }
        return FabricLoader.getInstance().getGameDir().resolve(SOCKET_FILE_NAME);
    }

    private static String resolveTcpBindAddress() {
        String bind = System.getenv(TCP_BIND_ENV);
        return bind == null || bind.isBlank() ? LitmusServerConfig.DEFAULT_TCP_BIND_ADDRESS : bind.trim();
    }
}
