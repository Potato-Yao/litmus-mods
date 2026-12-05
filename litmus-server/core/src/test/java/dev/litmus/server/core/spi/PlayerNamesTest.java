package dev.litmus.server.core.spi;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlayerNamesTest {
    @Test
    void acceptsValidNames() {
        assertTrue(PlayerNames.isValid("bot01"));
        assertTrue(PlayerNames.isValid("Steve"));
        assertTrue(PlayerNames.isValid("_a"));
        assertTrue(PlayerNames.isValid("A".repeat(PlayerNames.MAX_LENGTH)));
    }

    @Test
    void rejectsInvalidNames() {
        assertFalse(PlayerNames.isValid(null));
        assertFalse(PlayerNames.isValid(""));
        assertFalse(PlayerNames.isValid("A".repeat(PlayerNames.MAX_LENGTH + 1)));
        assertFalse(PlayerNames.isValid("has space"));
        assertFalse(PlayerNames.isValid("h\u00e9llo"));
        assertFalse(PlayerNames.isValid("bot/slash"));
    }

    @Test
    void fillsSpawnDefaults() {
        FakePlayerSpawn spawn = new FakePlayerSpawn("bot01", 0, 64, 0, 0, 0, " ", null, false);

        assertEquals(FakePlayerSpawn.DEFAULT_DIMENSION, spawn.dimension());
        assertEquals(FakePlayerSpawn.DEFAULT_GAME_MODE, spawn.gameMode());
    }

    @Test
    void normalizesGameModeCase() {
        FakePlayerSpawn spawn = new FakePlayerSpawn("bot01", 0, 64, 0, 0, 0, "minecraft:the_nether", " CREATIVE ", true);

        assertEquals("creative", spawn.gameMode());
        assertEquals("minecraft:the_nether", spawn.dimension());
        assertTrue(spawn.flying());
    }
}
