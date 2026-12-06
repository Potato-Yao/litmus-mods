package dev.litmus.server.core.auth;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AuthPolicyTest {
    @Test
    void rejectsBlankTokenAtConstruction() {
        assertThrows(IllegalArgumentException.class, () -> new AuthPolicy(""));
        assertThrows(IllegalArgumentException.class, () -> new AuthPolicy("   "));
    }

    @Test
    void verifiesMatchingTokenOnly() {
        AuthPolicy policy = new AuthPolicy("super-secret-token");
        assertTrue(policy.verify("super-secret-token"));
        assertFalse(policy.verify("super-secret-toke"));
        assertFalse(policy.verify("super-secret-token2"));
        assertFalse(policy.verify(""));
        assertFalse(policy.verify(null));
    }
}
