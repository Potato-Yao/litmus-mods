package dev.litmus.server.core.net;

import java.io.IOException;

/**
 * Raised when a peer violates the litmus frame or session protocol.
 *
 * <p>Callers should treat this as fatal for the affected connection: the stream can
 * no longer be trusted to be aligned with frame boundaries.</p>
 */
public class ProtocolException extends IOException {
    public ProtocolException(String message) {
        super(message);
    }

    public ProtocolException(String message, Throwable cause) {
        super(message, cause);
    }
}
