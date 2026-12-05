package dev.litmus.server.core;

import dev.litmus.server.core.auth.AuthPolicy;
import dev.litmus.server.core.net.Frame;
import dev.litmus.server.core.net.FrameCodec;
import dev.litmus.server.core.net.MessageType;
import dev.litmus.server.core.protocol.ClientHello;
import dev.litmus.server.core.protocol.ErrorCode;
import dev.litmus.server.core.protocol.GetFakePlayerBodyRequest;
import dev.litmus.server.core.protocol.GetFakePlayerBodyResponse;
import dev.litmus.server.core.protocol.GetFakePlayerInventoryRequest;
import dev.litmus.server.core.protocol.GetFakePlayerInventoryResponse;
import dev.litmus.server.core.protocol.ListFakePlayersResponse;
import dev.litmus.server.core.protocol.RemoveFakePlayerRequest;
import dev.litmus.server.core.protocol.RemoveFakePlayerResponse;
import dev.litmus.server.core.protocol.ServerHello;
import dev.litmus.server.core.protocol.SpawnFakePlayerRequest;
import dev.litmus.server.core.protocol.SpawnFakePlayerResponse;
import dev.litmus.server.core.spi.FakePlayerBody;
import dev.litmus.server.core.spi.FakePlayerEquipment;
import dev.litmus.server.core.spi.FakePlayerException;
import dev.litmus.server.core.spi.FakePlayerInfo;
import dev.litmus.server.core.spi.FakePlayerInventory;
import dev.litmus.server.core.spi.FakePlayerItem;
import dev.litmus.server.core.spi.FakePlayerService;
import dev.litmus.server.core.spi.FakePlayerSpawn;
import dev.litmus.server.core.spi.ServerAdapter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.Socket;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end coverage of the real transports and sessions, with a fake platform adapter
 * standing in for Carpet.
 */
class LitmusCoreTest {
    private static final String TOKEN = "test-secret";
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    @TempDir
    Path directory;

    @Test
    void servesSpawnListAndRemoveOverTcp() throws Exception {
        InMemoryFakePlayerService service = new InMemoryFakePlayerService();
        LitmusCore core = newCore(service);
        Path socketPath = directory.resolve("litmus.sock");
        core.start(config(socketPath, freePort()));
        try {
            assertTrue(core.isRunning());
            assertEquals(2, core.endpoints().size());

            try (Socket socket = new Socket("127.0.0.1", tcpPort(core))) {
                Talk talk = new Talk(socket);
                talk.handshake(TOKEN);

                SpawnFakePlayerResponse spawned = SpawnFakePlayerResponse.parseFrom(
                        talk.request(MessageType.SPAWN_FAKE_PLAYER, spawnRequest("bot01")).payload());
                assertTrue(spawned.getOk());
                assertEquals("bot01", spawned.getPlayer().getName());
                assertEquals("minecraft:overworld", spawned.getPlayer().getDimension());

                ListFakePlayersResponse listed = ListFakePlayersResponse.parseFrom(
                        talk.request(MessageType.LIST_FAKE_PLAYERS, new byte[0]).payload());
                assertEquals(1, listed.getPlayersCount());

                GetFakePlayerBodyResponse body = GetFakePlayerBodyResponse.parseFrom(
                        talk.request(MessageType.GET_FAKE_PLAYER_BODY, bodyRequest("bot01")).payload());
                assertTrue(body.getOk());
                assertEquals("bot01", body.getBody().getName());
                assertEquals(20, body.getBody().getFoodLevel());
                assertEquals(300, body.getBody().getAir());

                GetFakePlayerInventoryResponse inventory = GetFakePlayerInventoryResponse.parseFrom(
                        talk.request(MessageType.GET_FAKE_PLAYER_INVENTORY, inventoryRequest("bot01")).payload());
                assertTrue(inventory.getOk());
                assertEquals(9, inventory.getInventory().getHotbarCount());
                assertTrue(inventory.getInventory().hasOffHand());

                RemoveFakePlayerResponse removed = RemoveFakePlayerResponse.parseFrom(
                        talk.request(MessageType.REMOVE_FAKE_PLAYER, removeRequest("bot01")).payload());
                assertTrue(removed.getOk());
            }

            assertTrue(service.players.isEmpty());
        } finally {
            core.stop();
        }
        assertFalse(core.isRunning());
        assertTrue(core.endpoints().isEmpty());
        assertFalse(Files.exists(socketPath), "the socket file must be removed on stop");
    }

