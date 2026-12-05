package dev.litmus.server.core.spi;

import java.util.Objects;

/**
 * Snapshot of one connected fake player, expressed without any Minecraft types.
 *
 * @param name      player name
 * @param uuid      RFC 4122 text form of the player UUID
 * @param dimension fully qualified dimension key, e.g. {@code minecraft:overworld}
 * @param x         world X coordinate
 * @param y         world Y coordinate
 * @param z         world Z coordinate
 */
public record FakePlayerInfo(String name, String uuid, String dimension, double x, double y, double z) {
    public FakePlayerInfo {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(uuid, "uuid");
        Objects.requireNonNull(dimension, "dimension");
    }
}
