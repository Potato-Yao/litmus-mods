package dev.litmus.server.core.spi;

import dev.litmus.server.protocol.v1.PaletteSync;
import dev.litmus.server.protocol.v1.TickControlRequest;
import dev.litmus.server.protocol.v1.TickControlResponse;

import java.util.List;

/**
 * Platform-agnostic server metadata and tick-control SPI implemented by the Fabric adapter.
 */
public interface ServerAdapter {
    String serverVersion();

    String mcVersion();

    float targetTps();

    long currentTick();

    List<String> dimensionIds();

    PaletteSync paletteSync();

    TickControlResponse controlTick(TickControlRequest request);
}
