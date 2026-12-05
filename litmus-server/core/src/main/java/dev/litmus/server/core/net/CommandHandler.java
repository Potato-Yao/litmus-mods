package dev.litmus.server.core.net;

/**
 * Handles one authenticated command frame.
 *
 * <p>Implementations run on the connection's IO thread and must not touch server state
 * directly; they are expected to marshal onto the game thread through the platform
 * adapter.</p>
 */
@FunctionalInterface
public interface CommandHandler {
    /**
     * @param type    frame type, see {@link MessageType}
     * @param payload decoded frame payload
     * @return the reply frame to send, or {@code null} when the command has no reply.
     *         Throwing a runtime exception closes the connection.
     */
    Frame handle(int type, byte[] payload);
}
