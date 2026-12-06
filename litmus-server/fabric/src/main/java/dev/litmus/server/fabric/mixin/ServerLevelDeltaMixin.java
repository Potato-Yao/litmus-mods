package dev.litmus.server.fabric.mixin;

import dev.litmus.server.fabric.LitmusServerMod;
import dev.litmus.server.fabric.adapter.WorldDeltaCollector;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Captures real-time block state updates on {@link ServerLevel} for subscribed UDS clients.
 */
@Mixin(ServerLevel.class)
public abstract class ServerLevelDeltaMixin {
    @Inject(method = "sendBlockUpdated", at = @At("HEAD"))
    private void litmus$onBlockUpdated(
            BlockPos pos,
            BlockState oldState,
            BlockState newState,
            int flags,
            CallbackInfo ci) {
        WorldDeltaCollector collector = LitmusServerMod.worldDeltaCollector();
        if (collector != null && !oldState.equals(newState)) {
            collector.recordBlockUpdate((ServerLevel) (Object) this, pos, newState);
        }
    }
}
