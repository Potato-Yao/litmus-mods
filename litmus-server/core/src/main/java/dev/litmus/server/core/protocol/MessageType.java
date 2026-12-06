package dev.litmus.server.core.protocol;

/**
 * Wire opcodes for the 12-byte Litmus binary frame header.
 */
public enum MessageType {
    // System & Auth (0x0001..0x000F)
    AUTH_REQ(0x0001),
    AUTH_OK(0x0002),
    ERROR(0x0003),
    SERVER_SHUTDOWN(0x0004),
    TICK_CONTROL_REQ(0x0005),
    TICK_CONTROL_RESP(0x0006),

    // Lifecycle & Subscriptions (0x0010..0x001F)
    BOT_SPAWN(0x0010),
    BOT_DESPAWN(0x0011),
    BOT_LIST(0x0012),
    SET_OBS_PROFILE(0x0013),

    // Control (0x0020..0x002F)
    BOT_ACTION_FRAME(0x0020),

    // Observations & Events (0x0030..0x003F)
    BOT_TICK_STATE(0x0030),
    PALETTE_SYNC(0x0031),
    CHUNK_SECTION_DATA(0x0032),
    BLOCK_DELTA_BATCH(0x0033),
    ENTITY_SNAPSHOT(0x0034),
    BOT_EVENT_BATCH(0x0035),
    SHM_SECTION_BATCH(0x0036);

    private final int code;

    MessageType(int code) {
        this.code = code;
    }

    public int code() {
        return code;
    }

    public static MessageType fromCode(int code) throws ProtocolException {
        for (MessageType type : values()) {
            if (type.code == code) {
                return type;
            }
        }
        throw new ProtocolException(400, "Unknown message type: 0x" + Integer.toHexString(code));
    }
}
