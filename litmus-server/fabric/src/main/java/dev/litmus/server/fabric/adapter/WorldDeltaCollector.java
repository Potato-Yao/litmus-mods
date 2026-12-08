package dev.litmus.server.fabric.adapter;

import com.google.protobuf.ByteString;
import dev.litmus.server.core.shm.ShmSectionRing;
import dev.litmus.server.core.spi.ChunkSectionKey;
import dev.litmus.server.core.spi.SemanticFlags;
import dev.litmus.server.protocol.v1.BlockDelta;
import dev.litmus.server.protocol.v1.BlockDeltaBatch;
import dev.litmus.server.protocol.v1.ChunkSectionData;
import dev.litmus.server.protocol.v1.EntitySnapshotBatch;
import dev.litmus.server.protocol.v1.EntityState;
import dev.litmus.server.protocol.v1.ObservationProfile;
import dev.litmus.server.protocol.v1.PaletteEntry;
import dev.litmus.server.protocol.v1.PaletteSync;
import dev.litmus.server.protocol.v1.ShmSectionEntry;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.material.Material;
import net.minecraft.world.phys.AABB;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Extracts block palettes, chunk sections, real-time block deltas, and nearby entity snapshots.
 */
public final class WorldDeltaCollector {
    private static final int SECTION_BLOCKS = 4096;
    private static final int LIGHT_NIBBLE_BYTES = 2048;

    private final ConcurrentHashMap<String, ConcurrentLinkedQueue<BlockDelta>> pendingDeltas =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Set<Integer>> previousEntityIdsByDim =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, int[][]> spiralOffsetsByRadius =
            new ConcurrentHashMap<>();

    // Server-main-thread scratch buffers to avoid per-section allocations
    private final byte[] shmMasksScratch = new byte[ShmSectionRing.MASK_PLANE_BYTES];
    private final byte[] shmStateIdsScratch = new byte[ShmSectionRing.STATE_ID_PLANE_BYTES];
    private final byte[] udsFullScratch = new byte[SECTION_BLOCKS * 4];
    private final byte[] udsMaskScratch = new byte[SECTION_BLOCKS];

    private volatile PaletteSync cachedPalette;
    private volatile byte[] semanticMaskByStateId;

    private byte[] semanticMaskTable() {
        byte[] existing = semanticMaskByStateId;
        if (existing != null) {
            return existing;
        }
        int size = Block.BLOCK_STATE_REGISTRY.size();
        byte[] table = new byte[size];
        for (BlockState state : Block.BLOCK_STATE_REGISTRY) {
            int id = Block.getId(state);
            if (id >= 0 && id < size) {
                table[id] = (byte) computeSemanticMask(state);
            }
        }
        semanticMaskByStateId = table;
        return table;
    }

    private int semanticMaskForState(BlockState state, int stateId, byte[] table) {
        if (stateId >= 0 && stateId < table.length) {
            return table[stateId] & 0xFF;
        }
        return computeSemanticMask(state);
    }

    public PaletteSync paletteSync() {
        PaletteSync existing = cachedPalette;
        if (existing != null) {
            return existing;
        }
        byte[] table = new byte[Block.BLOCK_STATE_REGISTRY.size()];
        PaletteSync.Builder builder = PaletteSync.newBuilder();
        long hash = 0xcbf29ce484222325L;
        for (BlockState state : Block.BLOCK_STATE_REGISTRY) {
            int stateId = Block.getId(state);
            ResourceLocation key = BuiltInRegistries.BLOCK.getKey(state.getBlock());
            String name = key != null ? key.toString() : "minecraft:air";
            int mask = computeSemanticMask(state);
            if (stateId >= 0 && stateId < table.length) {
                table[stateId] = (byte) mask;
            }

            builder.addEntries(PaletteEntry.newBuilder()
                    .setStateId(stateId)
                    .setBlockName(name)
                    .setSemanticMask(mask)
                    .build());

            hash ^= stateId;
            hash *= 0x100000001b3L;
            hash ^= mask;
            hash *= 0x100000001b3L;
        }
        builder.setPaletteHash(hash);
        semanticMaskByStateId = table;
        cachedPalette = builder.build();
        return cachedPalette;
    }

