package dev.litmus.server.core.spi;

import java.util.List;

/**
 * Creates and tracks Carpet-style fake players on behalf of the IPC bridge.
 *
 * <p>Every method must be invoked on the Minecraft server thread. Implementations
 * live in the platform adapter and are the only place allowed to touch world or
 * player state.</p>
 */
public interface FakePlayerService {
    /**
     * Spawn a fake player at the requested position.
     *
     * @return the spawned player as reported by the server.
     * @throws FakePlayerException if the request is rejected; {@link FakePlayerException#code()}
     *                             carries the reason reported back to the client.
     */
    FakePlayerInfo spawn(FakePlayerSpawn request) throws FakePlayerException;

    /**
     * Read the current physical state of one connected fake player.
     *
     * @throws FakePlayerException with {@code ERROR_CODE_PLAYER_NOT_FOUND} when no fake
     *                             player with that name is connected.
     */
    FakePlayerBody body(String name) throws FakePlayerException;

    /**
     * Read the inventory of one connected fake player.
     *
     * <p>The off hand and hotbar are fixed lists, empty slots included, and the main
     * inventory is compacted; see {@link FakePlayerInventory}.</p>
     *
     * @throws FakePlayerException with {@code ERROR_CODE_PLAYER_NOT_FOUND} when no fake
     *                             player with that name is connected.
     */
    FakePlayerInventory inventory(String name) throws FakePlayerException;

    /**
     * Read the armour currently worn by one connected fake player.
     *
     * @throws FakePlayerException with {@code ERROR_CODE_PLAYER_NOT_FOUND} when no fake
     *                             player with that name is connected.
     */
    FakePlayerEquipment equipment(String name) throws FakePlayerException;

    /**
     * Remove a fake player previously spawned through this service.
     *
     * @throws FakePlayerException with {@code ERROR_CODE_PLAYER_NOT_FOUND} when no such
     *                             fake player is connected.
     */
    void remove(String name) throws FakePlayerException;

    /**
     * @return every fake player currently connected, in server order.
     */
    List<FakePlayerInfo> list();
}
