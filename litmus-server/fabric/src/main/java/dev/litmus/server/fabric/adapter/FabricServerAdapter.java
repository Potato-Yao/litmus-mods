package dev.litmus.server.fabric.adapter;

import carpet.helpers.TickSpeed;
import dev.litmus.server.core.spi.ServerAdapter;
import dev.litmus.server.protocol.v1.PaletteSync;
import dev.litmus.server.protocol.v1.TickControlRequest;
import dev.litmus.server.protocol.v1.TickControlResponse;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.Level;

import java.util.ArrayList;
import java.util.List;

/**
 * Fabric implementation of {@link ServerAdapter}.
 */
public final class FabricServerAdapter implements ServerAdapter {
    private static final String SERVER_VERSION = "litmus-server/0.1.0";

    private final MinecraftServer server;
    private final WorldDeltaCollector worldDeltaCollector;
    private final boolean carpetLoaded;

    public FabricServerAdapter(MinecraftServer server, WorldDeltaCollector worldDeltaCollector) {
        this.server = server;
        this.worldDeltaCollector = worldDeltaCollector;
        this.carpetLoaded = FabricLoader.getInstance().isModLoaded("carpet");
    }

    @Override
    public String serverVersion() {
        return SERVER_VERSION;
    }

    @Override
    public String mcVersion() {
        return server.getServerVersion();
    }

    @Override
    public float targetTps() {
        return carpetLoaded ? CarpetTickBridge.currentTickrate() : 20.0f;
    }

    @Override
    public long currentTick() {
        return server.getTickCount();
    }

    @Override
    public List<String> dimensionIds() {
        List<String> dims = new ArrayList<>();
        for (ResourceKey<Level> key : server.levelKeys()) {
            dims.add(key.location().toString());
        }
        return dims;
    }

    @Override
    public PaletteSync paletteSync() {
        return worldDeltaCollector.paletteSync();
    }

    @Override
    public TickControlResponse controlTick(TickControlRequest request) {
        if (!carpetLoaded) {
            throw new IllegalStateException("Tick control requires Fabric Carpet");
        }
        return CarpetTickBridge.controlTick(request, server.getTickCount());
    }

    private static final class CarpetTickBridge {
        static float currentTickrate() {
            return TickSpeed.tickrate;
        }

        static TickControlResponse controlTick(TickControlRequest req, long currentTick) {
            switch (req.getMode()) {
                case TICK_MODE_REALTIME -> {
                    TickSpeed.setFrozenState(false, false);
                    TickSpeed.player_active_timeout = 0;
                }
                case TICK_MODE_FROZEN -> TickSpeed.setFrozenState(true, true);
                case TICK_MODE_STEP -> {
                    int steps = Math.max(1, req.getStepTicks());
                    TickSpeed.setFrozenState(true, false);
                    TickSpeed.add_ticks_to_run_in_pause(steps);
                }
                default -> throw new IllegalArgumentException("Unsupported TickMode: " + req.getMode());
            }
            return TickControlResponse.newBuilder()
                    .setFrozen(TickSpeed.isPaused())
                    .setRemainingSteps(TickSpeed.player_active_timeout)
                    .setCurrentTick(currentTick)
                    .build();
        }
    }
}