    public static int computeSemanticMask(BlockState state) {
        if (state.isAir()) {
            return 0;
        }
        int mask = 0;
        Material mat = state.getMaterial();
        if (mat.isSolid() || mat.blocksMotion()) {
            mask |= SemanticFlags.SOLID;
        }
        if (mat.isLiquid() || !state.getFluidState().isEmpty()) {
            mask |= SemanticFlags.LIQUID;
        }
        if (state.is(BlockTags.CLIMBABLE)) {
            mask |= SemanticFlags.CLIMBABLE;
        }
        if (mat == Material.LAVA || mat == Material.FIRE || mat == Material.CACTUS) {
            mask |= SemanticFlags.HAZARDOUS;
        }
        if (state.getBlock().getDescriptionId().contains("chest")
                || state.getBlock().getDescriptionId().contains("door")
                || state.getBlock().getDescriptionId().contains("furnace")
                || state.getBlock().getDescriptionId().contains("crafting_table")
                || state.getBlock().getDescriptionId().contains("lever")
                || state.getBlock().getDescriptionId().contains("button")) {
            mask |= SemanticFlags.INTERACTABLE;
        }
        return mask;
    }

    public void recordBlockUpdate(ServerLevel level, BlockPos pos, BlockState newState) {
        String dim = level.dimension().location().toString();
        ConcurrentLinkedQueue<BlockDelta> queue =
                pendingDeltas.computeIfAbsent(dim, k -> new ConcurrentLinkedQueue<>());
        int stateId = Block.getId(newState);
        int mask = semanticMaskForState(newState, stateId, semanticMaskTable());
        queue.add(BlockDelta.newBuilder()
                .setX(pos.getX())
                .setY(pos.getY())
                .setZ(pos.getZ())
                .setStateId(stateId)
                .setSemanticMask(mask)
                .build());
    }

    public List<BlockDeltaBatch> drainBlockDeltas(long serverTick) {
        if (pendingDeltas.isEmpty()) {
            return List.of();
        }
        List<BlockDeltaBatch> batches = new ArrayList<>();
        for (Map.Entry<String, ConcurrentLinkedQueue<BlockDelta>> entry : pendingDeltas.entrySet()) {
            ConcurrentLinkedQueue<BlockDelta> queue = entry.getValue();
            if (queue.isEmpty()) {
                continue;
            }
            BlockDeltaBatch.Builder batch = BlockDeltaBatch.newBuilder()
                    .setServerTick(serverTick)
                    .setDimension(entry.getKey());
            BlockDelta delta;
            while ((delta = queue.poll()) != null) {
                batch.addDeltas(delta);
            }
            if (batch.getDeltasCount() > 0) {
                batches.add(batch.build());
            }
        }
        return batches;
    }

