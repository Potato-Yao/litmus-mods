package dev.litmus.server.core.net;

import java.io.IOException;

/**
 * A listening IPC endpoint. Implementations accept connections on a background thread
 * and hand each one to the configured handler on a worker thread.
 */
public interface TransportServer extends AutoCloseable {
    /**
     * Bind and start accepting connections. Returns once the endpoint can accept.
     *
     * @throws IOException if the endpoint cannot be bound.
     */
    void start() throws IOException;

    /**
     * @return the bound endpoint in {@code tcp://host:port} or {@code uds://path} form.
     */
    String describe();

    /**
     * Stop accepting, close open workers and release the endpoint. Idempotent.
     */
    @Override
    void close();
}
