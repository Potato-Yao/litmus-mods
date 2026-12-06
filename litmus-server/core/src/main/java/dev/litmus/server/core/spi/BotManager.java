package dev.litmus.server.core.spi;

import dev.litmus.server.core.shm.ShmSectionRing;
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
import dev.litmus.server.protocol.v1.ShmSectionEntry;

import java.util.List;
import java.util.Map;

/**
 * Platform-agnostic fake-player lifecycle, control, and observation SPI.
 *
 * <p>All methods are invoked exclusively on the Minecraft server main thread.
 */
public interface BotManager {
    BotSpawnResponse spawnBot(BotSpawnRequest request);

    BotDespawnResponse despawnBot(BotDespawnRequest request);

    BotListResponse listBots();

    boolean hasBot(int botId);

    void applyActionFrame(BotActionFrame action);

    BotTickState collectBotState(
            int botId,
            ObservationProfile profile,
            long serverTick,
            long lastInventoryHash);

    /**
     * Returns chunk section keys within {@code chunkRadius} around {@code botId}'s current position.
     */
    List<ChunkSectionKey> visibleChunkSections(int botId, int chunkRadius);

    ChunkSectionData extractChunkSection(
            ChunkSectionKey key,
            boolean includeLight,
            boolean semanticMaskOnly);

    /**
     * Publishes a loaded chunk section into {@code ring} (or returns an {@code EMPTY} descriptor
     * without consuming a ring slot when the section contains only air). Returns {@code null} if
     * the chunk/section is not loaded.
     */
    default ShmSectionEntry publishChunkSectionToShm(
            ShmSectionRing ring,
            int dimId,
            ChunkSectionKey key,
            boolean includeLight) {
        return null;
    }

    List<BlockDeltaBatch> drainBlockDeltas(long serverTick);

    List<EntitySnapshotBatch> collectEntitySnapshots(
            long serverTick,
            Map<Integer, ObservationProfile> activeProfiles);

    List<BotEventBatch> drainEvents(long serverTick);
}
