package dev.litmus.server.fabric.adapter;

import carpet.fakes.ServerPlayerInterface;
import carpet.helpers.EntityPlayerActionPack;
import carpet.patches.EntityPlayerMPFake;
import dev.litmus.server.protocol.v1.BotActionFrame;
import dev.litmus.server.protocol.v1.DiscreteAction;
import dev.litmus.server.protocol.v1.HeldActionMode;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;

/**
 * Isolated Carpet API bridge; only loaded when Carpet is present at runtime.
 */
final class CarpetBridge {
    private CarpetBridge() {}

    static ServerPlayer spawnFake(
            MinecraftServer server,
            String name,
            double x,
            double y,
            double z,
            float yaw,
            float pitch,
            ResourceKey<Level> dimension,
            GameType gameType,
            boolean flying) {
        return EntityPlayerMPFake.createFake(
                name, server, x, y, z, yaw, pitch, dimension, gameType, flying);
    }

    static void killFake(ServerPlayer player, String reason) {
        if (player instanceof EntityPlayerMPFake fake) {
            fake.kill(Component.literal(reason != null && !reason.isBlank() ? reason : "Despawned by Litmus"));
        } else {
            player.connection.disconnect(Component.literal("Despawned by Litmus"));
        }
    }

    static void applyActionPack(ServerPlayer player, BotActionFrame frame) {
        EntityPlayerActionPack pack = ((ServerPlayerInterface) player).getActionPack();

        if (frame.getHasMovement()) {
            pack.setForward(clampUnit(frame.getForward()));
            pack.setStrafing(clampUnit(frame.getStrafe()));
            pack.setSneaking(frame.getSneak());
            pack.setSprinting(frame.getSprint());
            if (frame.getJump()) {
                pack.start(EntityPlayerActionPack.ActionType.JUMP, EntityPlayerActionPack.Action.once());
            } else {
                pack.start(EntityPlayerActionPack.ActionType.JUMP, null);
            }
        }

        if (frame.getHasLook()) {
            if (frame.getLookRelative()) {
                pack.turn(frame.getYaw(), frame.getPitch());
            } else {
                pack.look(frame.getYaw(), frame.getPitch());
            }
        }

        applyHeldMode(pack, EntityPlayerActionPack.ActionType.ATTACK,
                frame.getAttackMode(), frame.getAttackInterval());
        applyHeldMode(pack, EntityPlayerActionPack.ActionType.USE,
                frame.getUseMode(), frame.getUseInterval());

        for (DiscreteAction discrete : frame.getDiscreteActionsList()) {
            switch (discrete.getActionCase()) {
                case SELECT_HOTBAR_SLOT -> {
                    int slot = Math.max(0, Math.min(8, discrete.getSelectHotbarSlot().getSlot()));
                    pack.setSlot(slot + 1); // Carpet setSlot is 1-based (1..9)
                }
                case DROP_ITEM -> pack.drop(
                        player.getInventory().selected,
                        discrete.getDropItem().getAllStack());
                case SWAP_HANDS -> pack.start(
                        EntityPlayerActionPack.ActionType.SWAP_HANDS,
                        EntityPlayerActionPack.Action.once());
                case MOUNT -> pack.mount(discrete.getMount().getOnlyRiders());
                case DISMOUNT -> pack.dismount();
                case STOP_ALL -> pack.stopAll();
                default -> {
                    // Handled by CarpetBotAdapter on ServerPlayer directly
                }
            }
        }
    }

    private static void applyHeldMode(
            EntityPlayerActionPack pack,
            EntityPlayerActionPack.ActionType type,
            HeldActionMode mode,
            int interval) {
        switch (mode) {
            case HELD_ACTION_UNCHANGED, UNRECOGNIZED -> {
                // Leave current Carpet action unchanged
            }
            case HELD_ACTION_NONE -> pack.start(type, null);
            case HELD_ACTION_ONCE -> pack.start(type, EntityPlayerActionPack.Action.once());
            case HELD_ACTION_CONTINUOUS -> pack.start(type, EntityPlayerActionPack.Action.continuous());
            case HELD_ACTION_INTERVAL -> pack.start(
                    type, EntityPlayerActionPack.Action.interval(Math.max(1, interval)));
        }
    }

    private static float clampUnit(float v) {
        return Math.max(-1.0f, Math.min(1.0f, v));
    }
}
