package dev.litmus.server.core.net;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

/**
 * TCP transport for litmus-server.
 *
 * <p>Intended for cross-machine development traffic. It is off unless explicitly
 * configured and should be bound to a private address, because every connection must
 * still authenticate before it can issue commands.</p>
 */
public final class TcpTransportServer implements TransportServer {
    private static final Logger LOG = LoggerFactory.getLogger(TcpTransportServer.class);
    private static final int BACKLOG = 64;
    private static final long JOIN_MILLIS = 1000L;

    private final String bindAddress;
    private final int port;
    private final Consumer<Connection> handler;
    private final ExecutorService workers = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "litmus-tcp-worker");
        thread.setDaemon(true);
        return thread;
    });

    private volatile ServerSocket serverSocket;
    private volatile Thread acceptThread;
    private volatile int boundPort = -1;

    /**
     * @param bindAddress interface address to listen on.
     * @param port        port to listen on; {@code 0} selects an ephemeral port.
     * @param handler     invoked once per accepted connection on a worker thread.
     */
    public TcpTransportServer(String bindAddress, int port, Consumer<Connection> handler) {
        this.bindAddress = Objects.requireNonNull(bindAddress, "bindAddress");
        if (port < 0 || port > 0xFFFF) {
            throw new IllegalArgumentException("port out of range: " + port);
        }
        this.port = port;
        this.handler = Objects.requireNonNull(handler, "handler");
    }

    @Override
    public void start() throws IOException {
        if (serverSocket != null) {
            throw new IllegalStateException("transport already started");
        }
        ServerSocket socket = new ServerSocket();
        socket.setReuseAddress(true);
        try {
            socket.bind(new InetSocketAddress(bindAddress, port), BACKLOG);
        } catch (IOException e) {
            socket.close();
            throw e;
        }
        serverSocket = socket;
        boundPort = socket.getLocalPort();

        Thread thread = new Thread(this::acceptLoop, "litmus-tcp-accept");
        thread.setDaemon(true);
        acceptThread = thread;
        thread.start();
        LOG.info("tcp transport listening on {}", describe());
    }

    /**
     * @return the actual port bound, resolved when {@link #start()} requested port 0.
     */
    public int boundPort() {
        return boundPort;
    }

    @Override
    public String describe() {
        return "tcp://" + bindAddress + ":" + boundPort;
    }

    @Override
    public void close() {
        ServerSocket socket = serverSocket;
        serverSocket = null;
        if (socket != null) {
            try {
                socket.close();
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
    }

    private void acceptLoop() {
        while (true) {
            ServerSocket socket = serverSocket;
            if (socket == null || socket.isClosed()) {
                return;
            }
            Socket client;
            try {
                client = socket.accept();
            } catch (IOException e) {
                if (socket.isClosed()) {
                    return;
                }
                LOG.warn("tcp accept failed: {}", e.toString());
                continue;
            }
            dispatch(client);
        }
    }

    private void dispatch(Socket client) {
        Connection connection;
        try {
            client.setTcpNoDelay(true);
            client.setKeepAlive(true);
            connection = new StreamConnection(
                    client.getInputStream(),
                    client.getOutputStream(),
                    client,
                    "tcp:" + client.getRemoteSocketAddress());
        } catch (IOException e) {
            LOG.warn("tcp connection setup failed: {}", e.toString());
            closeQuietly(client);
            return;
        }
        submit(connection);
    }

    private void submit(Connection connection) {
        try {
            workers.execute(() -> invoke(connection));
        } catch (RejectedExecutionException e) {
            LOG.warn("tcp connection rejected, transport is shutting down");
            connection.close();
        }
    }

    private void invoke(Connection connection) {
        try {
            handler.accept(connection);
        } catch (RuntimeException e) {
            LOG.warn("tcp connection handler failed: {}", e.toString());
            connection.close();
        }
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // Nothing to do.
        }
    }
}
