package dev.litmus.server.core.protocol;

import java.util.Objects;

/**
 * Immutable representation of a Litmus binary protocol frame.
 *
 * <p>Wire layout (12-byte little-endian header):
 * <pre>
 * 0..3   payload_len (u32)
 * 4..5   msg_type    (u16)
 * 6      flags       (u8)
 * 7      version     (u8)
 * 8..11  seq_id      (u32)
 * 12..N  payload     (payload_len bytes)
 * </pre>
 */
public record Frame(
        MessageType type,
        int flags,
        int version,
        long seqId,
        byte[] payload) {

    public static final int HEADER_SIZE = 12;
    public static final int PROTOCOL_VERSION = 1;
    public static final int MAX_PAYLOAD_BYTES = 16 * 1024 * 1024; // 16 MiB

    public static final int FLAG_LZ4_COMPRESSED = 0x01;
    public static final int FLAG_IS_RESPONSE = 0x02;
    public static final int FLAG_IS_ERROR = 0x04;

    public Frame {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(payload, "payload");
        if (version < 0 || version > 0xFF) {
            throw new IllegalArgumentException("version out of u8 range: " + version);
        }
        if (flags < 0 || flags > 0xFF) {
            throw new IllegalArgumentException("flags out of u8 range: " + flags);
        }
        if (seqId < 0 || seqId > 0xFFFF_FFFFL) {
            throw new IllegalArgumentException("seqId out of u32 range: " + seqId);
        }
    }

    public static Frame request(MessageType type, long seqId, byte[] payload) {
        return new Frame(type, 0, PROTOCOL_VERSION, seqId, payload);
    }

    public static Frame response(MessageType type, long seqId, byte[] payload) {
        return new Frame(type, FLAG_IS_RESPONSE, PROTOCOL_VERSION, seqId, payload);
    }

    public static Frame error(long seqId, byte[] payload) {
        return new Frame(MessageType.ERROR, FLAG_IS_RESPONSE | FLAG_IS_ERROR, PROTOCOL_VERSION, seqId, payload);
    }

    public static Frame push(MessageType type, long seqId, byte[] payload) {
        return new Frame(type, 0, PROTOCOL_VERSION, seqId, payload);
    }

    public boolean isCompressed() {
        return (flags & FLAG_LZ4_COMPRESSED) != 0;
    }

    public boolean isResponse() {
        return (flags & FLAG_IS_RESPONSE) != 0;
    }

    public boolean isError() {
        return (flags & FLAG_IS_ERROR) != 0;
    }
}
