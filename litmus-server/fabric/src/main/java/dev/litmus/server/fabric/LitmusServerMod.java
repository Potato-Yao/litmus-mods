package dev.litmus.server.fabric;

import dev.litmus.server.core.LitmusCore;
import dev.litmus.server.core.auth.AuthPolicy;
import dev.litmus.server.fabric.adapter.FabricServerAdapter;
import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class LitmusServerMod implements DedicatedServerModInitializer {
    public static final String MOD_ID = "litmus-server";
    private static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    private LitmusCore core;

    @Override
    public void onInitializeServer() {
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            String token = System.getenv().getOrDefault("LITMUS_AUTH_TOKEN", "dev-token-change-me");
            core = new LitmusCore(new FabricServerAdapter(server), new AuthPolicy(token));
            core.start();
            LOGGER.info("litmus-server initialized on MC {}", server.getServerVersion());
        });

        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            if (core != null) {
                core.stop();
                core = null;
            }
        });
    }
}
