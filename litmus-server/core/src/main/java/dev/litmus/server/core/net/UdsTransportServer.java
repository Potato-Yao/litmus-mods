package dev.litmus.server.core.net;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

/**
 * Unix domain socket transport for litmus-server, used for same-host engine traffic
 * where the socket filesystem permissions are the first line of defence.
 *
 * <p>A leftover socket file from an unclean shutdown is removed, but only after
 * confirming that no process is still accepting on it. The socket is created with
 * owner-only permissions when the filesystem supports POSIX attributes.</p>
 */
public final class UdsTransportServer implements TransportServer {
    private static final Logger LOG = LoggerFactory.getLogger(UdsTransportServer.class);
    private static final int BACKLOG = 64;
    private static final long JOIN_MILLIS = 1000L;

    private final Path socketPath;
    private final Consumer<Connection> handler;
    private final ExecutorService workers = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "litmus-uds-worker");
        thread.setDaemon(true);
        return thread;
    });

    private volatile ServerSocketChannel channel;
    private volatile Thread acceptThread;

    /**
     * @param socketPath filesystem path of the unix socket; parent directories are created.
     * @param handler    invoked once per accepted connection on a worker thread.
     */
    public UdsTransportServer(Path socketPath, Consumer<Connection> handler) {
        this.socketPath = Objects.requireNonNull(socketPath, "socketPath").toAbsolutePath().normalize();
        this.handler = Objects.requireNonNull(handler, "handler");
    }

    /**
     * @return the filesystem path this transport binds to.
     */
    public Path socketPath() {
        return socketPath;
    }

    @Override
    public void start() throws IOException {
        if (channel != null) {
            throw new IllegalStateException("transport already started");
        }
        Path parent = socketPath.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        clearStaleSocket();

        UnixDomainSocketAddress address;
        try {
            address = UnixDomainSocketAddress.of(socketPath);
        } catch (IllegalArgumentException e) {
            throw new IOException("invalid unix socket path: " + socketPath, e);
        }

        ServerSocketChannel bound = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        try {
            bound.bind(address, BACKLOG);
        } catch (IOException e) {
            bound.close();
            throw e;
        }
        restrictPermissions();
        channel = bound;

        Thread thread = new Thread(this::acceptLoop, "litmus-uds-accept");
        thread.setDaemon(true);
        acceptThread = thread;
        thread.start();
        LOG.info("uds transport listening on {}", describe());
    }

    @Override
    public String describe() {
        return "uds://" + socketPath;
    }

    @Override
    public void close() {
        ServerSocketChannel bound = channel;
        channel = null;
        boolean owned = bound != null;
        if (bound != null) {
            try {
                bound.close();
            } catch (IOException ignored) {
                // Closing a listener is best effort.
            }
        }
        Thread thread = acceptThread;
        acceptThread = null;
        if (thread != null && thread != Thread.currentThread()) {
            try {
                thread.join(JOIN_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        workers.shutdownNow();
        if (!owned) {
            // Never bound, so the socket file (if any) belongs to another process.
            return;
        }
        try {
            Files.deleteIfExists(socketPath);
        } catch (IOException e) {
            LOG.debug("could not remove socket file {}: {}", socketPath, e.toString());
        }
    }

    private void acceptLoop() {
        while (true) {
            ServerSocketChannel bound = channel;
            if (bound == null || !bound.isOpen()) {
                return;
            }
            SocketChannel client;
            try {
                client = bound.accept();
            } catch (IOException e) {
                if (!bound.isOpen()) {
                    return;
                }
                LOG.warn("uds accept failed: {}", e.toString());
                continue;
            }
            if (client == null) {
                continue;
            }
            submit(client);
        }
    }

    private void submit(SocketChannel client) {
        Connection connection = new StreamConnection(
                Channels.newInputStream(client),
                Channels.newOutputStream(client),
                client,
                "uds:" + socketPath);
        try {
            workers.execute(() -> invoke(connection));
        } catch (RejectedExecutionException e) {
            LOG.warn("uds connection rejected, transport is shutting down");
            connection.close();
        }
    }

    private void invoke(Connection connection) {
        try {
            handler.accept(connection);
        } catch (RuntimeException e) {
            LOG.warn("uds connection handler failed: {}", e.toString());
            connection.close();
        }
    }

    /**
     * Remove a socket file left behind by a previous process, unless it is still served.
     */
    private void clearStaleSocket() throws IOException {
        if (!Files.exists(socketPath, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (isServed(socketPath)) {
            throw new IOException("unix socket is already in use by another process: " + socketPath);
        }
        Files.delete(socketPath);
        LOG.info("removed stale unix socket {}", socketPath);
    }

    private static boolean isServed(Path path) {
        try (SocketChannel probe = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            probe.connect(UnixDomainSocketAddress.of(path));
            return true;
        } catch (IOException | IllegalArgumentException e) {
            return false;
        }
    }

    private void restrictPermissions() {
        try {
            Files.setPosixFilePermissions(socketPath, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException | IOException e) {
            LOG.debug("could not restrict permissions on {}: {}", socketPath, e.toString());
        }
    }
}
