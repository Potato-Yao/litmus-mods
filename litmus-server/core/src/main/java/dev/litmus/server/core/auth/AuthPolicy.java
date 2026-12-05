package dev.litmus.server.core.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Objects;

/**
 * Constant-time token authentication policy for litmus-server IPC connections.
 */
public final class AuthPolicy {
    private final byte[] expectedTokenBytes;

    public AuthPolicy(String expectedToken) {
        Objects.requireNonNull(expectedToken, "expectedToken");
        if (expectedToken.isEmpty()) {
            throw new IllegalArgumentException("expectedToken must not be empty");
        }
        this.expectedTokenBytes = expectedToken.getBytes(StandardCharsets.UTF_8);
    }

    public boolean verify(String candidateToken) {
        if (candidateToken == null || candidateToken.isEmpty()) {
            return false;
        }
        byte[] candidateBytes = candidateToken.getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(expectedTokenBytes, candidateBytes);
    }
}
