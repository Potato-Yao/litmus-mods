package dev.litmus.server.core.net;

import dev.litmus.server.core.protocol.ErrorCode;
import dev.litmus.server.core.protocol.GetFakePlayerBodyRequest;
import dev.litmus.server.core.protocol.GetFakePlayerBodyResponse;
import dev.litmus.server.core.protocol.ListFakePlayersResponse;
import dev.litmus.server.core.protocol.RemoveFakePlayerResponse;
import dev.litmus.server.core.protocol.SpawnFakePlayerRequest;
import dev.litmus.server.core.protocol.SpawnFakePlayerResponse;
import dev.litmus.server.core.spi.FakePlayerBody;
import dev.litmus.server.core.spi.FakePlayerException;
import dev.litmus.server.core.spi.FakePlayerInfo;
import dev.litmus.server.core.spi.FakePlayerService;
import dev.litmus.server.core.spi.FakePlayerSpawn;
import dev.litmus.server.core.spi.ServerAdapter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CommandDispatcherTest {
    private ExecutorService serverThread;
    private RecordingFakePlayerService service;
    private CommandDispatcher dispatcher;

    @BeforeEach
    void setUp() {
        serverThread = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "fake-server-thread");
            thread.setDaemon(true);
            return thread;
        });
        service = new RecordingFakePlayerService();
        dispatcher = new CommandDispatcher(new ExecutorServerAdapter(serverThread), service, Duration.ofSeconds(2));
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        serverThread.shutdownNow();
        assertTrue(serverThread.awaitTermination(2, TimeUnit.SECONDS));
    }

    @Test
    void spawnsOnTheServerThreadAndReturnsThePlayer() throws Exception {
        Frame reply = dispatcher.handle(MessageType.SPAWN_FAKE_PLAYER, spawnRequest("bot01"));

        assertEquals(MessageType.SPAWN_FAKE_PLAYER_RESULT, reply.type());
        SpawnFakePlayerResponse response = SpawnFakePlayerResponse.parseFrom(reply.payload());
        assertTrue(response.getOk());
        assertEquals("bot01", response.getPlayer().getName());
        assertEquals("minecraft:overworld", response.getPlayer().getDimension());
        assertEquals(10.0, response.getPlayer().getX());
        assertFalse(response.getPlayer().getUuid().isEmpty());
        assertEquals("fake-server-thread", service.lastSpawnThread);
    }

    @Test
    void rejectsInvalidNameWithoutTouchingTheServer() throws Exception {
        Frame reply = dispatcher.handle(MessageType.SPAWN_FAKE_PLAYER, spawnRequest("bad name"));

        SpawnFakePlayerResponse response = SpawnFakePlayerResponse.parseFrom(reply.payload());
        assertFalse(response.getOk());
        assertEquals(ErrorCode.ERROR_CODE_INVALID_NAME, response.getError());
        assertTrue(service.spawns.isEmpty());
        assertNull(service.lastSpawnThread);
    }

    @Test
    void mapsServiceRejectionsToErrorCodes() throws Exception {
        service.failWith = ErrorCode.ERROR_CODE_NAME_TAKEN;

        Frame reply = dispatcher.handle(MessageType.SPAWN_FAKE_PLAYER, spawnRequest("bot01"));

        SpawnFakePlayerResponse response = SpawnFakePlayerResponse.parseFrom(reply.payload());
        assertFalse(response.getOk());
        assertEquals(ErrorCode.ERROR_CODE_NAME_TAKEN, response.getError());
    }

    @Test
    void reportsATimeoutWhenTheServerThreadNeverRuns() throws Exception {
        ServerAdapter stuck = new ServerAdapter() {
            @Override
            public long currentTick() {
                return 0L;
            }

            @Override
            public void executeOnServerThread(Runnable task) {
                // Simulates a stalled server thread.
            }
        };
        CommandDispatcher blocked = new CommandDispatcher(stuck, service, Duration.ofMillis(50));

        Frame reply = blocked.handle(MessageType.SPAWN_FAKE_PLAYER, spawnRequest("bot01"));

        SpawnFakePlayerResponse response = SpawnFakePlayerResponse.parseFrom(reply.payload());
        assertFalse(response.getOk());
        assertEquals(ErrorCode.ERROR_CODE_TIMEOUT, response.getError());
    }

    @Test
    void removesASpawnedFakePlayer() throws Exception {
        dispatcher.handle(MessageType.SPAWN_FAKE_PLAYER, spawnRequest("bot01"));

        Frame reply = dispatcher.handle(MessageType.REMOVE_FAKE_PLAYER,
                dev.litmus.server.core.protocol.RemoveFakePlayerRequest.newBuilder()
                        .setName("bot01").build().toByteArray());

        RemoveFakePlayerResponse response = RemoveFakePlayerResponse.parseFrom(reply.payload());
        assertTrue(response.getOk());
        assertTrue(service.players.isEmpty());
    }

    @Test
    void reportsMissingFakePlayerOnRemoval() throws Exception {
        Frame reply = dispatcher.handle(MessageType.REMOVE_FAKE_PLAYER,
                dev.litmus.server.core.protocol.RemoveFakePlayerRequest.newBuilder()
                        .setName("ghost").build().toByteArray());

        RemoveFakePlayerResponse response = RemoveFakePlayerResponse.parseFrom(reply.payload());
        assertFalse(response.getOk());
        assertEquals(ErrorCode.ERROR_CODE_PLAYER_NOT_FOUND, response.getError());
    }

    @Test
    void listsEveryFakePlayer() throws Exception {
        dispatcher.handle(MessageType.SPAWN_FAKE_PLAYER, spawnRequest("bot01"));
        dispatcher.handle(MessageType.SPAWN_FAKE_PLAYER, spawnRequest("bot02"));

        Frame reply = dispatcher.handle(MessageType.LIST_FAKE_PLAYERS, new byte[0]);

        ListFakePlayersResponse response = ListFakePlayersResponse.parseFrom(reply.payload());
        assertEquals(ErrorCode.ERROR_CODE_UNSPECIFIED, response.getError());
        assertEquals(2, response.getPlayersCount());
        assertTrue(response.getPlayersList().stream().anyMatch(player -> player.getName().equals("bot02")));
    }

    @Test
    void reportsInvalidRequestForUndecodablePayload() throws Exception {
        // Field 1 declared as a 1-byte string holding an invalid UTF-8 sequence.
        byte[] malformed = {0x0A, 0x01, (byte) 0xFF};

        Frame reply = dispatcher.handle(MessageType.SPAWN_FAKE_PLAYER, malformed);

        SpawnFakePlayerResponse response = SpawnFakePlayerResponse.parseFrom(reply.payload());
        assertFalse(response.getOk());
        assertEquals(ErrorCode.ERROR_CODE_INVALID_REQUEST, response.getError());
    }

    @Test
    void readsBodyOnTheServerThread() throws Exception {
        dispatcher.handle(MessageType.SPAWN_FAKE_PLAYER, spawnRequest("bot01"));

        Frame reply = dispatcher.handle(MessageType.GET_FAKE_PLAYER_BODY, bodyRequest("bot01"));

        GetFakePlayerBodyResponse response = GetFakePlayerBodyResponse.parseFrom(reply.payload());
        assertTrue(response.getOk());
        assertEquals("bot01", response.getBody().getName());
        assertEquals("minecraft:overworld", response.getBody().getDimension());
        assertEquals(90.0, response.getBody().getYaw());
        assertEquals("survival", response.getBody().getGameMode());
        assertFalse(response.getBody().getFlying());
        assertEquals(20.0f, response.getBody().getHealth());
        assertEquals(20, response.getBody().getFoodLevel());
        assertEquals(300, response.getBody().getAir());
        assertEquals("fake-server-thread", service.lastBodyThread);
    }

    @Test
    void reportsMissingBody() throws Exception {
        Frame reply = dispatcher.handle(MessageType.GET_FAKE_PLAYER_BODY, bodyRequest("ghost"));

        GetFakePlayerBodyResponse response = GetFakePlayerBodyResponse.parseFrom(reply.payload());
        assertFalse(response.getOk());
        assertEquals(ErrorCode.ERROR_CODE_PLAYER_NOT_FOUND, response.getError());
    }

    @Test
    void rejectsInvalidNameForBodyQuery() throws Exception {
        Frame reply = dispatcher.handle(MessageType.GET_FAKE_PLAYER_BODY, bodyRequest("bad name"));

        GetFakePlayerBodyResponse response = GetFakePlayerBodyResponse.parseFrom(reply.payload());
        assertFalse(response.getOk());
        assertEquals(ErrorCode.ERROR_CODE_INVALID_NAME, response.getError());
        assertNull(service.lastBodyThread);
    }

    @Test
    void ignoresUnknownFrameTypes() {
        assertNull(dispatcher.handle(0x7F, new byte[0]));
    }

    private static byte[] bodyRequest(String name) {
        return GetFakePlayerBodyRequest.newBuilder().setName(name).build().toByteArray();
    }

    private static byte[] spawnRequest(String name) {
        return SpawnFakePlayerRequest.newBuilder()
                .setName(name)
                .setX(10)
                .setY(70)
                .setZ(-5)
                .setYaw(90)
                .setPitch(15)
                .build()
                .toByteArray();
    }

    private record ExecutorServerAdapter(ExecutorService executor) implements ServerAdapter {
        @Override
        public long currentTick() {
            return 0L;
        }

        @Override
        public void executeOnServerThread(Runnable task) {
            executor.execute(task);
        }
    }

    private static final class RecordingFakePlayerService implements FakePlayerService {
        private final List<FakePlayerSpawn> spawns = new CopyOnWriteArrayList<>();
        private final Map<String, FakePlayerInfo> players = new ConcurrentHashMap<>();
        private volatile ErrorCode failWith;
        private volatile String lastSpawnThread;
        private volatile String lastBodyThread;

        @Override
        public FakePlayerInfo spawn(FakePlayerSpawn request) throws FakePlayerException {
            lastSpawnThread = Thread.currentThread().getName();
            if (failWith != null) {
                throw new FakePlayerException(failWith, "rejected by test");
            }
            FakePlayerInfo info = new FakePlayerInfo(
                    request.name(),
                    UUID.nameUUIDFromBytes(request.name().getBytes()).toString(),
                    request.dimension(),
                    request.x(),
                    request.y(),
                    request.z());
            players.put(info.name(), info);
            spawns.add(request);
            return info;
        }

        @Override
        public FakePlayerBody body(String name) throws FakePlayerException {
            lastBodyThread = Thread.currentThread().getName();
            FakePlayerInfo info = players.get(name);
            if (info == null) {
                throw new FakePlayerException(ErrorCode.ERROR_CODE_PLAYER_NOT_FOUND, "no such fake player");
            }
            return new FakePlayerBody(info.name(), info.uuid(), info.dimension(),
                    info.x(), info.y(), info.z(), 90.0, 0.0,
                    "survival", false, 20.0f, 20, 300);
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
