package dev.litmus.server.fabric.adapter;

import dev.litmus.server.core.protocol.ErrorCode;
import dev.litmus.server.core.spi.FakePlayerBody;
import dev.litmus.server.core.spi.FakePlayerEquipment;
import dev.litmus.server.core.spi.FakePlayerException;
import dev.litmus.server.core.spi.FakePlayerInfo;
import dev.litmus.server.core.spi.FakePlayerInventory;
import dev.litmus.server.core.spi.FakePlayerService;
import dev.litmus.server.core.spi.FakePlayerSpawn;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.MinecraftServer;

import java.util.List;

/**
 * Selects the fake player backend available in the current runtime.
 *
 * <p>{@link CarpetFakePlayerService} is referenced only inside the guarded branch, so
 * this class still loads when Carpet is absent and the mod degrades to reporting
 * {@code ERROR_CODE_CARPET_MISSING} instead of failing to start.</p>
 */
public final class FakePlayerServices {
    private static final String CARPET_MOD_ID = "carpet";

    private FakePlayerServices() {
    }

    public static FakePlayerService create(MinecraftServer server) {
        if (FabricLoader.getInstance().isModLoaded(CARPET_MOD_ID)) {
            return new CarpetFakePlayerService(server);
        }
        return new UnavailableFakePlayerService();
    }

    private static final class UnavailableFakePlayerService implements FakePlayerService {
        private static final String REASON = "Carpet is not installed on this server";

        @Override
        public FakePlayerInfo spawn(FakePlayerSpawn request) throws FakePlayerException {
            throw new FakePlayerException(ErrorCode.ERROR_CODE_CARPET_MISSING, REASON);
        }

        @Override
        public FakePlayerBody body(String name) throws FakePlayerException {
            throw new FakePlayerException(ErrorCode.ERROR_CODE_CARPET_MISSING, REASON);
        }

        @Override
        public FakePlayerInventory inventory(String name) throws FakePlayerException {
            throw new FakePlayerException(ErrorCode.ERROR_CODE_CARPET_MISSING, REASON);
        }

        @Override
        public FakePlayerEquipment equipment(String name) throws FakePlayerException {
            throw new FakePlayerException(ErrorCode.ERROR_CODE_CARPET_MISSING, REASON);
        }

        @Override
        public void remove(String name) throws FakePlayerException {
            throw new FakePlayerException(ErrorCode.ERROR_CODE_CARPET_MISSING, REASON);
        }

        @Override
        public List<FakePlayerInfo> list() {
            return List.of();
        }
    }
}
