package dev.litmus.server.core.spi;

/**
 * Identifies a 16x16x16 chunk section within a dimension.
 */
public record ChunkSectionKey(String dimension, int chunkX, int sectionY, int chunkZ) {}
