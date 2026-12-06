package dev.litmus.server.fabric;

import dev.litmus.server.core.LitmusServerConfig;
import dev.litmus.server.core.auth.AuthPolicy;
import dev.litmus.server.core.net.UdsTransportServer;
import dev.litmus.server.core.session.SessionManager;
import dev.litmus.server.core.shm.ShmSectionRing;
import dev.litmus.server.fabric.adapter.CarpetBotAdapter;
import dev.litmus.server.fabric.adapter.FabricServerAdapter;
import dev.litmus.server.fabric.adapter.WorldDeltaCollector;
import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.server.MinecraftServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;

/**
 * Fabric dedicated server entrypoint for {@code litmus-server}.
 */
public final class LitmusServerMod implements DedicatedServerModInitializer {
    private static final Logger LOGGER = LoggerFactory.getLogger("litmus-server");

    private static volatile WorldDeltaCollector worldDeltaCollector;
    private volatile SessionManager sessionManager;
    private volatile UdsTransportServer udsServer;
    private volatile ShmSectionRing shmRing;

    public static WorldDeltaCollector worldDeltaCollector() {
        return worldDeltaCollector;
    }

    @Override
    public void onInitializeServer() {
        ServerLifecycleEvents.SERVER_STARTED.register(this::onServerStarted);
        ServerLifecycleEvents.SERVER_STOPPING.register(this::onServerStopping);
        ServerTickEvents.START_SERVER_TICK.register(this::onServerTickStart);
        ServerTickEvents.END_SERVER_TICK.register(this::onServerTickEnd);
        ServerChunkEvents.CHUNK_UNLOAD.register((level, chunk) -> {
            SessionManager manager = this.sessionManager;
            if (manager != null) {
                manager.onChunkUnloaded(
                        level.dimension().location().toString(),
                        chunk.getPos().x,
                        chunk.getPos().z);
            }
        });
    }

    private void onServerStarted(MinecraftServer server) {
        String token = System.getenv("LITMUS_AUTH_TOKEN");
        if (token == null || token.isBlank()) {
            LOGGER.warn("LITMUS_AUTH_TOKEN is not set; Litmus UDS server will not start.");
            return;
        }
        Path runDir = server.getServerDirectory().toPath();
        LitmusServerConfig config = LitmusServerConfig.fromEnvironment(runDir);

        WorldDeltaCollector collector = new WorldDeltaCollector();
        worldDeltaCollector = collector;

        FabricServerAdapter serverAdapter = new FabricServerAdapter(server, collector);
        CarpetBotAdapter botAdapter = new CarpetBotAdapter(server, collector);
        botAdapter.eventBridge().registerFabricListeners();

        ShmSectionRing ring = null;
        if (config.shmPath() != null) {
            try {
                ring = new ShmSectionRing(config.shmPath(), config.shmSlotCount(), true);
                LOGGER.info("Initialized Litmus SHM section ring at {} ({} slots, {} MB)",
                        ring.path(), ring.slotCount(), ring.totalBytes() / (1024 * 1024));
            } catch (IOException e) {
                LOGGER.error("Failed to initialize SHM section ring at {}; falling back to UDS chunks",
                        config.shmPath(), e);
            }
        }

        SessionManager manager = new SessionManager(
                config,
                new AuthPolicy(config.authToken()),
                serverAdapter,
                botAdapter,
                ring);
        UdsTransportServer transport = new UdsTransportServer(config, manager);
        try {
            transport.start();
            this.shmRing = ring;
            this.sessionManager = manager;
            this.udsServer = transport;
        } catch (IOException e) {
            LOGGER.error("Failed to start Litmus UDS server on {}", config.socketPath(), e);
            if (ring != null) {
                try {
                    ring.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private void onServerTickStart(MinecraftServer server) {
        SessionManager manager = this.sessionManager;
        if (manager != null) {
            manager.onServerTickStart();
        }
    }

    private void onServerTickEnd(MinecraftServer server) {
        SessionManager manager = this.sessionManager;
        if (manager != null) {
            manager.onServerTickEnd(server.getTickCount());
        }
    }

    private void onServerStopping(MinecraftServer server) {
        UdsTransportServer transport = this.udsServer;
        ShmSectionRing ring = this.shmRing;
        this.udsServer = null;
        this.shmRing = null;
        this.sessionManager = null;
        worldDeltaCollector = null;
        if (transport != null) {
            transport.close();
        }
        if (ring != null) {
            try {
                ring.close();
            } catch (IOException e) {
                LOGGER.warn("Failed to close Litmus SHM ring", e);
            }
        }
    }
}
