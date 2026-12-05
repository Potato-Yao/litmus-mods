package dev.litmus.server.core.spi;

/**
 * Version-agnostic Minecraft server adapter implemented by platform modules (e.g. Fabric 1.19.x).
 */
public interface ServerAdapter {
    /**
     * @return current server tick count.
     */
    long currentTick();

    /**
     * Schedule a task to run on the Minecraft server main thread.
     */
    void executeOnServerThread(Runnable task);
}
