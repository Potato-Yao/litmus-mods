package dev.litmus.server.fabric.adapter;

import dev.litmus.server.protocol.v1.BotTickState;
import dev.litmus.server.protocol.v1.InventoryState;
import dev.litmus.server.protocol.v1.ItemStackState;
import dev.litmus.server.protocol.v1.MobEffectState;
import dev.litmus.server.protocol.v1.ObservationProfile;
import dev.litmus.server.protocol.v1.RaycastHit;
import dev.litmus.server.protocol.v1.RaycastHitType;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.projectile.ProjectileUtil;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Collects per-tick kinematics, vitals, effects, version-hashed inventory, and raycast target
 * for a fake player on the server main thread.
 */
public final class PlayerStateCollector {
    private static final double RAYCAST_RANGE = 5.0;

    private PlayerStateCollector() {}

    public static BotTickState collect(
            int botId,
            ServerPlayer player,
            ObservationProfile profile,
            long serverTick,
            long lastInventoryHash) {
        ServerLevel level = player.getLevel();
        Vec3 pos = player.position();
        Vec3 vel = player.getDeltaMovement();

        BotTickState.Builder builder = BotTickState.newBuilder()
                .setServerTick(serverTick)
                .setWorldTime(level.getGameTime())
                .setDayTime(level.getDayTime())
                .setBotId(botId)
                .setEntityId(player.getId())
                .setDimension(level.dimension().location().toString())
                .setX(pos.x)
                .setY(pos.y)
                .setZ(pos.z)
                .setVx(vel.x)
                .setVy(vel.y)
                .setVz(vel.z)
                .setYaw(player.getYRot())
                .setPitch(player.getXRot())
                .setOnGround(player.isOnGround())
                .setInWater(player.isInWater())
                .setInLava(player.isInLava())
                .setIsFlying(player.getAbilities().flying)
                .setIsSneaking(player.isShiftKeyDown())
                .setIsSprinting(player.isSprinting())
                .setPose(player.getPose().name())
                .setHealth(player.getHealth())
                .setMaxHealth(player.getMaxHealth())
                .setAbsorption(player.getAbsorptionAmount())
                .setFood(player.getFoodData().getFoodLevel())
                .setSaturation(player.getFoodData().getSaturationLevel())
                .setAir(player.getAirSupply())
                .setXpLevel(player.experienceLevel)
                .setXpProgress(player.experienceProgress)
                .setIsAlive(player.isAlive())
                .setHurtTime(player.hurtTime);

        for (MobEffectInstance effect : player.getActiveEffects()) {
            ResourceLocation effectKey = BuiltInRegistries.MOB_EFFECT.getKey(effect.getEffect());
            builder.addEffects(MobEffectState.newBuilder()
                    .setEffectId(effectKey != null ? effectKey.toString() : "unknown")
                    .setAmplifier(effect.getAmplifier())
                    .setDuration(effect.getDuration())
                    .build());
        }

        if (profile.getIncludeInventory()) {
            long invHash = computeInventoryHash(player);
            builder.setInventoryHash(invHash);
            if (invHash != lastInventoryHash) {
                builder.setInventory(buildInventoryState(player));
            }
        }

        if (profile.getIncludeRaycast()) {
            builder.setRaycast(computeRaycast(player));
        }

        return builder.build();
    }

    private static long computeInventoryHash(ServerPlayer player) {
        Inventory inv = player.getInventory();
        long hash = 0xcbf29ce484222325L;
        hash = mix(hash, inv.selected);
        for (int i = 0; i < inv.items.size(); i++) {
            hash = mixStack(hash, i, inv.items.get(i));
        }
        for (int i = 0; i < inv.armor.size(); i++) {
            hash = mixStack(hash, 100 + i, inv.armor.get(i));
        }
        hash = mixStack(hash, 200, player.getItemBySlot(EquipmentSlot.OFFHAND));

        AbstractContainerMenu menu = player.containerMenu;
        if (menu != player.inventoryMenu) {
            hash = mix(hash, menu.containerId);
            for (int i = 0; i < menu.slots.size(); i++) {
                hash = mixStack(hash, 300 + i, menu.slots.get(i).getItem());
            }
        }
        return hash;
    }

