package dev.litmus.server.core.spi;

import dev.litmus.server.core.protocol.ErrorCode;

import java.util.Objects;

/**
 * Rejection raised by a {@link FakePlayerService}, carrying the code reported to the client.
 */
public final class FakePlayerException extends Exception {
    private final ErrorCode code;

    public FakePlayerException(ErrorCode code, String message) {
        super(message);
        this.code = Objects.requireNonNull(code, "code");
    }

    public FakePlayerException(ErrorCode code, String message, Throwable cause) {
        super(message, cause);
        this.code = Objects.requireNonNull(code, "code");
    }

    /**
     * @return the protocol-level reason, never {@code ERROR_CODE_UNSPECIFIED}.
     */
    public ErrorCode code() {
        return code;
    }
}
