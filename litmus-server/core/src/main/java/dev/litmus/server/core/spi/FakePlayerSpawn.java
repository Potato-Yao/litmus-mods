package dev.litmus.server.core.spi;

import java.util.Locale;

/**
 * A request to spawn one fake player, expressed without any Minecraft types.
 *
 * @param name      player name, see {@link PlayerNames}
 * @param x         world X coordinate
 * @param y         world Y coordinate
 * @param z         world Z coordinate
 * @param yaw       body yaw in degrees
 * @param pitch     head pitch in degrees
 * @param dimension fully qualified dimension key, defaults to {@value #DEFAULT_DIMENSION}
 * @param gameMode  lowercase game mode name, defaults to {@value #DEFAULT_GAME_MODE}
 * @param flying    whether the fake player starts flying
 */
public record FakePlayerSpawn(String name,
                              double x,
                              double y,
                              double z,
                              double yaw,
                              double pitch,
                              String dimension,
                              String gameMode,
                              boolean flying) {
    public static final String DEFAULT_DIMENSION = "minecraft:overworld";
    public static final String DEFAULT_GAME_MODE = "survival";

    public FakePlayerSpawn {
        name = name == null ? "" : name;
        dimension = dimension == null || dimension.isBlank() ? DEFAULT_DIMENSION : dimension.trim();
        gameMode = gameMode == null || gameMode.isBlank() ? DEFAULT_GAME_MODE : gameMode.trim().toLowerCase(Locale.ROOT);
    }
}
