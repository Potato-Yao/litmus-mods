package dev.litmus.server.core.spi;

/**
 * 1-byte semantic bitmask flags for block states.
 */
public final class SemanticFlags {
    public static final int SOLID = 1 << 0;
    public static final int LIQUID = 1 << 1;
    public static final int CLIMBABLE = 1 << 2;
    public static final int HAZARDOUS = 1 << 3;
    public static final int INTERACTABLE = 1 << 4;

    private SemanticFlags() {}
}
