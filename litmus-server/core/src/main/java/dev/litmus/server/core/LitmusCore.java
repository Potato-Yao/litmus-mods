package dev.litmus.server.core;

import dev.litmus.server.core.auth.AuthPolicy;
import dev.litmus.server.core.net.CommandDispatcher;
import dev.litmus.server.core.net.FrameCodec;
import dev.litmus.server.core.net.SessionManager;
import dev.litmus.server.core.net.TcpTransportServer;
import dev.litmus.server.core.net.TransportServer;
import dev.litmus.server.core.net.UdsTransportServer;
import dev.litmus.server.core.spi.FakePlayerService;
import dev.litmus.server.core.spi.ServerAdapter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Core lifecycle coordinator for litmus-server (MC version-independent).
 *
 * <p>Owns the IPC transports and sessions: {@link #start} binds the configured
 * endpoints and {@link #stop} closes them. Fake players are deliberately left alone on
 * shutdown so that Carpet's own persistence rules decide their fate.</p>
 */
public final class LitmusCore {
    private static final Logger LOG = LoggerFactory.getLogger(LitmusCore.class);

    private final ServerAdapter adapter;
    private final AuthPolicy authPolicy;
    private final FakePlayerService fakePlayers;
    private final List<TransportServer> transports = new ArrayList<>();

    private SessionManager sessions;

    public LitmusCore(ServerAdapter adapter, AuthPolicy authPolicy, FakePlayerService fakePlayers) {
        this.adapter = Objects.requireNonNull(adapter, "adapter");
        this.authPolicy = Objects.requireNonNull(authPolicy, "authPolicy");
        this.fakePlayers = Objects.requireNonNull(fakePlayers, "fakePlayers");
    }

    public ServerAdapter adapter() {
        return adapter;
    }

    public AuthPolicy authPolicy() {
        return authPolicy;
    }

    /**
     * Bind the configured transports and start serving clients.
     *
     * @throws IllegalStateException    if the core is already running.
     * @throws UncheckedIOException     if an endpoint cannot be bound; any endpoint that
     *                                  was already opened is closed again.
     */
    public synchronized void start(LitmusServerConfig config) {
        Objects.requireNonNull(config, "config");
        if (sessions != null) {
            throw new IllegalStateException("litmus-server is already running");
        }

        CommandDispatcher dispatcher = new CommandDispatcher(adapter, fakePlayers, config.commandTimeout());
        SessionManager manager = new SessionManager(authPolicy, dispatcher,
                new FrameCodec(config.maxFrameBytes()), config.handshakeTimeout());

        List<TransportServer> started = new ArrayList<>();
        try {
            if (config.unixSocketPath() != null) {
                TransportServer uds = new UdsTransportServer(config.unixSocketPath(), manager);
                uds.start();
                started.add(uds);
            }
            if (config.tcpPort() != null) {
                TransportServer tcp = new TcpTransportServer(config.tcpBindAddress(), config.tcpPort(), manager);
                tcp.start();
                started.add(tcp);
            }
        } catch (IOException e) {
            closeAll(started);
            manager.close();
            throw new UncheckedIOException("could not start the litmus-server transports", e);
        }

        transports.addAll(started);
        sessions = manager;
        LOG.info("litmus-server listening on {}", endpoints());
    }

    /**
     * Stop accepting clients and close every open session. Idempotent.
     */
    public synchronized void stop() {
        closeAll(transports);
        transports.clear();
        if (sessions != null) {
            sessions.close();
            sessions = null;
            LOG.info("litmus-server stopped");
        }
    }

    public synchronized boolean isRunning() {
        return sessions != null;
    }

    /**
     * @return the bound endpoints in {@code tcp://host:port} / {@code uds://path} form.
     */
    public synchronized List<String> endpoints() {
        return transports.stream().map(TransportServer::describe).toList();
    }

    private static void closeAll(List<TransportServer> servers) {
        for (int i = servers.size() - 1; i >= 0; i--) {
            TransportServer server = servers.get(i);
            try {
                server.close();
            } catch (RuntimeException e) {
                LOG.warn("failed to close {}: {}", server.describe(), e.toString());
            }
        }
    }
}
