package dev.litmus.server.core.spi;

import java.util.regex.Pattern;

/**
 * Minecraft-compatible player name rules, enforced before any server state is touched.
 */
public final class PlayerNames {
    /** Same limit Minecraft applies to account names. */
    public static final int MAX_LENGTH = 16;
    /** Human-readable form of the rule, reported to clients on rejection. */
    public static final String RULE =
            "must be 1-" + MAX_LENGTH + " characters, letters, digits or underscore only";

    private static final Pattern ALLOWED = Pattern.compile("[A-Za-z0-9_]{1," + MAX_LENGTH + "}");

    private PlayerNames() {
    }

    public static boolean isValid(String name) {
        return name != null && ALLOWED.matcher(name).matches();
    }
}