    private static long mix(long h, int val) {
        h ^= val;
        return h * 0x100000001b3L;
    }

    private static long mixStack(long h, int slot, ItemStack stack) {
        if (stack.isEmpty()) {
            return h;
        }
        h = mix(h, slot);
        h = mix(h, BuiltInRegistries.ITEM.getId(stack.getItem()));
        h = mix(h, stack.getCount());
        h = mix(h, stack.getDamageValue());
        return h;
    }

    private static InventoryState buildInventoryState(ServerPlayer player) {
        Inventory inv = player.getInventory();
        InventoryState.Builder builder = InventoryState.newBuilder()
                .setSelectedSlot(inv.selected);

        for (int i = 0; i < inv.items.size(); i++) {
            ItemStack stack = inv.items.get(i);
            if (!stack.isEmpty()) {
                builder.addMainSlots(toItemState(i, stack));
            }
        }
        for (int i = 0; i < inv.armor.size(); i++) {
            ItemStack stack = inv.armor.get(i);
            if (!stack.isEmpty()) {
                builder.addArmorSlots(toItemState(i, stack));
            }
        }
        ItemStack offhand = player.getItemBySlot(EquipmentSlot.OFFHAND);
        if (!offhand.isEmpty()) {
            builder.setOffhand(toItemState(0, offhand));
        }

        AbstractContainerMenu menu = player.containerMenu;
        if (menu != player.inventoryMenu) {
            builder.setOpenContainerId(menu.containerId);
            for (Slot slot : menu.slots) {
                if (slot.hasItem()) {
                    builder.addContainerSlots(toItemState(slot.index, slot.getItem()));
                }
            }
        }
        return builder.build();
    }

    private static ItemStackState toItemState(int slot, ItemStack stack) {
        ResourceLocation itemKey = BuiltInRegistries.ITEM.getKey(stack.getItem());
        return ItemStackState.newBuilder()
                .setSlot(slot)
                .setItemId(itemKey != null ? itemKey.toString() : "minecraft:air")
                .setCount(stack.getCount())
                .setDamage(stack.getDamageValue())
                .setMaxDamage(stack.getMaxDamage())
                .build();
    }

    private static RaycastHit computeRaycast(ServerPlayer player) {
        Vec3 eye = player.getEyePosition(1.0f);
        Vec3 look = player.getViewVector(1.0f);
        Vec3 end = eye.add(look.scale(RAYCAST_RANGE));

        BlockHitResult blockHit = player.getLevel().clip(new ClipContext(
                eye, end, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));

        double bestDistSq = RAYCAST_RANGE * RAYCAST_RANGE;
        if (blockHit.getType() != HitResult.Type.MISS) {
            bestDistSq = blockHit.getLocation().distanceToSqr(eye);
        }

        AABB searchBox = player.getBoundingBox().expandTowards(look.scale(RAYCAST_RANGE)).inflate(1.0);
        EntityHitResult entityHit = ProjectileUtil.getEntityHitResult(
                player, eye, end, searchBox,
                e -> !e.isSpectator() && e.isPickable(),
                bestDistSq);

        if (entityHit != null) {
            return RaycastHit.newBuilder()
                    .setHitType(RaycastHitType.RAYCAST_ENTITY)
                    .setEntityId(entityHit.getEntity().getId())
                    .build();
        }
        if (blockHit.getType() == HitResult.Type.BLOCK) {
            BlockPos pos = blockHit.getBlockPos();
            int stateId = Block.getId(player.getLevel().getBlockState(pos));
            return RaycastHit.newBuilder()
                    .setHitType(RaycastHitType.RAYCAST_BLOCK)
                    .setBlockX(pos.getX())
                    .setBlockY(pos.getY())
                    .setBlockZ(pos.getZ())
                    .setBlockFace(blockHit.getDirection().getName())
                    .setBlockStateId(stateId)
                    .build();
        }
        return RaycastHit.newBuilder().setHitType(RaycastHitType.RAYCAST_MISS).build();
    }
}
