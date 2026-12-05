package dev.litmus.server.core.spi;

import java.util.Objects;

/**
 * Physical state of one connected fake player, expressed without any Minecraft types.
 *
 * <p>Unlike {@link FakePlayerInfo}, which is a stable identity/location snapshot used by
 * spawn and list replies, this is a live measurement: position and rotation change every
 * tick and the vitals change as the body takes damage, eats, or drowns.</p>
 *
 * @param name      player name
 * @param uuid      RFC 4122 text form of the player UUID
 * @param dimension fully qualified dimension key, e.g. {@code minecraft:overworld}
 * @param x         world X coordinate
 * @param y         world Y coordinate
 * @param z         world Z coordinate
 * @param yaw       body yaw in degrees
 * @param pitch     head pitch in degrees
 * @param gameMode  lowercase game mode name, e.g. {@code survival}
 * @param flying    whether the player is currently flying
 * @param health    current health points
 * @param foodLevel current food level, 0-20
 * @param air       remaining breath in ticks
 */
public record FakePlayerBody(String name,
                             String uuid,
                             String dimension,
                             double x,
                             double y,
                             double z,
                             double yaw,
                             double pitch,
                             String gameMode,
                             boolean flying,
                             float health,
                             int foodLevel,
                             int air) {
    public FakePlayerBody {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(uuid, "uuid");
        Objects.requireNonNull(dimension, "dimension");
        Objects.requireNonNull(gameMode, "gameMode");
    }
}
