package dev.litmus.server.core.auth;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AuthPolicyTest {
    @Test
    void verifiesMatchingToken() {
        AuthPolicy policy = new AuthPolicy("dev-secret-token");
        assertTrue(policy.verify("dev-secret-token"));
        assertFalse(policy.verify("wrong-token"));
        assertFalse(policy.verify(""));
        assertFalse(policy.verify(null));
    }
}
