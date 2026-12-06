package dev.litmus.server.fabric.adapter;

import com.google.protobuf.ByteString;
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

    private volatile PaletteSync cachedPalette;

    public PaletteSync paletteSync() {
        PaletteSync existing = cachedPalette;
        if (existing != null) {
            return existing;
        }
        PaletteSync.Builder builder = PaletteSync.newBuilder();
        long hash = 0xcbf29ce484222325L;
        for (BlockState state : Block.BLOCK_STATE_REGISTRY) {
            int stateId = Block.getId(state);
            ResourceLocation key = BuiltInRegistries.BLOCK.getKey(state.getBlock());
            String name = key != null ? key.toString() : "minecraft:air";
            int mask = computeSemanticMask(state);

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
        queue.add(BlockDelta.newBuilder()
                .setX(pos.getX())
                .setY(pos.getY())
                .setZ(pos.getZ())
                .setStateId(Block.getId(newState))
                .setSemanticMask(computeSemanticMask(newState))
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

    public List<ChunkSectionKey> visibleChunkSections(ServerPlayer player, int chunkRadius) {
        ServerLevel level = player.getLevel();
        String dim = level.dimension().location().toString();
        int centerChunkX = SectionPos.blockToSectionCoord(player.getBlockX());
        int centerChunkZ = SectionPos.blockToSectionCoord(player.getBlockZ());
        int minSectionY = level.getMinSection();
        int maxSectionY = level.getMaxSection();

        List<ChunkSectionKey> keys = new ArrayList<>();
        for (int dx = -chunkRadius; dx <= chunkRadius; dx++) {
            for (int dz = -chunkRadius; dz <= chunkRadius; dz++) {
                int cx = centerChunkX + dx;
                int cz = centerChunkZ + dz;
                if (!level.hasChunk(cx, cz)) {
                    continue;
                }
                for (int sy = minSectionY; sy < maxSectionY; sy++) {
                    keys.add(new ChunkSectionKey(dim, cx, sy, cz));
                }
            }
        }
        return keys;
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

        byte[] packed = semanticMaskOnly
                ? new byte[SECTION_BLOCKS]
                : new byte[SECTION_BLOCKS * 4];

        if (!section.hasOnlyAir()) {
            int offset = 0;
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        BlockState state = section.getBlockState(x, y, z);
                        if (semanticMaskOnly) {
                            packed[offset++] = (byte) computeSemanticMask(state);
                        } else {
                            int id = Block.getId(state);
                            packed[offset++] = (byte) (id & 0xFF);
                            packed[offset++] = (byte) ((id >>> 8) & 0xFF);
                            packed[offset++] = (byte) ((id >>> 16) & 0xFF);
                            packed[offset++] = (byte) ((id >>> 24) & 0xFF);
                        }
                    }
                }
            }
        }

        ChunkSectionData.Builder builder = ChunkSectionData.newBuilder()
                .setDimension(key.dimension())
                .setChunkX(key.chunkX())
                .setSectionY(key.sectionY())
                .setChunkZ(key.chunkZ())
                .setSemanticMaskOnly(semanticMaskOnly)
                .setBlocksPacked(ByteString.copyFrom(packed));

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
