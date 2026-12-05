package dev.litmus.server.core.net;

import java.io.Closeable;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * One accepted IPC connection, independent of the transport that produced it.
 *
 * <p>Reads and writes are blocking. A connection is owned by the thread that handles
 * it; {@link #close()} may be called from any thread to unblock a pending read.</p>
 */
public interface Connection extends Closeable {
    InputStream in();

    OutputStream out();

    /**
     * @return a short human-readable description of the peer, for logs.
     */
    String describe();

    @Override
    void close();
}
