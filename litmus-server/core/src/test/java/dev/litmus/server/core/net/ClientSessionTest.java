package dev.litmus.server.core.net;

import dev.litmus.server.core.auth.AuthPolicy;
import dev.litmus.server.core.protocol.ClientHello;
import dev.litmus.server.core.protocol.ErrorCode;
import dev.litmus.server.core.protocol.ServerHello;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClientSessionTest {
    private static final String TOKEN = "test-secret";

    private final AuthPolicy authPolicy = new AuthPolicy(TOKEN);
    private final FrameCodec codec = new FrameCodec();
    private ScheduledExecutorService deadlines;

    @BeforeEach
    void setUp() {
        deadlines = Executors.newSingleThreadScheduledExecutor();
    }

    @AfterEach
    void tearDown() {
        deadlines.shutdownNow();
    }

    @Test
    void dispatchesCommandsOnlyAfterHandshake() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        byte[] command = {1, 2, 3};

        List<Frame> responses = run(frames(
                        Frame.of(MessageType.CLIENT_HELLO, hello(TOKEN)),
                        Frame.of(MessageType.SPAWN_FAKE_PLAYER, command)),
                (type, payload) -> {
                    calls.incrementAndGet();
                    assertEquals(MessageType.SPAWN_FAKE_PLAYER, type);
                    return Frame.of(MessageType.SPAWN_FAKE_PLAYER_RESULT, payload);
                });

        assertEquals(1, calls.get());
        assertEquals(2, responses.size());
        assertEquals(MessageType.SERVER_HELLO, responses.get(0).type());
        assertTrue(ServerHello.parseFrom(responses.get(0).payload()).getOk());
        assertEquals(MessageType.SPAWN_FAKE_PLAYER_RESULT, responses.get(1).type());
        assertArrayEquals(command, responses.get(1).payload());
    }

    @Test
    void rejectsWrongTokenWithoutDispatching() throws Exception {
        AtomicInteger calls = new AtomicInteger();

        List<Frame> responses = run(frames(Frame.of(MessageType.CLIENT_HELLO, hello("wrong-token"))),
                (type, payload) -> {
                    calls.incrementAndGet();
                    return null;
                });

        assertEquals(0, calls.get());
        assertEquals(1, responses.size());
        ServerHello hello = ServerHello.parseFrom(responses.get(0).payload());
        assertFalse(hello.getOk());
        assertEquals(ErrorCode.ERROR_CODE_UNAUTHORIZED, hello.getError());
    }

    @Test
    void rejectsCommandBeforeHandshake() throws Exception {
        AtomicInteger calls = new AtomicInteger();

        List<Frame> responses = run(frames(Frame.of(MessageType.SPAWN_FAKE_PLAYER, new byte[]{9})),
                (type, payload) -> {
                    calls.incrementAndGet();
                    return null;
                });

        assertEquals(0, calls.get());
        assertTrue(responses.isEmpty(), "a client that skips the handshake must receive nothing");
    }

    @Test
    void rejectsDuplicateHandshake() throws Exception {
        AtomicInteger calls = new AtomicInteger();

        List<Frame> responses = run(frames(
                        Frame.of(MessageType.CLIENT_HELLO, hello(TOKEN)),
                        Frame.of(MessageType.CLIENT_HELLO, hello(TOKEN))),
                (type, payload) -> {
                    calls.incrementAndGet();
                    return null;
                });

        assertEquals(0, calls.get());
        assertEquals(1, responses.size(), "only the initial ServerHello is expected");
    }

    @Test
    void closesOnMalformedFrame() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        byte[] garbage = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9};

        List<Frame> responses = run(garbage, (type, payload) -> {
            calls.incrementAndGet();
            return null;
        });

        assertEquals(0, calls.get());
        assertTrue(responses.isEmpty());
    }

    @Test
    void abandonsSilentClientAfterHandshakeTimeout() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch closed = new CountDownLatch(1);
        Connection silent = new Connection() {
            private final InputStream in = new InputStream() {
                @Override
                public int read() throws IOException {
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    throw new IOException("connection closed");
                }
            };

            @Override
            public InputStream in() {
                return in;
            }

            @Override
            public OutputStream out() {
                return new ByteArrayOutputStream();
            }

            @Override
            public String describe() {
                return "test:silent";
            }

            @Override
            public void close() {
                release.countDown();
                closed.countDown();
            }
        };

        ClientSession session = new ClientSession(silent, authPolicy, (type, payload) -> null,
                codec, Duration.ofMillis(100), deadlines, finished -> {
        });
        Thread thread = new Thread(session, "test-silent-session");
        thread.setDaemon(true);
        thread.start();
        thread.join(3000);

        assertFalse(thread.isAlive(), "a silent peer must not hold the session thread");
        assertTrue(closed.await(1, TimeUnit.SECONDS), "the timed out connection must be closed");
    }

    @Test
    void sessionManagerTracksAndForgetsSessions() throws Exception {
        try (SessionManager manager = new SessionManager(authPolicy, (type, payload) -> null,
                codec, Duration.ofSeconds(2))) {
            manager.accept(new ScriptedConnection(frames(
                    Frame.of(MessageType.CLIENT_HELLO, hello(TOKEN)))));

            long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (manager.activeSessions() > 0 && System.nanoTime() < limit) {
                Thread.sleep(10);
            }
            assertEquals(0, manager.activeSessions());
        }
    }

    @Test
    void sessionManagerClosesConnectionsAfterShutdown() {
        SessionManager manager = new SessionManager(authPolicy, (type, payload) -> null,
                codec, Duration.ofSeconds(2));
        manager.close();

        ScriptedConnection late = new ScriptedConnection(new byte[0]);
        manager.accept(late);

        assertEquals(0, manager.activeSessions());
        assertEquals(0, late.closed.getCount(), "connections accepted after shutdown must be closed");
    }

    private List<Frame> run(byte[] inbound, CommandHandler handler) throws IOException {
        ScriptedConnection connection = new ScriptedConnection(inbound);
        new ClientSession(connection, authPolicy, handler, codec, Duration.ofSeconds(2),
                deadlines, session -> {
        }).run();
        return readAll(connection.out.toByteArray());
    }

    private static byte[] hello(String token) {
        return ClientHello.newBuilder().setAuthToken(token).build().toByteArray();
    }

    private static byte[] frames(Frame... frames) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        FrameCodec codec = new FrameCodec();
        for (Frame frame : frames) {
            codec.write(out, frame);
        }
        return bytes.toByteArray();
    }

    private static List<Frame> readAll(byte[] wire) throws IOException {
        List<Frame> frames = new ArrayList<>();
        FrameCodec codec = new FrameCodec();
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(wire));
        Frame frame;
        while ((frame = codec.readOrNull(in)) != null) {
            frames.add(frame);
        }
        return frames;
    }

    private static final class ScriptedConnection implements Connection {
        private final InputStream in;
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();
        private final CountDownLatch closed = new CountDownLatch(1);

        private ScriptedConnection(byte[] inbound) {
            this.in = new ByteArrayInputStream(inbound);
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
            return "test:scripted";
        }

        @Override
        public void close() {
            closed.countDown();
        }
    }
}
