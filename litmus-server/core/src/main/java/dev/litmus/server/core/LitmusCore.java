package dev.litmus.server.core;

import dev.litmus.server.core.auth.AuthPolicy;
import dev.litmus.server.core.spi.ServerAdapter;

import java.util.Objects;

/**
 * Core lifecycle coordinator for litmus-server (MC version-independent).
 */
public final class LitmusCore {
    private final ServerAdapter adapter;
    private final AuthPolicy authPolicy;

    public LitmusCore(ServerAdapter adapter, AuthPolicy authPolicy) {
        this.adapter = Objects.requireNonNull(adapter, "adapter");
        this.authPolicy = Objects.requireNonNull(authPolicy, "authPolicy");
    }

    public ServerAdapter adapter() {
        return adapter;
    }

    public AuthPolicy authPolicy() {
        return authPolicy;
    }

    public void start() {
        // TODO: Start UDS/TCP IPC server and session manager
    }

    public void stop() {
        // TODO: Gracefully close IPC server and active sessions
    }
}