    @Test
    void servesSpawnOverUnixDomainSocket() throws Exception {
        InMemoryFakePlayerService service = new InMemoryFakePlayerService();
        LitmusCore core = newCore(service);
        Path socketPath = directory.resolve("litmus.sock");
        core.start(LitmusServerConfig.unixSocket(socketPath));
        try {
            try (SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
                channel.connect(UnixDomainSocketAddress.of(socketPath));
                Talk talk = new Talk(
                        new DataInputStream(Channels.newInputStream(channel)),
                        new DataOutputStream(Channels.newOutputStream(channel)));
                talk.handshake(TOKEN);

                SpawnFakePlayerResponse spawned = SpawnFakePlayerResponse.parseFrom(
                        talk.request(MessageType.SPAWN_FAKE_PLAYER, spawnRequest("bot02")).payload());
                assertTrue(spawned.getOk());
                assertEquals("bot02", spawned.getPlayer().getName());
            }
            assertEquals(1, service.players.size());
        } finally {
            core.stop();
        }
    }

    @Test
    void rejectsWrongTokenAndClosesTheConnection() throws Exception {
        LitmusCore core = newCore(new InMemoryFakePlayerService());
        core.start(LitmusServerConfig.unixSocket(directory.resolve("litmus.sock")));
        try {
            try (SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
                channel.connect(UnixDomainSocketAddress.of(directory.resolve("litmus.sock")));
                FrameCodec codec = new FrameCodec();
                DataOutputStream out = new DataOutputStream(Channels.newOutputStream(channel));
                DataInputStream in = new DataInputStream(Channels.newInputStream(channel));

                codec.write(out, Frame.of(MessageType.CLIENT_HELLO,
                        ClientHello.newBuilder().setAuthToken("wrong").build().toByteArray()));

                ServerHello hello = ServerHello.parseFrom(codec.readOrNull(in).payload());
                assertFalse(hello.getOk());
                assertEquals(ErrorCode.ERROR_CODE_UNAUTHORIZED, hello.getError());
                assertNull(codec.readOrNull(in), "the server must close the connection");
            }
        } finally {
            core.stop();
        }
    }

    @Test
    void refusesToStartTwice() {
        LitmusCore core = newCore(new InMemoryFakePlayerService());
        core.start(LitmusServerConfig.unixSocket(directory.resolve("litmus.sock")));
        try {
            assertThrows(IllegalStateException.class,
                    () -> core.start(LitmusServerConfig.unixSocket(directory.resolve("other.sock"))));
        } finally {
            core.stop();
        }
    }

    @Test
    void stopIsIdempotent() {
        LitmusCore core = newCore(new InMemoryFakePlayerService());
        core.start(LitmusServerConfig.unixSocket(directory.resolve("litmus.sock")));

        core.stop();
        core.stop();

        assertFalse(core.isRunning());
    }

    private LitmusCore newCore(FakePlayerService service) {
        return new LitmusCore(new InlineServerAdapter(), new AuthPolicy(TOKEN), service);
    }

    private static LitmusServerConfig config(Path socketPath, int tcpPort) {
        return new LitmusServerConfig(socketPath, "127.0.0.1", tcpPort,
                TIMEOUT, TIMEOUT, FrameCodec.DEFAULT_MAX_PAYLOAD);
    }

    private static int freePort() throws Exception {
        try (java.net.ServerSocket probe = new java.net.ServerSocket(0)) {
            return probe.getLocalPort();
        }
    }

    private static int tcpPort(LitmusCore core) {
        return core.endpoints().stream()
                .filter(endpoint -> endpoint.startsWith("tcp://"))
                .map(endpoint -> Integer.parseInt(endpoint.substring(endpoint.lastIndexOf(':') + 1)))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no tcp endpoint in " + core.endpoints()));
    }

    private static byte[] spawnRequest(String name) {
        return SpawnFakePlayerRequest.newBuilder()
                .setName(name)
                .setX(0)
                .setY(64)
                .setZ(0)
                .build()
                .toByteArray();
    }

    private static byte[] inventoryRequest(String name) {
        return GetFakePlayerInventoryRequest.newBuilder().setName(name).build().toByteArray();
    }

