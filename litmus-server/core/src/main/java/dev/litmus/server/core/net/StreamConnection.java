package dev.litmus.server.core.net;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Objects;

/**
 * {@link Connection} backed by a plain stream pair, shared by the TCP and UDS transports.
 */
final class StreamConnection implements Connection {
    private final InputStream in;
    private final OutputStream out;
    private final Closeable underlying;
    private final String description;

    StreamConnection(InputStream in, OutputStream out, Closeable underlying, String description) {
        this.in = Objects.requireNonNull(in, "in");
        this.out = Objects.requireNonNull(out, "out");
        this.underlying = Objects.requireNonNull(underlying, "underlying");
        this.description = Objects.requireNonNull(description, "description");
    }

    @Override
    public InputStream in() {
        return in;
    }

    @Override
    public OutputStream out() {
        return out;
    }

    @Override
    public String describe() {
        return description;
    }

    @Override
    public void close() {
        try {
            underlying.close();
        } catch (IOException ignored) {
            // The peer is already gone; nothing useful can be done here.
        }
    }

    @Override
    public String toString() {
        return "Connection[" + description + "]";
    }
}
