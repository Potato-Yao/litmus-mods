package dev.litmus.server.core.net;

import com.google.protobuf.InvalidProtocolBufferException;
import dev.litmus.server.core.protocol.ErrorCode;
import dev.litmus.server.core.protocol.FakePlayer;
import dev.litmus.server.core.protocol.GetFakePlayerBodyRequest;
import dev.litmus.server.core.protocol.GetFakePlayerBodyResponse;
import dev.litmus.server.core.protocol.GetFakePlayerEquipmentRequest;
import dev.litmus.server.core.protocol.GetFakePlayerEquipmentResponse;
import dev.litmus.server.core.protocol.GetFakePlayerInventoryRequest;
import dev.litmus.server.core.protocol.GetFakePlayerInventoryResponse;
import dev.litmus.server.core.protocol.InventorySlot;
import dev.litmus.server.core.protocol.ItemStack;
import dev.litmus.server.core.protocol.ListFakePlayersResponse;
import dev.litmus.server.core.protocol.RemoveFakePlayerRequest;
import dev.litmus.server.core.protocol.RemoveFakePlayerResponse;
import dev.litmus.server.core.protocol.SpawnFakePlayerRequest;
import dev.litmus.server.core.protocol.SpawnFakePlayerResponse;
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
import dev.litmus.server.core.spi.ServerAdapter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Turns authenticated command frames into fake-player operations on the server thread.
 *
 * <p>Nothing here touches game state: {@link #handle} runs on the connection's IO
 * thread, hands the operation to {@link ServerAdapter#executeOnServerThread}, and waits
 * for the result with a bounded timeout. Failures are reported to the client as
 * {@link ErrorCode} values instead of closing the connection, because the frame stream
 * itself is still intact.</p>
 */
public final class CommandDispatcher implements CommandHandler {
    private static final Logger LOG = LoggerFactory.getLogger(CommandDispatcher.class);

    private final ServerAdapter adapter;
    private final FakePlayerService fakePlayers;
    private final Duration commandTimeout;

    public CommandDispatcher(ServerAdapter adapter, FakePlayerService fakePlayers, Duration commandTimeout) {
        this.adapter = Objects.requireNonNull(adapter, "adapter");
        this.fakePlayers = Objects.requireNonNull(fakePlayers, "fakePlayers");
        this.commandTimeout = Objects.requireNonNull(commandTimeout, "commandTimeout");
        if (commandTimeout.isNegative() || commandTimeout.isZero()) {
            throw new IllegalArgumentException("commandTimeout must be positive: " + commandTimeout);
        }
    }

    @Override
    public Frame handle(int type, byte[] payload) {
        try {
            return switch (type) {
                case MessageType.SPAWN_FAKE_PLAYER -> spawn(payload);
                case MessageType.REMOVE_FAKE_PLAYER -> remove(payload);
                case MessageType.LIST_FAKE_PLAYERS -> list();
                case MessageType.GET_FAKE_PLAYER_BODY -> body(payload);
                case MessageType.GET_FAKE_PLAYER_INVENTORY -> inventory(payload);
                case MessageType.GET_FAKE_PLAYER_EQUIPMENT -> equipment(payload);
                default -> {
                    LOG.warn("ignoring unsupported frame type {}", MessageType.describe(type));
                    yield null;
                }
            };
        } catch (RuntimeException e) {
            LOG.error("unhandled failure while processing {}", MessageType.describe(type), e);
            return null;
        }
    }

    private Frame spawn(byte[] payload) {
        SpawnFakePlayerRequest request;
        try {
            request = SpawnFakePlayerRequest.parseFrom(payload);
        } catch (InvalidProtocolBufferException e) {
            return spawnFailure(ErrorCode.ERROR_CODE_INVALID_REQUEST, "undecodable SpawnFakePlayerRequest");
        }

        FakePlayerSpawn spawn = new FakePlayerSpawn(
                request.getName(),
                request.getX(),
                request.getY(),
                request.getZ(),
                request.getYaw(),
                request.getPitch(),
                request.getDimension(),
                request.getGameMode(),
                request.getFlying());

        if (!PlayerNames.isValid(spawn.name())) {
            return spawnFailure(ErrorCode.ERROR_CODE_INVALID_NAME, PlayerNames.RULE);
        }

        try {
            FakePlayerInfo spawned = onServerThread(() -> fakePlayers.spawn(spawn));
            return Frame.of(MessageType.SPAWN_FAKE_PLAYER_RESULT, SpawnFakePlayerResponse.newBuilder()
                    .setOk(true)
                    .setPlayer(toWire(spawned))
                    .build()
                    .toByteArray());
        } catch (FakePlayerException e) {
            LOG.debug("spawn of {} rejected: {}", spawn.name(), e.getMessage());
            return spawnFailure(e.code(), e.getMessage());
        } catch (RuntimeException e) {
            LOG.error("spawn of {} failed unexpectedly", spawn.name(), e);
            return spawnFailure(ErrorCode.ERROR_CODE_INTERNAL, "server error");
        }
    }

    private Frame remove(byte[] payload) {
        RemoveFakePlayerRequest request;
        try {
            request = RemoveFakePlayerRequest.parseFrom(payload);
        } catch (InvalidProtocolBufferException e) {
            return removeFailure(ErrorCode.ERROR_CODE_INVALID_REQUEST, "undecodable RemoveFakePlayerRequest");
        }

        String name = request.getName();
        if (!PlayerNames.isValid(name)) {
            return removeFailure(ErrorCode.ERROR_CODE_INVALID_NAME, PlayerNames.RULE);
        }

        try {
            onServerThread(() -> {
                fakePlayers.remove(name);
                return null;
            });
            return Frame.of(MessageType.REMOVE_FAKE_PLAYER_RESULT,
                    RemoveFakePlayerResponse.newBuilder().setOk(true).build().toByteArray());
        } catch (FakePlayerException e) {
            return removeFailure(e.code(), e.getMessage());
        } catch (RuntimeException e) {
            LOG.error("removal of {} failed unexpectedly", name, e);
            return removeFailure(ErrorCode.ERROR_CODE_INTERNAL, "server error");
        }
    }

    private Frame list() {
        ListFakePlayersResponse.Builder response = ListFakePlayersResponse.newBuilder();
        try {
            List<FakePlayerInfo> players = onServerThread(fakePlayers::list);
            for (FakePlayerInfo player : players) {
                response.addPlayers(toWire(player));
            }
        } catch (FakePlayerException e) {
            response.setError(e.code()).setMessage(String.valueOf(e.getMessage()));
        } catch (RuntimeException e) {
            LOG.error("listing fake players failed unexpectedly", e);
            response.setError(ErrorCode.ERROR_CODE_INTERNAL).setMessage("server error");
        }
        return Frame.of(MessageType.LIST_FAKE_PLAYERS_RESULT, response.build().toByteArray());
    }

    private Frame body(byte[] payload) {
        GetFakePlayerBodyRequest request;
        try {
            request = GetFakePlayerBodyRequest.parseFrom(payload);
        } catch (InvalidProtocolBufferException e) {
            return bodyFailure(ErrorCode.ERROR_CODE_INVALID_REQUEST, "undecodable GetFakePlayerBodyRequest");
        }

        String name = request.getName();
        if (!PlayerNames.isValid(name)) {
            return bodyFailure(ErrorCode.ERROR_CODE_INVALID_NAME, PlayerNames.RULE);
        }

        try {
            FakePlayerBody body = onServerThread(() -> fakePlayers.body(name));
            return Frame.of(MessageType.GET_FAKE_PLAYER_BODY_RESULT, GetFakePlayerBodyResponse.newBuilder()
                    .setOk(true)
                    .setBody(toWire(body))
                    .build()
                    .toByteArray());
        } catch (FakePlayerException e) {
            return bodyFailure(e.code(), e.getMessage());
        } catch (RuntimeException e) {
            LOG.error("body query for {} failed unexpectedly", name, e);
            return bodyFailure(ErrorCode.ERROR_CODE_INTERNAL, "server error");
        }
    }

    private Frame inventory(byte[] payload) {
        GetFakePlayerInventoryRequest request;
        try {
            request = GetFakePlayerInventoryRequest.parseFrom(payload);
        } catch (InvalidProtocolBufferException e) {
            return inventoryFailure(ErrorCode.ERROR_CODE_INVALID_REQUEST, "undecodable GetFakePlayerInventoryRequest");
        }

        String name = request.getName();
        if (!PlayerNames.isValid(name)) {
            return inventoryFailure(ErrorCode.ERROR_CODE_INVALID_NAME, PlayerNames.RULE);
        }

        try {
            FakePlayerInventory inventory = onServerThread(() -> fakePlayers.inventory(name));
            return Frame.of(MessageType.GET_FAKE_PLAYER_INVENTORY_RESULT, GetFakePlayerInventoryResponse.newBuilder()
                    .setOk(true)
                    .setInventory(toWire(inventory))
                    .build()
                    .toByteArray());
        } catch (FakePlayerException e) {
            return inventoryFailure(e.code(), e.getMessage());
        } catch (RuntimeException e) {
            LOG.error("inventory query for {} failed unexpectedly", name, e);
            return inventoryFailure(ErrorCode.ERROR_CODE_INTERNAL, "server error");
        }
    }

    private Frame equipment(byte[] payload) {
        GetFakePlayerEquipmentRequest request;
        try {
            request = GetFakePlayerEquipmentRequest.parseFrom(payload);
        } catch (InvalidProtocolBufferException e) {
            return equipmentFailure(ErrorCode.ERROR_CODE_INVALID_REQUEST, "undecodable GetFakePlayerEquipmentRequest");
        }

        String name = request.getName();
        if (!PlayerNames.isValid(name)) {
            return equipmentFailure(ErrorCode.ERROR_CODE_INVALID_NAME, PlayerNames.RULE);
        }

        try {
            FakePlayerEquipment equipment = onServerThread(() -> fakePlayers.equipment(name));
            return Frame.of(MessageType.GET_FAKE_PLAYER_EQUIPMENT_RESULT, GetFakePlayerEquipmentResponse.newBuilder()
                    .setOk(true)
                    .setEquipment(toWire(equipment))
                    .build()
                    .toByteArray());
        } catch (FakePlayerException e) {
            return equipmentFailure(e.code(), e.getMessage());
        } catch (RuntimeException e) {
            LOG.error("equipment query for {} failed unexpectedly", name, e);
            return equipmentFailure(ErrorCode.ERROR_CODE_INTERNAL, "server error");
        }
    }

    /**
     * Run {@code operation} on the MC server thread and wait for its result.
     */
    private <T> T onServerThread(Callable<T> operation) throws FakePlayerException {
        CompletableFuture<T> result = new CompletableFuture<>();
        try {
            adapter.executeOnServerThread(() -> {
                try {
                    result.complete(operation.call());
                } catch (Exception e) {
                    result.completeExceptionally(e);
                }
            });
        } catch (RuntimeException e) {
            throw new FakePlayerException(ErrorCode.ERROR_CODE_INTERNAL,
                    "could not schedule the command on the server thread", e);
        }

        try {
            return result.get(Math.max(1L, commandTimeout.toMillis()), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new FakePlayerException(ErrorCode.ERROR_CODE_TIMEOUT, "the server thread did not respond in time");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new FakePlayerException(ErrorCode.ERROR_CODE_INTERNAL, "interrupted while waiting for the server thread");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof FakePlayerException rejection) {
                throw rejection;
            }
            throw new FakePlayerException(ErrorCode.ERROR_CODE_INTERNAL,
                    cause == null ? "server thread failed" : String.valueOf(cause.getMessage()));
        }
    }

    private static Frame spawnFailure(ErrorCode code, String message) {
        return Frame.of(MessageType.SPAWN_FAKE_PLAYER_RESULT, SpawnFakePlayerResponse.newBuilder()
                .setOk(false)
                .setError(code)
                .setMessage(message == null ? "" : message)
                .build()
                .toByteArray());
    }

    private static Frame removeFailure(ErrorCode code, String message) {
        return Frame.of(MessageType.REMOVE_FAKE_PLAYER_RESULT, RemoveFakePlayerResponse.newBuilder()
                .setOk(false)
                .setError(code)
                .setMessage(message == null ? "" : message)
                .build()
                .toByteArray());
    }

    private static Frame bodyFailure(ErrorCode code, String message) {
        return Frame.of(MessageType.GET_FAKE_PLAYER_BODY_RESULT, GetFakePlayerBodyResponse.newBuilder()
                .setOk(false)
                .setError(code)
                .setMessage(message == null ? "" : message)
                .build()
                .toByteArray());
    }

    /**
     * The generated wire message shares its simple name with the core record, so it is
     * referenced by its fully qualified name here.
     */
    private static dev.litmus.server.core.protocol.FakePlayerBody toWire(FakePlayerBody body) {
        return dev.litmus.server.core.protocol.FakePlayerBody.newBuilder()
                .setName(body.name())
                .setUuid(body.uuid())
                .setDimension(body.dimension())
                .setX(body.x())
                .setY(body.y())
                .setZ(body.z())
                .setYaw(body.yaw())
                .setPitch(body.pitch())
                .setGameMode(body.gameMode())
                .setFlying(body.flying())
                .setHealth(body.health())
                .setFoodLevel(body.foodLevel())
                .setAir(body.air())
                .build();
    }

    private static Frame inventoryFailure(ErrorCode code, String message) {
        return Frame.of(MessageType.GET_FAKE_PLAYER_INVENTORY_RESULT, GetFakePlayerInventoryResponse.newBuilder()
                .setOk(false)
                .setError(code)
                .setMessage(message == null ? "" : message)
                .build()
                .toByteArray());
    }

    private static Frame equipmentFailure(ErrorCode code, String message) {
        return Frame.of(MessageType.GET_FAKE_PLAYER_EQUIPMENT_RESULT, GetFakePlayerEquipmentResponse.newBuilder()
                .setOk(false)
                .setError(code)
                .setMessage(message == null ? "" : message)
                .build()
                .toByteArray());
    }

    /**
     * The generated wire messages share their simple names with the core records, so
     * they are referenced by fully qualified names here.
     */
    private static dev.litmus.server.core.protocol.FakePlayerInventory toWire(FakePlayerInventory inventory) {
        dev.litmus.server.core.protocol.FakePlayerInventory.Builder builder =
                dev.litmus.server.core.protocol.FakePlayerInventory.newBuilder()
                        .setOffHand(toWire(inventory.offHand()));
        for (FakePlayerItem item : inventory.hotbar()) {
            builder.addHotbar(toWire(item));
        }
        for (FakePlayerInventorySlot slot : inventory.others()) {
            builder.addOthers(toWire(slot));
        }
        return builder.build();
    }

    private static InventorySlot toWire(FakePlayerInventorySlot slot) {
        return InventorySlot.newBuilder()
                .setSlot(slot.slot())
                .setItem(toWire(slot.item()))
                .build();
    }

    private static dev.litmus.server.core.protocol.FakePlayerEquipment toWire(FakePlayerEquipment equipment) {
        return dev.litmus.server.core.protocol.FakePlayerEquipment.newBuilder()
                .setHead(toWire(equipment.head()))
                .setChest(toWire(equipment.chest()))
                .setLegs(toWire(equipment.legs()))
                .setFeet(toWire(equipment.feet()))
                .build();
    }

    private static ItemStack toWire(FakePlayerItem item) {
        return ItemStack.newBuilder()
                .setItemId(item.itemId())
                .setCount(item.count())
                .setDamage(item.damage())
                .setMaxDamage(item.maxDamage())
                .build();
    }

    private static FakePlayer toWire(FakePlayerInfo player) {
        return FakePlayer.newBuilder()
                .setName(player.name())
                .setUuid(player.uuid())
                .setDimension(player.dimension())
                .setX(player.x())
                .setY(player.y())
                .setZ(player.z())
                .build();
    }
}