    private static byte[] bodyRequest(String name) {
        return GetFakePlayerBodyRequest.newBuilder().setName(name).build().toByteArray();
    }

    private static byte[] removeRequest(String name) {
        return RemoveFakePlayerRequest.newBuilder().setName(name).build().toByteArray();
    }

    private static final class Talk {
        private final FrameCodec codec = new FrameCodec();
        private final DataInputStream in;
        private final DataOutputStream out;

        private Talk(Socket socket) throws Exception {
            this(new DataInputStream(socket.getInputStream()), new DataOutputStream(socket.getOutputStream()));
        }

        private Talk(DataInputStream in, DataOutputStream out) {
            this.in = in;
            this.out = out;
        }

        private void handshake(String token) throws Exception {
            write(Frame.of(MessageType.CLIENT_HELLO, clientHello(token)));
            ServerHello hello = ServerHello.parseFrom(read().payload());
            assertTrue(hello.getOk(), "handshake rejected: " + hello.getError());
        }

        private Frame request(int type, byte[] payload) throws Exception {
            write(Frame.of(type, payload));
            return read();
        }

        private void write(Frame frame) throws Exception {
            codec.write(out, frame);
        }

        private Frame read() throws Exception {
            Frame frame = codec.readOrNull(in);
            assertTrue(frame != null, "connection closed before a reply arrived");
            return frame;
        }

        private byte[] clientHello(String token) {
            return Frame.of(MessageType.CLIENT_HELLO,
                    ClientHello.newBuilder().setAuthToken(token).build().toByteArray()).payload();
        }
    }

    private record InlineServerAdapter() implements ServerAdapter {
        @Override
        public long currentTick() {
            return 0L;
        }

        @Override
        public void executeOnServerThread(Runnable task) {
            task.run();
        }
    }

    private static final class InMemoryFakePlayerService implements FakePlayerService {
        private final Map<String, FakePlayerInfo> players = new ConcurrentHashMap<>();

        @Override
        public FakePlayerInfo spawn(FakePlayerSpawn request) throws FakePlayerException {
            if (players.containsKey(request.name())) {
                throw new FakePlayerException(ErrorCode.ERROR_CODE_NAME_TAKEN, "name taken");
            }
            FakePlayerInfo info = new FakePlayerInfo(request.name(), UUID.randomUUID().toString(),
                    request.dimension(), request.x(), request.y(), request.z());
            players.put(info.name(), info);
            return info;
        }

        @Override
        public FakePlayerBody body(String name) throws FakePlayerException {
            FakePlayerInfo info = players.get(name);
            if (info == null) {
                throw new FakePlayerException(ErrorCode.ERROR_CODE_PLAYER_NOT_FOUND, "no such fake player");
            }
            return new FakePlayerBody(info.name(), info.uuid(), info.dimension(),
                    info.x(), info.y(), info.z(), 90.0, 0.0,
                    "survival", false, 20.0f, 20, 300);
        }

        @Override
        public FakePlayerInventory inventory(String name) throws FakePlayerException {
            require(name);
            List<FakePlayerItem> hotbar = new ArrayList<>(FakePlayerInventory.HOTBAR_SIZE);
            for (int slot = 0; slot < FakePlayerInventory.HOTBAR_SIZE; slot++) {
                hotbar.add(FakePlayerItem.EMPTY);
            }
            return new FakePlayerInventory(FakePlayerItem.EMPTY, hotbar, List.of());
        }

        @Override
        public FakePlayerEquipment equipment(String name) throws FakePlayerException {
            require(name);
            return new FakePlayerEquipment(FakePlayerItem.EMPTY, FakePlayerItem.EMPTY,
                    FakePlayerItem.EMPTY, FakePlayerItem.EMPTY);
        }

        private void require(String name) throws FakePlayerException {
            if (!players.containsKey(name)) {
                throw new FakePlayerException(ErrorCode.ERROR_CODE_PLAYER_NOT_FOUND, "no such fake player");
            }
        }

        @Override
        public void remove(String name) throws FakePlayerException {
            if (players.remove(name) == null) {
                throw new FakePlayerException(ErrorCode.ERROR_CODE_PLAYER_NOT_FOUND, "no such fake player");
            }
        }

        @Override
        public List<FakePlayerInfo> list() {
            return List.copyOf(players.values());
        }
    }
}
