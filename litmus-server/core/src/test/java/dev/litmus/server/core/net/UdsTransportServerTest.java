package dev.litmus.server.core.net;

import dev.litmus.server.core.LitmusServerConfig;
import dev.litmus.server.core.auth.AuthPolicy;
import dev.litmus.server.core.protocol.Frame;
import dev.litmus.server.core.protocol.FrameCodec;
import dev.litmus.server.core.protocol.MessageType;
import dev.litmus.server.core.session.SessionManager;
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
import dev.litmus.server.protocol.v1.TickControlRequest;
import dev.litmus.server.protocol.v1.TickControlResponse;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UdsTransportServerTest {
    @TempDir
    Path tempDir;

    @Test
    void udsHandshakeAndShutdownRoundtrip() throws Exception {
        Path sockPath = tempDir.resolve("litmus-test.sock");
        LitmusServerConfig config = new LitmusServerConfig(
                sockPath, "uds-secret", 5000L, 64, 4, 64);

        SessionManager manager = new SessionManager(
                config,
                new AuthPolicy("uds-secret"),
                new StubServerAdapter(),
                new StubBotManager());

        try (UdsTransportServer server = new UdsTransportServer(config, manager)) {
            server.start();
            assertTrue(Files.exists(sockPath));

            try (SocketChannel client = SocketChannel.open(StandardProtocolFamily.UNIX)) {
                client.connect(UnixDomainSocketAddress.of(sockPath));

                AuthRequest req = AuthRequest.newBuilder()
                        .setProtocolVersion(Frame.PROTOCOL_VERSION)
                        .setToken("uds-secret")
                        .setSupportsLz4(true)
                        .setClientName("uds-client")
                        .build();
                byte[] wire = FrameCodec.encodeToBytes(
                        Frame.request(MessageType.AUTH_REQ, 10L, req.toByteArray()),
                        false);
                client.write(ByteBuffer.wrap(wire));

                ByteBuf rx = Unpooled.buffer(4096);
                try {
                    Frame authOk = readNextFrame(client, rx);
                    assertNotNull(authOk);
                    assertEquals(MessageType.AUTH_OK, authOk.type());
                    assertEquals(10L, authOk.seqId());
                    AuthResponse resp = AuthResponse.parseFrom(authOk.payload());
                    assertEquals("1.19.4", resp.getMcVersion());

                    Frame palette = readNextFrame(client, rx);
                    assertNotNull(palette);
                    assertEquals(MessageType.PALETTE_SYNC, palette.type());
                } finally {
                    rx.release();
                }
            }
        }
        assertFalse(Files.exists(sockPath));
    }

    private static Frame readNextFrame(SocketChannel client, ByteBuf rx) throws Exception {
        ByteBuffer tmp = ByteBuffer.allocate(2048);
        long deadline = System.currentTimeMillis() + 3000L;
        while (System.currentTimeMillis() < deadline) {
            Frame decoded = FrameCodec.decode(rx);
            if (decoded != null) {
                return decoded;
            }
            tmp.clear();
            int n = client.read(tmp);
            if (n < 0) {
                return null;
            }
            if (n > 0) {
                tmp.flip();
                rx.writeBytes(tmp);
            }
        }
        return null;
    }

    private static final class StubServerAdapter implements ServerAdapter {
        @Override public String serverVersion() { return "litmus-server/test"; }
        @Override public String mcVersion() { return "1.19.4"; }
        @Override public float targetTps() { return 20.0f; }
        @Override public long currentTick() { return 0L; }
        @Override public List<String> dimensionIds() { return List.of("minecraft:overworld"); }
        @Override public PaletteSync paletteSync() { return PaletteSync.newBuilder().setPaletteHash(7L).build(); }
        @Override public TickControlResponse controlTick(TickControlRequest request) {
            return TickControlResponse.getDefaultInstance();
        }
    }

    private static final class StubBotManager implements BotManager {
        @Override public BotSpawnResponse spawnBot(BotSpawnRequest r) { return BotSpawnResponse.getDefaultInstance(); }
        @Override public BotDespawnResponse despawnBot(BotDespawnRequest r) { return BotDespawnResponse.getDefaultInstance(); }
        @Override public BotListResponse listBots() { return BotListResponse.getDefaultInstance(); }
        @Override public boolean hasBot(int botId) { return false; }
        @Override public void applyActionFrame(BotActionFrame action) {}
        @Override public BotTickState collectBotState(int id, ObservationProfile p, long t, long h) { return null; }
        @Override public List<ChunkSectionKey> visibleChunkSections(int id, int r) { return List.of(); }
        @Override public ChunkSectionData extractChunkSection(ChunkSectionKey k, boolean l, boolean m) { return null; }
        @Override public List<BlockDeltaBatch> drainBlockDeltas(long t) { return List.of(); }
        @Override public List<EntitySnapshotBatch> collectEntitySnapshots(long t, Map<Integer, ObservationProfile> p) {
            return List.of();
        }
        @Override public List<BotEventBatch> drainEvents(long t) { return List.of(); }
    }
}
