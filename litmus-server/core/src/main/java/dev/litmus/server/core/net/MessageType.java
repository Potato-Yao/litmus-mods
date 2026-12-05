package dev.litmus.server.core.net;

/**
 * Frame type discriminators for the litmus-server v1 protocol.
 *
 * <p>These values are part of the wire contract shared with external engines and
 * must match {@code litmus-server/core/src/main/proto/litmus/server/v1/server.proto}.</p>
 */
public final class MessageType {
    /** Client -> server: {@code ClientHello} with the auth token. Must be the first frame. */
    public static final int CLIENT_HELLO = 0x01;
    /** Server -> client: {@code ServerHello} with the handshake outcome. */
    public static final int SERVER_HELLO = 0x02;
    /** Client -> server: {@code SpawnFakePlayerRequest}. */
    public static final int SPAWN_FAKE_PLAYER = 0x10;
    /** Server -> client: {@code SpawnFakePlayerResponse}. */
    public static final int SPAWN_FAKE_PLAYER_RESULT = 0x11;
    /** Client -> server: {@code RemoveFakePlayerRequest}. */
    public static final int REMOVE_FAKE_PLAYER = 0x12;
    /** Server -> client: {@code RemoveFakePlayerResponse}. */
    public static final int REMOVE_FAKE_PLAYER_RESULT = 0x13;
    /** Client -> server: {@code ListFakePlayersRequest}. */
    public static final int LIST_FAKE_PLAYERS = 0x14;
    /** Server -> client: {@code ListFakePlayersResponse}. */
    public static final int LIST_FAKE_PLAYERS_RESULT = 0x15;
    /** Client -> server: {@code GetFakePlayerBodyRequest}. */
    public static final int GET_FAKE_PLAYER_BODY = 0x16;
    /** Server -> client: {@code GetFakePlayerBodyResponse}. */
    public static final int GET_FAKE_PLAYER_BODY_RESULT = 0x17;
    /** Client -> server: {@code GetFakePlayerInventoryRequest}. */
    public static final int GET_FAKE_PLAYER_INVENTORY = 0x18;
    /** Server -> client: {@code GetFakePlayerInventoryResponse}. */
    public static final int GET_FAKE_PLAYER_INVENTORY_RESULT = 0x19;
    /** Client -> server: {@code GetFakePlayerEquipmentRequest}. */
    public static final int GET_FAKE_PLAYER_EQUIPMENT = 0x1A;
    /** Server -> client: {@code GetFakePlayerEquipmentResponse}. */
    public static final int GET_FAKE_PLAYER_EQUIPMENT_RESULT = 0x1B;

    private MessageType() {
    }

    /**
     * @return a stable symbolic name for logging and diagnostics.
     */
    public static String describe(int type) {
        return switch (type) {
            case CLIENT_HELLO -> "CLIENT_HELLO";
            case SERVER_HELLO -> "SERVER_HELLO";
            case SPAWN_FAKE_PLAYER -> "SPAWN_FAKE_PLAYER";
            case SPAWN_FAKE_PLAYER_RESULT -> "SPAWN_FAKE_PLAYER_RESULT";
            case REMOVE_FAKE_PLAYER -> "REMOVE_FAKE_PLAYER";
            case REMOVE_FAKE_PLAYER_RESULT -> "REMOVE_FAKE_PLAYER_RESULT";
            case LIST_FAKE_PLAYERS -> "LIST_FAKE_PLAYERS";
            case LIST_FAKE_PLAYERS_RESULT -> "LIST_FAKE_PLAYERS_RESULT";
            case GET_FAKE_PLAYER_BODY -> "GET_FAKE_PLAYER_BODY";
            case GET_FAKE_PLAYER_BODY_RESULT -> "GET_FAKE_PLAYER_BODY_RESULT";
            case GET_FAKE_PLAYER_INVENTORY -> "GET_FAKE_PLAYER_INVENTORY";
            case GET_FAKE_PLAYER_INVENTORY_RESULT -> "GET_FAKE_PLAYER_INVENTORY_RESULT";
            case GET_FAKE_PLAYER_EQUIPMENT -> "GET_FAKE_PLAYER_EQUIPMENT";
            case GET_FAKE_PLAYER_EQUIPMENT_RESULT -> "GET_FAKE_PLAYER_EQUIPMENT_RESULT";
            default -> "UNKNOWN(0x" + Integer.toHexString(type) + ")";
        };
    }
}
