package dev.litmus.server.core.protocol;

/**
 * Exception raised on framing, version, compression, or protocol violations.
 */
public class ProtocolException extends Exception {
    private final int errorCode;

    public ProtocolException(int errorCode, String message) {
        super(message);
        this.errorCode = errorCode;
    }

    public ProtocolException(int errorCode, String message, Throwable cause) {
        super(message, cause);
        this.errorCode = errorCode;
    }

    public int errorCode() {
        return errorCode;
    }
}
