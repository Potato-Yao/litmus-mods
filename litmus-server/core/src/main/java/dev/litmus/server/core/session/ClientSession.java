package dev.litmus.server.core.session;

import dev.litmus.server.core.protocol.Frame;
import dev.litmus.server.core.spi.ChunkSectionKey;
import dev.litmus.server.protocol.v1.ObservationProfile;

import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Per-connection session state, bot subscriptions, chunk deduplication, and backpressure control.
 */
public final class ClientSession {
    private final long sessionId;
    private final FrameSink sink;
    private final int maxPendingReliableFrames;

    private final AtomicBoolean authenticated = new AtomicBoolean(false);
    private volatile boolean supportsLz4;
    private volatile boolean supportsShm;
    private volatile String clientName = "";

    private final ConcurrentHashMap<Integer, ObservationProfile> subscriptions = new ConcurrentHashMap<>();
    private final Set<ChunkSectionKey> sentChunkSections = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<Integer, Long> lastInventoryHashes = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, Frame> coalescedTickStates = new ConcurrentHashMap<>();
    private final AtomicInteger nonWritableDrops = new AtomicInteger(0);

    public ClientSession(long sessionId, FrameSink sink, int maxPendingReliableFrames) {
        this.sessionId = sessionId;
        this.sink = sink;
        this.maxPendingReliableFrames = maxPendingReliableFrames;
    }

    public long sessionId() {
        return sessionId;
    }

    public boolean isAuthenticated() {
        return authenticated.get();
    }

    public boolean markAuthenticated(boolean supportsLz4, String clientName) {
        return markAuthenticated(supportsLz4, false, clientName);
    }

    public boolean markAuthenticated(boolean supportsLz4, boolean supportsShm, String clientName) {
        this.supportsLz4 = supportsLz4;
        this.supportsShm = supportsShm;
        this.clientName = clientName != null ? clientName : "";
        return authenticated.compareAndSet(false, true);
    }

    public boolean supportsLz4() {
        return supportsLz4;
    }

    public boolean supportsShm() {
        return supportsShm;
    }

    public String clientName() {
        return clientName;
    }

    public boolean isOpen() {
        return sink.isOpen();
    }

    public void setSubscription(int botId, ObservationProfile profile) {
        ObservationProfile normalized = normalizeProfile(botId, profile);
        subscriptions.put(botId, normalized);
    }

    public void removeSubscription(int botId) {
        subscriptions.remove(botId);
        lastInventoryHashes.remove(botId);
        coalescedTickStates.remove(botId);
    }

    public Map<Integer, ObservationProfile> subscriptions() {
        return Collections.unmodifiableMap(subscriptions);
    }

    public boolean isSubscribed(int botId) {
        return subscriptions.containsKey(botId);
    }

    public boolean markChunkSectionSent(ChunkSectionKey key) {
        return sentChunkSections.add(key);
    }

    public void evictChunk(String dimension, int chunkX, int chunkZ) {
        if (sentChunkSections.isEmpty()) {
            return;
        }
        sentChunkSections.removeIf(k ->
                k.chunkX() == chunkX && k.chunkZ() == chunkZ && k.dimension().equals(dimension));
    }

    public long lastInventoryHash(int botId) {
        return lastInventoryHashes.getOrDefault(botId, 0L);
    }

    public void updateInventoryHash(int botId, long hash) {
        lastInventoryHashes.put(botId, hash);
    }

    /**
     * Sends a reliable frame (auth, RPC reply, events, block deltas). Closes slow connections if backed up.
     */
    public void sendReliable(Frame frame) {
        if (!sink.isOpen()) {
            return;
        }
        if (!sink.isWritable()) {
            int drops = nonWritableDrops.incrementAndGet();
            if (drops > maxPendingReliableFrames) {
                sink.close();
                return;
            }
        } else {
            nonWritableDrops.set(0);
        }
        sink.writeAndFlush(frame, supportsLz4);
    }

    /**
     * Sends high-frequency {@code BOT_TICK_STATE}. If the socket is saturated, coalesces by {@code botId}
     * so the caller always receives the newest tick rather than queuing stale frames.
     */
    public void sendBestEffortTickState(int botId, Frame frame) {
        if (!sink.isOpen()) {
            return;
        }
        if (!sink.isWritable()) {
            coalescedTickStates.put(botId, frame);
            return;
        }
        coalescedTickStates.remove(botId);
        sink.writeAndFlush(frame, supportsLz4);
    }

    /**
     * Flushes any coalesced {@code BOT_TICK_STATE} frames once the socket becomes writable again.
     */
    public void onWritabilityChanged() {
        if (!sink.isOpen() || !sink.isWritable()) {
            return;
        }
        nonWritableDrops.set(0);
        for (Map.Entry<Integer, Frame> entry : coalescedTickStates.entrySet()) {
            if (!sink.isWritable()) {
                break;
            }
            Frame frame = coalescedTickStates.remove(entry.getKey());
            if (frame != null) {
                sink.writeAndFlush(frame, supportsLz4);
            }
        }
    }

    public void close() {
        sink.close();
    }

    public static ObservationProfile defaultProfile(int botId) {
        return ObservationProfile.newBuilder()
                .setBotId(botId)
                .setTickStride(1)
                .setChunkRadius(2)
                .setEntityRadius(32.0f)
                .setIncludeLight(true)
                .setIncludeInventory(true)
                .setIncludeRaycast(true)
                .setSemanticMaskOnly(false)
                .build();
    }

    private static ObservationProfile normalizeProfile(int botId, ObservationProfile profile) {
        ObservationProfile.Builder builder = profile.toBuilder().setBotId(botId);
        if (builder.getTickStride() <= 0) {
            builder.setTickStride(1);
        }
        if (builder.getChunkRadius() > 16) {
            builder.setChunkRadius(16);
        }
        if (builder.getEntityRadius() < 0) {
            builder.setEntityRadius(0);
        }
        return builder.build();
    }
}
