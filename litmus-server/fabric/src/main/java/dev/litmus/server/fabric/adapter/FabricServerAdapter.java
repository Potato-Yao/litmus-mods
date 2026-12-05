package dev.litmus.server.fabric.adapter;

import dev.litmus.server.core.spi.ServerAdapter;
import net.minecraft.server.MinecraftServer;

import java.util.Objects;

/**
 * Fabric 1.19.x implementation of {@link ServerAdapter}.
 */
public final class FabricServerAdapter implements ServerAdapter {
    private final MinecraftServer server;

    public FabricServerAdapter(MinecraftServer server) {
        this.server = Objects.requireNonNull(server, "server");
    }

    @Override
    public long currentTick() {
        return server.getTickCount();
    }

    @Override
    public void executeOnServerThread(Runnable task) {
        server.execute(task);
    }
}
