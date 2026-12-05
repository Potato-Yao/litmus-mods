package dev.litmus.server.fabric.adapter;

import carpet.patches.EntityPlayerMPFake;
import dev.litmus.server.core.protocol.ErrorCode;
import dev.litmus.server.core.spi.FakePlayerBody;
import dev.litmus.server.core.spi.FakePlayerEquipment;
import dev.litmus.server.core.spi.FakePlayerException;
import dev.litmus.server.core.spi.FakePlayerInfo;
import dev.litmus.server.core.spi.FakePlayerInventory;
import dev.litmus.server.core.spi.FakePlayerInventorySlot;
import dev.litmus.server.core.spi.FakePlayerItem;
import dev.litmus.server.core.spi.FakePlayerService;
import dev.litmus.server.core.spi.FakePlayerSpawn;
import dev.litmus.server.core.spi.PlayerNames;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Carpet-backed fake players for MC 1.19.x.
 *
 * <p>This is the only class in the module that touches Carpet. Every method must run on
 * the server thread; the dispatcher guarantees that by marshalling through
 * {@link dev.litmus.server.core.spi.ServerAdapter#executeOnServerThread}.</p>
 */
public final class CarpetFakePlayerService implements FakePlayerService {
    private final MinecraftServer server;

    public CarpetFakePlayerService(MinecraftServer server) {
        this.server = Objects.requireNonNull(server, "server");
    }

    @Override
    public FakePlayerInfo spawn(FakePlayerSpawn request) throws FakePlayerException {
        requireServerThread();
        if (!PlayerNames.isValid(request.name())) {
            throw new FakePlayerException(ErrorCode.ERROR_CODE_INVALID_NAME, PlayerNames.RULE);
        }
        if (!server.isRunning()) {
            throw new FakePlayerException(ErrorCode.ERROR_CODE_SERVER_NOT_READY, "the server is not running");
        }
        if (server.getPlayerList().getPlayerByName(request.name()) != null) {
            throw new FakePlayerException(ErrorCode.ERROR_CODE_NAME_TAKEN,
                    "a player named " + request.name() + " is already connected");
        }

        ResourceKey<Level> dimension = resolveDimension(request.dimension());
        GameType gameType = resolveGameType(request.gameMode());

        EntityPlayerMPFake player;
        try {
            player = EntityPlayerMPFake.createFake(request.name(), server,
                    request.x(), request.y(), request.z(), request.yaw(), request.pitch(),
                    dimension, gameType, request.flying());
        } catch (RuntimeException e) {
            throw new FakePlayerException(ErrorCode.ERROR_CODE_INTERNAL,
                    "carpet failed to create the fake player", e);
        }
        if (player == null) {
            throw new FakePlayerException(ErrorCode.ERROR_CODE_INTERNAL,
                    "carpet refused to create the fake player");
        }
        return snapshot(player);
    }

    @Override
    public FakePlayerBody body(String name) throws FakePlayerException {
        EntityPlayerMPFake fake = requireFakePlayer(name);
        return new FakePlayerBody(
                fake.getGameProfile().getName(),
                fake.getUUID().toString(),
                fake.getLevel().dimension().location().toString(),
                fake.getX(),
                fake.getY(),
                fake.getZ(),
                fake.getYRot(),
                fake.getXRot(),
                fake.gameMode.getGameModeForPlayer().getName(),
                fake.getAbilities().flying,
                fake.getHealth(),
                fake.getFoodData().getFoodLevel(),
                fake.getAirSupply());
    }

    @Override
    public FakePlayerInventory inventory(String name) throws FakePlayerException {
        EntityPlayerMPFake fake = requireFakePlayer(name);
        Inventory inventory = fake.getInventory();

        List<FakePlayerItem> hotbar = new ArrayList<>(FakePlayerInventory.HOTBAR_SIZE);
        for (int slot = 0; slot < FakePlayerInventory.HOTBAR_SIZE; slot++) {
            hotbar.add(toItem(inventory.getItem(slot)));
        }

        List<FakePlayerInventorySlot> others = new ArrayList<>();
        int mainInventoryEnd = FakePlayerInventorySlot.HOTBAR_SLOTS + FakePlayerInventorySlot.MAIN_INVENTORY_SLOTS;
        for (int slot = FakePlayerInventorySlot.HOTBAR_SLOTS; slot < mainInventoryEnd; slot++) {
            ItemStack stack = inventory.getItem(slot);
            if (!stack.isEmpty()) {
                others.add(new FakePlayerInventorySlot(slot, toItem(stack)));
            }
        }
        return new FakePlayerInventory(toItem(fake.getOffhandItem()), hotbar, others);
    }

    @Override
    public FakePlayerEquipment equipment(String name) throws FakePlayerException {
        EntityPlayerMPFake fake = requireFakePlayer(name);
        return new FakePlayerEquipment(
                toItem(fake.getItemBySlot(EquipmentSlot.HEAD)),
                toItem(fake.getItemBySlot(EquipmentSlot.CHEST)),
                toItem(fake.getItemBySlot(EquipmentSlot.LEGS)),
                toItem(fake.getItemBySlot(EquipmentSlot.FEET)));
    }

    @Override
    public void remove(String name) throws FakePlayerException {
        requireServerThread();
        ServerPlayer player = server.getPlayerList().getPlayerByName(name);
        if (!(player instanceof EntityPlayerMPFake fake)) {
            throw new FakePlayerException(ErrorCode.ERROR_CODE_PLAYER_NOT_FOUND,
                    "no fake player named " + name + " is connected");
        }
        fake.kill(Component.literal("removed by litmus-server"));
    }

    @Override
    public List<FakePlayerInfo> list() {
        requireServerThread();
        List<FakePlayerInfo> result = new ArrayList<>();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player instanceof EntityPlayerMPFake) {
                result.add(snapshot(player));
            }
        }
        return List.copyOf(result);
    }

    private ResourceKey<Level> resolveDimension(String dimension) throws FakePlayerException {
        ResourceLocation location;
        try {
            location = new ResourceLocation(dimension);
        } catch (RuntimeException e) {
            throw new FakePlayerException(ErrorCode.ERROR_CODE_UNKNOWN_DIMENSION,
                    "invalid dimension key: " + dimension, e);
        }
        ResourceKey<Level> key = ResourceKey.create(Registries.DIMENSION, location);
        if (server.getLevel(key) == null) {
            throw new FakePlayerException(ErrorCode.ERROR_CODE_UNKNOWN_DIMENSION,
                    "unknown dimension: " + dimension);
        }
        return key;
    }

    private static GameType resolveGameType(String gameMode) throws FakePlayerException {
        return switch (gameMode) {
            case "survival" -> GameType.SURVIVAL;
            case "creative" -> GameType.CREATIVE;
            case "adventure" -> GameType.ADVENTURE;
            case "spectator" -> GameType.SPECTATOR;
            default -> throw new FakePlayerException(ErrorCode.ERROR_CODE_INVALID_GAME_MODE,
                    "unknown game mode: " + gameMode);
        };
    }

    private static FakePlayerInfo snapshot(ServerPlayer player) {
        return new FakePlayerInfo(
                player.getGameProfile().getName(),
                player.getUUID().toString(),
                player.getLevel().dimension().location().toString(),
                player.getX(),
                player.getY(),
                player.getZ());
    }

    private EntityPlayerMPFake requireFakePlayer(String name) throws FakePlayerException {
        requireServerThread();
        ServerPlayer player = server.getPlayerList().getPlayerByName(name);
        if (!(player instanceof EntityPlayerMPFake fake)) {
            throw new FakePlayerException(ErrorCode.ERROR_CODE_PLAYER_NOT_FOUND,
                    "no fake player named " + name + " is connected");
        }
        return fake;
    }

    private static FakePlayerItem toItem(ItemStack stack) {
        if (stack.isEmpty()) {
            return FakePlayerItem.EMPTY;
        }
        ResourceLocation id = BuiltInRegistries.ITEM.getKey(stack.getItem());
        // Items in a stack are always registered; the guard only covers a broken modded
        // registry state, where the slot should still be reported as occupied.
        String itemId = id == null ? "unknown" : id.toString();
        return new FakePlayerItem(itemId, stack.getCount(), stack.getDamageValue(), stack.getMaxDamage());
    }

    private void requireServerThread() {
        if (!server.isSameThread()) {
            throw new IllegalStateException("fake player operations must run on the server thread");
        }
    }
}
