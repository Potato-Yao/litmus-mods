package dev.litmus.server.core.net;

import com.google.protobuf.InvalidProtocolBufferException;
import dev.litmus.server.core.auth.AuthPolicy;
import dev.litmus.server.core.protocol.ClientHello;
import dev.litmus.server.core.protocol.ErrorCode;
import dev.litmus.server.core.protocol.ServerHello;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Serves one IPC connection: authenticate, then dispatch command frames.
 *
 * <p>The first frame must be {@link MessageType#CLIENT_HELLO}; a client that sends
 * anything else, or fails to authenticate, is disconnected before any command runs.
 * {@link #run()} blocks until the peer disconnects, the connection is closed, or the
 * protocol is violated, so it is meant to be executed on a dedicated thread.</p>
 */
public final class ClientSession implements Runnable {
    private static final Logger LOG = LoggerFactory.getLogger(ClientSession.class);

    private final Connection connection;
    private final AuthPolicy authPolicy;
    private final CommandHandler handler;
    private final FrameCodec codec;
    private final Duration handshakeTimeout;
    private final ScheduledExecutorService deadlines;
    private final Consumer<ClientSession> onClose;

    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile boolean authenticated;

    /**
     * @param deadlines supplies the handshake deadline; shared across sessions.
     * @param onClose   invoked exactly once when the session terminates.
     */
    public ClientSession(Connection connection,
                         AuthPolicy authPolicy,
                         CommandHandler handler,
                         FrameCodec codec,
                         Duration handshakeTimeout,
                         ScheduledExecutorService deadlines,
                         Consumer<ClientSession> onClose) {
        this.connection = Objects.requireNonNull(connection, "connection");
        this.authPolicy = Objects.requireNonNull(authPolicy, "authPolicy");
        this.handler = Objects.requireNonNull(handler, "handler");
        this.codec = Objects.requireNonNull(codec, "codec");
        this.handshakeTimeout = Objects.requireNonNull(handshakeTimeout, "handshakeTimeout");
        this.deadlines = Objects.requireNonNull(deadlines, "deadlines");
        this.onClose = Objects.requireNonNull(onClose, "onClose");
        if (handshakeTimeout.isNegative() || handshakeTimeout.isZero()) {
            throw new IllegalArgumentException("handshakeTimeout must be positive: " + handshakeTimeout);
        }
    }

    @Override
    public void run() {
        String peer = connection.describe();
        Connection socket = connection;
        try (socket) {
            DataInputStream in = new DataInputStream(new BufferedInputStream(socket.in()));
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(socket.out()));
            ScheduledFuture<?> deadline = deadlines.schedule(
                    this::abortUnauthenticated, handshakeTimeout.toMillis(), TimeUnit.MILLISECONDS);
            try {
                if (!handshake(in, out, peer)) {
                    return;
                }
                deadline.cancel(false);
                serve(in, out, peer);
            } finally {
                deadline.cancel(false);
            }
        } catch (ProtocolException e) {
            LOG.warn("closed {} after a protocol violation: {}", peer, e.getMessage());
        } catch (IOException e) {
            if (closed.get()) {
                LOG.debug("closed {}: {}", peer, e.toString());
            } else {
                LOG.warn("connection {} failed: {}", peer, e.toString());
            }
        } catch (RuntimeException e) {
            LOG.error("session {} failed unexpectedly", peer, e);
        } finally {
            onClose.accept(this);
        }
    }

    /**
     * Close the connection, unblocking the reader if it is waiting.
     */
    public void close() {
        if (closed.compareAndSet(false, true)) {
            connection.close();
        }
    }

    private boolean handshake(DataInputStream in, DataOutputStream out, String peer) throws IOException {
        Frame first = codec.readOrNull(in);
        if (first == null) {
            LOG.debug("{} closed before the handshake", peer);
            return false;
        }
        if (first.type() != MessageType.CLIENT_HELLO) {
            LOG.warn("{} sent {} before the handshake, disconnecting", peer, MessageType.describe(first.type()));
            return false;
        }

        ClientHello hello;
        try {
            hello = ClientHello.parseFrom(first.payload());
        } catch (InvalidProtocolBufferException e) {
            LOG.warn("{} sent an undecodable ClientHello, disconnecting", peer);
            return false;
        }

        if (!authPolicy.verify(hello.getAuthToken())) {
            LOG.warn("{} failed authentication", peer);
            sendHello(out, false, ErrorCode.ERROR_CODE_UNAUTHORIZED, "invalid auth token");
            return false;
        }

        authenticated = true;
        sendHello(out, true, ErrorCode.ERROR_CODE_UNSPECIFIED, "");
        LOG.info("{} authenticated", peer);
        return true;
    }

    private void serve(DataInputStream in, DataOutputStream out, String peer) throws IOException {
        while (!closed.get()) {
            Frame frame = codec.readOrNull(in);
            if (frame == null) {
                LOG.debug("{} disconnected", peer);
                return;
            }
            if (frame.type() == MessageType.CLIENT_HELLO) {
                LOG.warn("{} sent a duplicate handshake, disconnecting", peer);
                return;
            }
            Frame reply = handler.handle(frame.type(), frame.payload());
            if (reply != null) {
                codec.write(out, reply);
            }
        }
    }

    private void sendHello(DataOutputStream out, boolean ok, ErrorCode error, String message) throws IOException {
        ServerHello hello = ServerHello.newBuilder()
                .setOk(ok)
                .setProtocolVersion(FrameCodec.VERSION)
                .setError(error)
                .setMessage(message)
                .build();
        codec.write(out, Frame.of(MessageType.SERVER_HELLO, hello.toByteArray()));
    }

    private void abortUnauthenticated() {
        if (authenticated || closed.get()) {
            return;
        }
        LOG.warn("{} did not complete the handshake within {} ms, disconnecting",
                connection.describe(), handshakeTimeout.toMillis());
        close();
    }
}
