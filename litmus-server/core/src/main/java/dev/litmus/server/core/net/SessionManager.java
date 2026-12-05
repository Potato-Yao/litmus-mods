package dev.litmus.server.core.net;

import dev.litmus.server.core.auth.AuthPolicy;

import java.time.Duration;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Accepts connections from a transport and runs one {@link ClientSession} per connection.
 *
 * <p>Owns the worker threads and the shared handshake deadline scheduler, and tracks
 * live sessions so they can all be closed during shutdown.</p>
 */
public final class SessionManager implements Consumer<Connection>, AutoCloseable {
    private final AuthPolicy authPolicy;
    private final CommandHandler handler;
    private final FrameCodec codec;
    private final Duration handshakeTimeout;
    private final Set<ClientSession> sessions = ConcurrentHashMap.newKeySet();
    private final ExecutorService workers = Executors.newCachedThreadPool(daemonThreads("litmus-session"));
    private final ScheduledExecutorService deadlines =
            Executors.newSingleThreadScheduledExecutor(daemonThreads("litmus-session-deadline"));

    private volatile boolean closed;

    public SessionManager(AuthPolicy authPolicy,
                          CommandHandler handler,
                          FrameCodec codec,
                          Duration handshakeTimeout) {
        this.authPolicy = Objects.requireNonNull(authPolicy, "authPolicy");
        this.handler = Objects.requireNonNull(handler, "handler");
        this.codec = Objects.requireNonNull(codec, "codec");
        this.handshakeTimeout = Objects.requireNonNull(handshakeTimeout, "handshakeTimeout");
    }

    @Override
    public void accept(Connection connection) {
        if (closed) {
            connection.close();
            return;
        }
        ClientSession session = new ClientSession(
                connection, authPolicy, handler, codec, handshakeTimeout, deadlines, this::forget);
        sessions.add(session);
        if (closed) {
            // Shutdown started between the first check and registration.
            forget(session);
            session.close();
            return;
        }
        try {
            workers.execute(session);
        } catch (RejectedExecutionException e) {
            forget(session);
            connection.close();
        }
    }

    /**
     * @return the number of sessions that have not finished yet.
     */
    public int activeSessions() {
        return sessions.size();
    }

    @Override
    public void close() {
        closed = true;
        for (ClientSession session : sessions) {
            session.close();
        }
        sessions.clear();
        workers.shutdownNow();
        deadlines.shutdownNow();
    }

    private void forget(ClientSession session) {
        sessions.remove(session);
    }

    private static ThreadFactory daemonThreads(String name) {
        AtomicInteger counter = new AtomicInteger();
        return runnable -> {
            Thread thread = new Thread(runnable, name + "-" + counter.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }
}
