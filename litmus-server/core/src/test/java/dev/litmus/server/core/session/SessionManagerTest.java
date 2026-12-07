package dev.litmus.server.core.session;

import dev.litmus.server.core.LitmusServerConfig;
import dev.litmus.server.core.auth.AuthPolicy;
import dev.litmus.server.core.protocol.Frame;
import dev.litmus.server.core.protocol.MessageType;
import dev.litmus.server.core.shm.ShmSectionRing;
import dev.litmus.server.core.spi.BotManager;
import dev.litmus.server.core.spi.ChunkSectionKey;
import dev.litmus.server.core.spi.ServerAdapter;
import dev.litmus.server.protocol.v1.AuthRequest;
import dev.litmus.server.protocol.v1.AuthResponse;
import dev.litmus.server.protocol.v1.BlockDeltaBatch;
import dev.litmus.server.protocol.v1.BotActionFrame;
import dev.litmus.server.protocol.v1.BotDespawnRequest;
import dev.litmus.server.protocol.v1.BotDespawnResponse;
import dev.litmus.server.protocol.v1.BotEventBatch;
import dev.litmus.server.protocol.v1.BotListResponse;
import dev.litmus.server.protocol.v1.BotSpawnRequest;
import dev.litmus.server.protocol.v1.BotSpawnResponse;
import dev.litmus.server.protocol.v1.BotTickState;
import dev.litmus.server.protocol.v1.ChunkSectionData;
import dev.litmus.server.protocol.v1.EntitySnapshotBatch;
import dev.litmus.server.protocol.v1.ObservationProfile;
import dev.litmus.server.protocol.v1.PaletteSync;
import dev.litmus.server.protocol.v1.ShmSectionBatch;
import dev.litmus.server.protocol.v1.ShmSectionEntry;
import dev.litmus.server.protocol.v1.TickControlRequest;
import dev.litmus.server.protocol.v1.TickControlResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SessionManagerTest {
    @Test
    void enforcesAuthBeforeQueuingCommands() {
        SessionManager manager = newManager(new FakeBotManager());
        RecordingSink sink = new RecordingSink();
        ClientSession session = manager.openSession(sink);

        manager.onFrameReceived(session, Frame.request(
                MessageType.BOT_LIST, 1L, new byte[0]));

        assertFalse(session.isAuthenticated());
        assertFalse(sink.open);
        assertEquals(MessageType.ERROR, sink.sent.get(0).type());
    }

    @Test
    void authenticatesSpawnsAndCoalescesBackpressuredTickStates() throws Exception {
        FakeBotManager botManager = new FakeBotManager();
        SessionManager manager = newManager(botManager);
        RecordingSink sink = new RecordingSink();
        ClientSession session = manager.openSession(sink);

        AuthRequest authReq = AuthRequest.newBuilder()
                .setProtocolVersion(Frame.PROTOCOL_VERSION)
                .setToken("test-token")
                .setSupportsLz4(true)
                .setClientName("unit-test")
                .build();
        manager.onFrameReceived(session, Frame.request(MessageType.AUTH_REQ, 1L, authReq.toByteArray()));

        assertTrue(session.isAuthenticated());
        assertEquals(2, sink.sent.size());
        assertEquals(MessageType.AUTH_OK, sink.sent.get(0).type());
        assertEquals(MessageType.PALETTE_SYNC, sink.sent.get(1).type());

        sink.sent.clear();
        BotSpawnRequest spawnReq = BotSpawnRequest.newBuilder().setName("bot1").build();
        manager.onFrameReceived(session, Frame.request(MessageType.BOT_SPAWN, 2L, spawnReq.toByteArray()));
        // Must not run on I/O thread before tick start
        assertEquals(0, botManager.spawnCount.get());

        manager.onServerTickStart();
        assertEquals(1, botManager.spawnCount.get());
        assertEquals(MessageType.BOT_SPAWN, sink.sent.get(0).type());

        // Simulate backpressure: sink is not writable for ticks 10 and 11
        sink.sent.clear();
        sink.writable = false;
        manager.onServerTickEnd(10L);
        manager.onServerTickEnd(11L);
        // No BOT_TICK_STATE written while non-writable
        assertTrue(sink.sent.stream().noneMatch(f -> f.type() == MessageType.BOT_TICK_STATE));

        // Become writable again -> only newest tick (11) is flushed
        sink.writable = true;
        session.onWritabilityChanged();
        List<Frame> tickFrames = sink.sent.stream()
                .filter(f -> f.type() == MessageType.BOT_TICK_STATE)
                .toList();
        assertEquals(1, tickFrames.size());
        assertEquals(11L, BotTickState.parseFrom(tickFrames.get(0).payload()).getServerTick());
    }

    @Test
    void streamsShmSectionBatchesSkipsEmptyBudgetAndEvictsOnUnload(@TempDir Path tempDir) throws Exception {
        Path shmPath = tempDir.resolve("session-ring.shm");
        try (ShmSectionRing ring = new ShmSectionRing(shmPath, 8, true)) {
            FakeBotManager botManager = new FakeBotManager();
            botManager.sections = List.of(
                    new ChunkSectionKey("minecraft:overworld", 0, 0, 0),   // empty
                    new ChunkSectionKey("minecraft:overworld", 0, 1, 0),   // non-empty
                    new ChunkSectionKey("minecraft:overworld", 0, 2, 0),   // empty
                    new ChunkSectionKey("minecraft:overworld", 0, 3, 0));  // non-empty

            LitmusServerConfig config = new LitmusServerConfig(
                    tempDir.resolve("litmus.sock"), "test-token", 5000L, 64, 2, 64, shmPath, 8);
            SessionManager manager = new SessionManager(
                    config, new AuthPolicy("test-token"), new FakeServerAdapter(), botManager, ring);

            RecordingSink sink = new RecordingSink();
            ClientSession session = manager.openSession(sink);
            AuthRequest authReq = AuthRequest.newBuilder()
                    .setProtocolVersion(Frame.PROTOCOL_VERSION)
                    .setToken("test-token")
                    .setSupportsShm(true)
                    .setClientName("shm-test")
                    .build();
            manager.onFrameReceived(session, Frame.request(MessageType.AUTH_REQ, 1L, authReq.toByteArray()));

            AuthResponse authOk = AuthResponse.parseFrom(sink.sent.get(0).payload());
            assertTrue(authOk.hasShmArena());
            assertEquals(8, authOk.getShmArena().getSlotCount());

            sink.sent.clear();
            manager.onFrameReceived(session, Frame.request(
                    MessageType.BOT_SPAWN, 2L, BotSpawnRequest.newBuilder().setName("bot1").build().toByteArray()));
            manager.onServerTickStart();

            sink.sent.clear();
            manager.onServerTickEnd(1L);

            List<Frame> batches = sink.sent.stream()
                    .filter(f -> f.type() == MessageType.SHM_SECTION_BATCH)
                    .toList();
            assertEquals(1, batches.size());
            ShmSectionBatch batch = ShmSectionBatch.parseFrom(batches.get(0).payload());
            // All 4 sections delivered in 1 tick because the 2 empty sections don't consume extraction budget
            assertEquals(4, batch.getSectionsCount());
            assertEquals(-1, batch.getSections(0).getSlotIndex());
            assertEquals(ShmSectionRing.FLAG_EMPTY, batch.getSections(0).getFlags());
            assertEquals(0, batch.getSections(1).getSlotIndex());
            assertEquals(2L, batch.getSections(1).getGeneration());

            // Next tick with no unload sends nothing
            sink.sent.clear();
            manager.onServerTickEnd(2L);
            assertTrue(sink.sent.stream().noneMatch(f -> f.type() == MessageType.SHM_SECTION_BATCH));

            // Unload chunk (0, 0) -> sends FLAG_UNMAPPED immediately and re-publishes on next tick
            sink.sent.clear();
            manager.onChunkUnloaded("minecraft:overworld", 0, 0);
            List<Frame> unmapFrames = sink.sent.stream()
                    .filter(f -> f.type() == MessageType.SHM_SECTION_BATCH)
                    .toList();
            assertEquals(1, unmapFrames.size());
            ShmSectionBatch unmapBatch = ShmSectionBatch.parseFrom(unmapFrames.get(0).payload());
            assertEquals(2, unmapBatch.getSectionsCount());
            assertEquals(ShmSectionRing.FLAG_UNMAPPED, unmapBatch.getSections(0).getFlags());

            sink.sent.clear();
            manager.onServerTickEnd(3L);
            List<Frame> reloaded = sink.sent.stream()
                    .filter(f -> f.type() == MessageType.SHM_SECTION_BATCH)
                    .toList();
            assertEquals(1, reloaded.size());
            assertEquals(4, ShmSectionBatch.parseFrom(reloaded.get(0).payload()).getSectionsCount());
        }
    }

    private static SessionManager newManager(BotManager botManager) {
        LitmusServerConfig config = new LitmusServerConfig(
                Path.of("/tmp/litmus-test.sock"),
                "test-token",
                5000L,
                64,
                2,
                64);
        return new SessionManager(config, new AuthPolicy("test-token"), new FakeServerAdapter(), botManager);
    }

    private static final class RecordingSink implements FrameSink {
        final List<Frame> sent = new ArrayList<>();
        boolean open = true;
        boolean writable = true;

        @Override
        public boolean isOpen() {
            return open;
        }

        @Override
        public boolean isWritable() {
            return writable;
        }

        @Override
        public void writeAndFlush(Frame frame, boolean allowCompression) {
            sent.add(frame);
        }

        @Override
        public void close() {
            open = false;
        }
    }

    private static final class FakeServerAdapter implements ServerAdapter {
        @Override public String serverVersion() { return "test"; }
        @Override public String mcVersion() { return "1.19.4"; }
        @Override public float targetTps() { return 20.0f; }
        @Override public long currentTick() { return 1L; }
        @Override public List<String> dimensionIds() { return List.of("minecraft:overworld"); }
        @Override public PaletteSync paletteSync() { return PaletteSync.newBuilder().setPaletteHash(123L).build(); }
        @Override public TickControlResponse controlTick(TickControlRequest request) {
            return TickControlResponse.getDefaultInstance();
        }
    }

    private static final class FakeBotManager implements BotManager {
        final AtomicInteger spawnCount = new AtomicInteger();
        List<ChunkSectionKey> sections = List.of(new ChunkSectionKey("minecraft:overworld", 0, 0, 0));

        @Override
        public BotSpawnResponse spawnBot(BotSpawnRequest request) {
            int id = spawnCount.incrementAndGet();
            return BotSpawnResponse.newBuilder().setBotId(id).setName(request.getName()).build();
        }

        @Override
        public BotDespawnResponse despawnBot(BotDespawnRequest request) {
            return BotDespawnResponse.newBuilder().setBotId(request.getBotId()).setRemoved(true).build();
        }

        @Override public BotListResponse listBots() { return BotListResponse.getDefaultInstance(); }
        @Override public boolean hasBot(int botId) { return botId <= spawnCount.get(); }
        @Override public void applyActionFrame(BotActionFrame action) {}

        @Override
        public BotTickState collectBotState(int botId, ObservationProfile profile, long serverTick, long lastInvHash) {
            return BotTickState.newBuilder().setBotId(botId).setServerTick(serverTick).build();
        }

        @Override
        public List<ChunkSectionKey> visibleChunkSections(int botId, int chunkRadius) {
            return sections;
        }

        @Override
        public ChunkSectionData extractChunkSection(ChunkSectionKey key, boolean includeLight, boolean maskOnly) {
            return ChunkSectionData.newBuilder().setDimension(key.dimension()).build();
        }

        @Override
        public ShmSectionEntry publishChunkSectionToShm(
                ShmSectionRing ring, int dimId, ChunkSectionKey key, boolean includeLight) {
            if (key.sectionY() % 2 == 0) {
                return ShmSectionEntry.newBuilder()
                        .setDimId(dimId)
                        .setChunkX(key.chunkX())
                        .setSectionY(key.sectionY())
                        .setChunkZ(key.chunkZ())
                        .setSlotIndex(-1)
                        .setFlags(ShmSectionRing.FLAG_EMPTY)
                        .build();
            }
            ShmSectionRing.PublishedSlot slot = ring.publishSection(
                    dimId, key.chunkX(), key.sectionY(), key.chunkZ(), 0, (short) 1,
                    new byte[ShmSectionRing.MASK_PLANE_BYTES],
                    new byte[ShmSectionRing.STATE_ID_PLANE_BYTES],
                    null, null);
            return ShmSectionEntry.newBuilder()
                    .setDimId(dimId)
                    .setChunkX(key.chunkX())
                    .setSectionY(key.sectionY())
                    .setChunkZ(key.chunkZ())
                    .setSlotIndex(slot.slotIndex())
                    .setDataOffset(slot.dataOffset())
                    .setDataSize(slot.dataSize())
                    .setGeneration(slot.generation())
                    .setFlags(slot.flags())
                    .build();
        }

        @Override public List<BlockDeltaBatch> drainBlockDeltas(long serverTick) { return List.of(); }
        @Override public List<EntitySnapshotBatch> collectEntitySnapshots(long t, Map<Integer, ObservationProfile> p) {
            return List.of();
        }
        @Override public List<BotEventBatch> drainEvents(long serverTick) { return List.of(); }
    }
}
