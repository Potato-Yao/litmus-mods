package dev.litmus.server.core.net;

/**
 * One litmus IPC frame: a 9-byte header plus an opaque payload.
 *
 * <p>The payload is always stored decompressed; compression is a transport concern
 * handled by {@link FrameCodec}. The array is copied on construction, and callers must
 * not mutate the array returned by {@link #payload()}.</p>
 *
 * @param type    message type discriminator, see {@link MessageType}
 * @param flags   header flags, see {@link FrameCodec#FLAG_LZ4}
 * @param payload raw message bytes
 */
public record Frame(int type, int flags, byte[] payload) {
    public Frame {
        if (type < 0 || type > 0xFF) {
            throw new IllegalArgumentException("type must fit in one byte: " + type);
        }
        if (flags < 0 || flags > 0xFF) {
            throw new IllegalArgumentException("flags must fit in one byte: " + flags);
        }
        payload = payload == null ? new byte[0] : payload.clone();
    }

    public static Frame of(int type, byte[] payload) {
        return new Frame(type, 0, payload);
    }

    @Override
    public String toString() {
        return "Frame[type=" + MessageType.describe(type) + ", flags=" + flags + ", payload=" + payload.length + "B]";
    }
}
