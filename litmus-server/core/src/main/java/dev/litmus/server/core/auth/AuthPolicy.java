package dev.litmus.server.core.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Objects;

/**
 * Constant-time token verification policy for UDS/IPC handshakes.
 */
public final class AuthPolicy {
    private final byte[] expectedTokenBytes;

    public AuthPolicy(String expectedToken) {
        Objects.requireNonNull(expectedToken, "expectedToken");
        if (expectedToken.isBlank()) {
            throw new IllegalArgumentException("Auth token must not be blank");
        }
        this.expectedTokenBytes = expectedToken.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Verifies {@code candidateToken} in constant time using {@link MessageDigest#isEqual}.
     */
    public boolean verify(String candidateToken) {
        if (candidateToken == null || candidateToken.isEmpty()) {
            return false;
        }
        byte[] candidateBytes = candidateToken.getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(expectedTokenBytes, candidateBytes);
    }
}