    private int[][] spiralOffsets(int chunkRadius) {
        return spiralOffsetsByRadius.computeIfAbsent(chunkRadius, r -> {
            int side = 2 * r + 1;
            int[][] offsets = new int[side * side][2];
            int idx = 0;
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    offsets[idx][0] = dx;
                    offsets[idx][1] = dz;
                    idx++;
                }
            }
            java.util.Arrays.sort(offsets, (a, b) -> {
                int da = a[0] * a[0] + a[1] * a[1];
                int db = b[0] * b[0] + b[1] * b[1];
                return Integer.compare(da, db);
            });
            return offsets;
        });
    }

    public List<ChunkSectionKey> visibleChunkSections(ServerPlayer player, int chunkRadius) {
        ServerLevel level = player.getLevel();
        String dim = level.dimension().location().toString();
        int centerChunkX = SectionPos.blockToSectionCoord(player.getBlockX());
        int centerChunkZ = SectionPos.blockToSectionCoord(player.getBlockZ());
        int minSectionY = level.getMinSection();
        int maxSectionY = level.getMaxSection();
        int botSectionY = Math.max(minSectionY, Math.min(maxSectionY - 1,
                SectionPos.blockToSectionCoord(player.getBlockY())));

        int sectionCount = maxSectionY - minSectionY;
        int[] orderedSectionY = new int[sectionCount];
        int sIdx = 0;
        orderedSectionY[sIdx++] = botSectionY;
        for (int offset = 1; sIdx < sectionCount; offset++) {
            int up = botSectionY + offset;
            if (up < maxSectionY) {
                orderedSectionY[sIdx++] = up;
            }
            int down = botSectionY - offset;
            if (down >= minSectionY) {
                orderedSectionY[sIdx++] = down;
            }
        }

        int[][] offsets = spiralOffsets(chunkRadius);
        List<ChunkSectionKey> keys = new ArrayList<>(offsets.length * sectionCount);
        for (int[] off : offsets) {
            int cx = centerChunkX + off[0];
            int cz = centerChunkZ + off[1];
            if (!level.hasChunk(cx, cz)) {
                continue;
            }
            for (int sy : orderedSectionY) {
                keys.add(new ChunkSectionKey(dim, cx, sy, cz));
            }
        }
        return keys;
    }

    public ShmSectionEntry publishChunkSectionToShm(
            ServerLevel level,
            ShmSectionRing ring,
            int dimId,
            ChunkSectionKey key,
            boolean includeLight) {
        if (!level.hasChunk(key.chunkX(), key.chunkZ())) {
            return null;
        }
        LevelChunk chunk = level.getChunk(key.chunkX(), key.chunkZ());
        int sectionIndex = level.getSectionIndexFromSectionY(key.sectionY());
        if (sectionIndex < 0 || sectionIndex >= chunk.getSections().length) {
            return null;
        }
        LevelChunkSection section = chunk.getSections()[sectionIndex];

        if (section.hasOnlyAir()) {
            return ShmSectionEntry.newBuilder()
                    .setDimId(dimId)
                    .setChunkX(key.chunkX())
                    .setSectionY(key.sectionY())
                    .setChunkZ(key.chunkZ())
                    .setSlotIndex(-1)
                    .setDataOffset(0L)
                    .setDataSize(0)
                    .setGeneration(0L)
                    .setFlags(ShmSectionRing.FLAG_EMPTY)
                    .build();
        }

        byte[] maskTable = semanticMaskTable();
        int nonEmpty = 0;
        int idx = 0;
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    BlockState state = section.getBlockState(x, y, z);
                    int stateId = Block.getId(state);
                    if (stateId != 0 && !state.isAir()) {
                        nonEmpty++;
                    }
                    shmMasksScratch[idx] = (byte) semanticMaskForState(state, stateId, maskTable);
                    int idOff = idx << 1;
                    shmStateIdsScratch[idOff] = (byte) (stateId & 0xFF);
                    shmStateIdsScratch[idOff + 1] = (byte) ((stateId >>> 8) & 0xFF);
                    idx++;
                }
            }
        }

        byte[] skyData = null;
        byte[] blockData = null;
        int flags = 0;
        if (includeLight) {
            SectionPos secPos = SectionPos.of(key.chunkX(), key.sectionY(), key.chunkZ());
            DataLayer sky = level.getLightEngine().getLayerListener(LightLayer.SKY).getDataLayerData(secPos);
            DataLayer block = level.getLightEngine().getLayerListener(LightLayer.BLOCK).getDataLayerData(secPos);
            if (sky != null && sky.getData().length == LIGHT_NIBBLE_BYTES) {
                skyData = sky.getData();
            }
            if (block != null && block.getData().length == LIGHT_NIBBLE_BYTES) {
                blockData = block.getData();
            }
            if (skyData != null || blockData != null) {
                flags |= ShmSectionRing.FLAG_HAS_LIGHT;
            }
        }

        ShmSectionRing.PublishedSlot published = ring.publishSection(
                dimId,
                key.chunkX(),
                key.sectionY(),
                key.chunkZ(),
                flags,
                (short) nonEmpty,
                shmMasksScratch,
                shmStateIdsScratch,
                skyData,
                blockData);
        if (published == null) {
            return null;
        }

        return ShmSectionEntry.newBuilder()
                .setDimId(dimId)
                .setChunkX(key.chunkX())
                .setSectionY(key.sectionY())
                .setChunkZ(key.chunkZ())
                .setSlotIndex(published.slotIndex())
                .setDataOffset(published.dataOffset())
                .setDataSize(published.dataSize())
                .setGeneration(published.generation())
                .setFlags(published.flags())
                .build();
    }

    public ChunkSectionData extractChunkSection(
            ServerLevel level,
            ChunkSectionKey key,
            boolean includeLight,
            boolean semanticMaskOnly) {
        if (!level.hasChunk(key.chunkX(), key.chunkZ())) {
            return null;
        }
        LevelChunk chunk = level.getChunk(key.chunkX(), key.chunkZ());
        int sectionIndex = level.getSectionIndexFromSectionY(key.sectionY());
        if (sectionIndex < 0 || sectionIndex >= chunk.getSections().length) {
            return null;
        }
        LevelChunkSection section = chunk.getSections()[sectionIndex];

        ChunkSectionData.Builder builder = ChunkSectionData.newBuilder()
                .setDimension(key.dimension())
                .setChunkX(key.chunkX())
                .setSectionY(key.sectionY())
                .setChunkZ(key.chunkZ())
                .setSemanticMaskOnly(semanticMaskOnly);

        if (section.hasOnlyAir()) {
            builder.setIsEmpty(true);
        } else {
            byte[] maskTable = semanticMaskTable();
            byte[] packed = semanticMaskOnly ? udsMaskScratch : udsFullScratch;
            int offset = 0;
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        BlockState state = section.getBlockState(x, y, z);
                        int id = Block.getId(state);
                        if (semanticMaskOnly) {
                            packed[offset++] = (byte) semanticMaskForState(state, id, maskTable);
                        } else {
                            packed[offset++] = (byte) (id & 0xFF);
                            packed[offset++] = (byte) ((id >>> 8) & 0xFF);
                            packed[offset++] = (byte) ((id >>> 16) & 0xFF);
                            packed[offset++] = (byte) ((id >>> 24) & 0xFF);
                        }
                    }
                }
            }
            builder.setIsEmpty(false)
                    .setBlocksPacked(ByteString.copyFrom(packed, 0, offset));
        }

        if (includeLight) {
            SectionPos secPos = SectionPos.of(key.chunkX(), key.sectionY(), key.chunkZ());
            DataLayer sky = level.getLightEngine().getLayerListener(LightLayer.SKY).getDataLayerData(secPos);
            DataLayer block = level.getLightEngine().getLayerListener(LightLayer.BLOCK).getDataLayerData(secPos);
            if (sky != null) {
                byte[] skyData = sky.getData();
                if (skyData.length == LIGHT_NIBBLE_BYTES) {
                    builder.setSkyLight(ByteString.copyFrom(skyData));
                }
            }
            if (block != null) {
                byte[] blockData = block.getData();
                if (blockData.length == LIGHT_NIBBLE_BYTES) {
                    builder.setBlockLight(ByteString.copyFrom(blockData));
                }
            }
        }
        return builder.build();
    }

    public List<EntitySnapshotBatch> collectEntitySnapshots(
            long serverTick,
            Map<Integer, ServerPlayer> bots,
            Map<Integer, ObservationProfile> profiles) {
        Map<String, Map<Integer, Entity>> entitiesByDim = new HashMap<>();

        for (Map.Entry<Integer, ObservationProfile> entry : profiles.entrySet()) {
            ServerPlayer bot = bots.get(entry.getKey());
            float radius = entry.getValue().getEntityRadius();
            if (bot == null || radius <= 0.0f) {
                continue;
            }
            ServerLevel level = bot.getLevel();
            String dim = level.dimension().location().toString();
            Map<Integer, Entity> dimMap = entitiesByDim.computeIfAbsent(dim, k -> new HashMap<>());

            AABB box = bot.getBoundingBox().inflate(radius);
            List<Entity> nearby = level.getEntities(bot, box, e -> e != bot && e.isAlive());
            for (Entity entity : nearby) {
                dimMap.put(entity.getId(), entity);
            }
        }

        List<EntitySnapshotBatch> batches = new ArrayList<>();
        for (Map.Entry<String, Map<Integer, Entity>> entry : entitiesByDim.entrySet()) {
            String dim = entry.getKey();
            Map<Integer, Entity> current = entry.getValue();
            Set<Integer> previous = previousEntityIdsByDim.computeIfAbsent(dim, k -> new HashSet<>());

            EntitySnapshotBatch.Builder batch = EntitySnapshotBatch.newBuilder()
                    .setServerTick(serverTick)
                    .setDimension(dim);

            for (Entity e : current.values()) {
                ResourceLocation typeKey = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType());
                float health = (e instanceof LivingEntity living) ? living.getHealth() : 0.0f;
                String held = "";
                if (e instanceof LivingEntity living && !living.getMainHandItem().isEmpty()) {
                    held = BuiltInRegistries.ITEM.getKey(living.getMainHandItem().getItem()).toString();
                }
                batch.addEntities(EntityState.newBuilder()
                        .setEntityId(e.getId())
                        .setEntityType(typeKey != null ? typeKey.toString() : "unknown")
                        .setX(e.getX())
                        .setY(e.getY())
                        .setZ(e.getZ())
                        .setVx(e.getDeltaMovement().x)
                        .setVy(e.getDeltaMovement().y)
                        .setVz(e.getDeltaMovement().z)
                        .setYaw(e.getYRot())
                        .setPitch(e.getXRot())
                        .setHealth(health)
                        .setHeldItem(held)
                        .setWidth(e.getBbWidth())
                        .setHeight(e.getBbHeight())
                        .build());
            }

            for (Integer prevId : previous) {
                if (!current.containsKey(prevId)) {
                    batch.addRemovedEntityIds(prevId);
                }
            }
            previous.clear();
            previous.addAll(current.keySet());

            if (batch.getEntitiesCount() > 0 || batch.getRemovedEntityIdsCount() > 0) {
                batches.add(batch.build());
            }
        }
        return batches;
    }
}
