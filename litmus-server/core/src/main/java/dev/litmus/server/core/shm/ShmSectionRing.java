package dev.litmus.server.core.shm;

import dev.litmus.server.protocol.v1.ShmArenaInfo;

import java.io.Closeable;
import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Shared persistent Structure-of-Arrays (SoA) chunk-section slab in shared memory.
 *
 * <p>Binary layout ({@code LITMUSS1}, version 1, all little-endian, page-aligned planes):
 * <ul>
 *   <li>{@code [0 .. 4096)}: {@code ArenaHeader} (magic, version, slotCount, strides, offsets,
 *       monotonic {@code write_seq}, {@code palette_hash}, and SoA plane offsets)</li>
 *   <li>{@code [metaOffset .. masksOffset)}: {@code SlotMeta[slotCount]} (64 bytes/slot, seqlock {@code gen} at +0)</li>
 *   <li>{@code [masksOffset .. stateIdsOffset)}: hot {@code MasksPlane[slotCount]} (4,096 B/slot)</li>
 *   <li>{@code [stateIdsOffset .. skyLightOffset)}: cold {@code StateIdsPlane[slotCount]} (8,192 B/slot, LE u16)</li>
 *   <li>{@code [skyLightOffset .. blockLightOffset)}: cold {@code SkyLightPlane[slotCount]} (2,048 B/slot, nibbles)</li>
 *   <li>{@code [blockLightOffset .. end)}: cold {@code BlockLightPlane[slotCount]} (2,048 B/slot, nibbles)</li>
 * </ul>
 *
 * <p>Single-writer (Minecraft server main thread). Active sections own a persistent {@code slotIndex}
 * shared across all bots, receive in-place block patches via {@link #patchBlock}, and are recycled
 * only after chunk unload plus a grace period ({@link #DEFAULT_GRACE_TICKS}) so lock-free zero-copy
 * readers never observe a recycled slot mid-frame.
 */
public final class ShmSectionRing implements Closeable {
    public static final long MAGIC = 0x315353554D54494CL; // "LITMUSS1" little-endian
    public static final int VERSION = 1;
    public static final int HEADER_SIZE = 4096;
    public static final int META_STRIDE = 64;
    public static final int SLOT_STRIDE = 16384;

    public static final int MASK_PLANE_BYTES = 4096;
    public static final int STATE_ID_PLANE_BYTES = 8192;
    public static final int LIGHT_PLANE_BYTES = 2048;

    public static final int FLAG_EMPTY = 1;
    public static final int FLAG_HAS_LIGHT = 1 << 1;
    public static final int FLAG_UNMAPPED = 1 << 2;

    public static final long DEFAULT_GRACE_TICKS = 5L;

    private static final int HEADER_WRITE_SEQ_OFFSET = 40;
    private static final int HEADER_PALETTE_HASH_OFFSET = 48;
    private static final int HEADER_MASKS_OFFSET = 56;
    private static final int HEADER_STATE_IDS_OFFSET = 64;
    private static final int HEADER_SKY_LIGHT_OFFSET = 72;
    private static final int HEADER_BLOCK_LIGHT_OFFSET = 80;

    private static final VarHandle LONG_VIEW =
            MethodHandles.byteBufferViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle INT_VIEW =
            MethodHandles.byteBufferViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle SHORT_VIEW =
            MethodHandles.byteBufferViewVarHandle(short[].class, ByteOrder.LITTLE_ENDIAN);

    private static final byte[] ZERO_LIGHT = new byte[LIGHT_PLANE_BYTES];

    public record SectionCoord(int dimId, int chunkX, int sectionY, int chunkZ) {}

    public record PublishedSlot(
            int slotIndex,
            long dataOffset,
            int dataSize,
            long generation,
            int flags) {}

    public record UnmappedSlot(
            int dimId,
            int chunkX,
            int sectionY,
            int chunkZ,
            int slotIndex,
            long generation) {}

    private record PendingFree(int slotIndex, long readyTick) {}

    private final Path path;
    private final int slotCount;
    private final long metaOffset;
    private final long masksOffset;
    private final long stateIdsOffset;
    private final long skyLightOffset;
    private final long blockLightOffset;
    private final long totalBytes;
    private final FileChannel channel;
    private final MappedByteBuffer buffer;
    private final boolean deleteOnClose;
    private final long graceTicks;

    private final Map<SectionCoord, PublishedSlot> activeSlots = new HashMap<>();
    private final ArrayDeque<Integer> freeSlots;
    private final ArrayDeque<PendingFree> graceQueue = new ArrayDeque<>();

    private long writeSeq = 0L;
    private boolean closed = false;

    public ShmSectionRing(Path path, int slotCount, boolean deleteOnClose) throws IOException {
        this(path, slotCount, deleteOnClose, DEFAULT_GRACE_TICKS);
    }

    public ShmSectionRing(Path path, int slotCount, boolean deleteOnClose, long graceTicks) throws IOException {
        Objects.requireNonNull(path, "path");
        if (slotCount <= 0 || (slotCount & (slotCount - 1)) != 0) {
            throw new IllegalArgumentException("slotCount must be a positive power of two, got: " + slotCount);
        }
        if (graceTicks < 0L) {
            throw new IllegalArgumentException("graceTicks must be non-negative, got: " + graceTicks);
        }
        this.path = path;
        this.slotCount = slotCount;
        this.graceTicks = graceTicks;
        this.metaOffset = HEADER_SIZE;
        this.masksOffset = alignUp(this.metaOffset + (long) slotCount * META_STRIDE, HEADER_SIZE);
        this.stateIdsOffset = this.masksOffset + (long) slotCount * MASK_PLANE_BYTES;
        this.skyLightOffset = this.stateIdsOffset + (long) slotCount * STATE_ID_PLANE_BYTES;
        this.blockLightOffset = this.skyLightOffset + (long) slotCount * LIGHT_PLANE_BYTES;
        this.totalBytes = this.blockLightOffset + (long) slotCount * LIGHT_PLANE_BYTES;
        if (this.totalBytes > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("SHM arena exceeds 2 GiB MappedByteBuffer limit: " + this.totalBytes);
        }
        this.deleteOnClose = deleteOnClose;

        this.freeSlots = new ArrayDeque<>(slotCount);
        for (int i = 0; i < slotCount; i++) {
            this.freeSlots.addLast(i);
        }

        if (path.getParent() != null) {
            Files.createDirectories(path.getParent());
        }
        this.channel = FileChannel.open(
                path,
                StandardOpenOption.CREATE,
                StandardOpenOption.READ,
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING);
        try {
            this.channel.truncate(this.totalBytes);
            this.buffer = this.channel.map(FileChannel.MapMode.READ_WRITE, 0, this.totalBytes);
            this.buffer.order(ByteOrder.LITTLE_ENDIAN);
            writeHeader();
        } catch (IOException | RuntimeException e) {
            this.channel.close();
            throw e;
        }
    }

    private void writeHeader() {
        buffer.putLong(0, MAGIC);
        buffer.putInt(8, VERSION);
        buffer.putInt(12, slotCount);
        buffer.putInt(16, SLOT_STRIDE);
        buffer.putInt(20, META_STRIDE);
        buffer.putLong(24, metaOffset);
        buffer.putLong(32, masksOffset);
        LONG_VIEW.setRelease(buffer, HEADER_WRITE_SEQ_OFFSET, 0L);
        LONG_VIEW.setRelease(buffer, HEADER_PALETTE_HASH_OFFSET, 0L);
        buffer.putLong(HEADER_MASKS_OFFSET, masksOffset);
        buffer.putLong(HEADER_STATE_IDS_OFFSET, stateIdsOffset);
        buffer.putLong(HEADER_SKY_LIGHT_OFFSET, skyLightOffset);
        buffer.putLong(HEADER_BLOCK_LIGHT_OFFSET, blockLightOffset);
    }

    public void setPaletteHash(long paletteHash) {
        if (!closed) {
            LONG_VIEW.setRelease(buffer, HEADER_PALETTE_HASH_OFFSET, paletteHash);
        }
    }

    /**
     * Returns the already-mapped persistent slot for {@code (dimId, chunkX, sectionY, chunkZ)},
     * or {@code null} if not currently mapped in SHM.
     */
    public PublishedSlot getActiveSlot(int dimId, int chunkX, int sectionY, int chunkZ) {
        return activeSlots.get(new SectionCoord(dimId, chunkX, sectionY, chunkZ));
    }

    /**
     * Allocates (or updates in-place) a persistent SoA slot for the given chunk section.
     * Returns {@code null} if the slab has no free slots available.
     * Must be called from the single writer thread (Minecraft server main thread).
     */
    public PublishedSlot publishSection(
            int dimId,
            int chunkX,
            int sectionY,
            int chunkZ,
            int flags,
            short nonEmptyCount,
            byte[] masks4096,
            byte[] stateIdsLe8192,
            byte[] skyLight2048,
            byte[] blockLight2048) {
        if (closed) {
            throw new IllegalStateException("ShmSectionRing is closed");
        }
        if (masks4096.length != MASK_PLANE_BYTES) {
            throw new IllegalArgumentException("masks4096 length must be " + MASK_PLANE_BYTES);
        }
        if (stateIdsLe8192.length != STATE_ID_PLANE_BYTES) {
            throw new IllegalArgumentException("stateIdsLe8192 length must be " + STATE_ID_PLANE_BYTES);
        }

        SectionCoord coord = new SectionCoord(dimId, chunkX, sectionY, chunkZ);
        PublishedSlot existing = activeSlots.get(coord);
        int slot;
        if (existing != null) {
            slot = existing.slotIndex();
        } else {
            Integer allocated = freeSlots.pollFirst();
            if (allocated == null) {
                return null;
            }
            slot = allocated;
        }

        int metaPos = (int) (metaOffset + (long) slot * META_STRIDE);
        long prevGen = (long) LONG_VIEW.getOpaque(buffer, metaPos);
        long writingGen = (prevGen & 1L) == 0L ? prevGen + 1L : prevGen;
        long publishedGen = writingGen + 1L;

        // 1. Mark slot as odd (writing) before mutating metadata or SoA planes
        LONG_VIEW.setRelease(buffer, metaPos, writingGen);

        // 2. Write 64-byte SlotMeta
        buffer.putInt(metaPos + 8, dimId);
        buffer.putInt(metaPos + 12, chunkX);
        buffer.putInt(metaPos + 16, sectionY);
        buffer.putInt(metaPos + 20, chunkZ);
        INT_VIEW.setRelease(buffer, metaPos + 24, flags & ~FLAG_UNMAPPED);
        SHORT_VIEW.setRelease(buffer, metaPos + 28, nonEmptyCount);

        // 3. Bulk-write each SoA plane at its slot offset
        long slotMasksOffset = masksOffset + (long) slot * MASK_PLANE_BYTES;
        buffer.position((int) slotMasksOffset);
        buffer.put(masks4096, 0, MASK_PLANE_BYTES);

        long slotStateIdsOffset = stateIdsOffset + (long) slot * STATE_ID_PLANE_BYTES;
        buffer.position((int) slotStateIdsOffset);
        buffer.put(stateIdsLe8192, 0, STATE_ID_PLANE_BYTES);

        long slotSkyOffset = skyLightOffset + (long) slot * LIGHT_PLANE_BYTES;
        buffer.position((int) slotSkyOffset);
        if (skyLight2048 != null && skyLight2048.length == LIGHT_PLANE_BYTES) {
            buffer.put(skyLight2048, 0, LIGHT_PLANE_BYTES);
        } else {
            buffer.put(ZERO_LIGHT, 0, LIGHT_PLANE_BYTES);
        }

        long slotBlockOffset = blockLightOffset + (long) slot * LIGHT_PLANE_BYTES;
        buffer.position((int) slotBlockOffset);
        if (blockLight2048 != null && blockLight2048.length == LIGHT_PLANE_BYTES) {
            buffer.put(blockLight2048, 0, LIGHT_PLANE_BYTES);
        } else {
            buffer.put(ZERO_LIGHT, 0, LIGHT_PLANE_BYTES);
        }

        // 4. Publish even generation and advance writeSeq
        LONG_VIEW.setRelease(buffer, metaPos, publishedGen);
        writeSeq++;
        LONG_VIEW.setRelease(buffer, HEADER_WRITE_SEQ_OFFSET, writeSeq);

        PublishedSlot published = new PublishedSlot(
                slot, slotMasksOffset, MASK_PLANE_BYTES, publishedGen, flags & ~FLAG_UNMAPPED);
        activeSlots.put(coord, published);
        return published;
    }

    /**
     * Patches a single block in-place inside an active SHM slot.
     *
     * <p>Writes {@code stateId} (release) before {@code semanticMask} (release) so lock-free readers
     * that observe a non-empty mask see the corresponding state ID.
     *
     * @return {@code true} if the section is mapped in SHM and was patched, {@code false} otherwise.
     */
    public boolean patchBlock(
            int dimId,
            int blockX,
            int blockY,
            int blockZ,
            int stateId,
            int semanticMask) {
        if (closed) {
            return false;
        }
        int chunkX = blockX >> 4;
        int sectionY = blockY >> 4;
        int chunkZ = blockZ >> 4;
        PublishedSlot active = activeSlots.get(new SectionCoord(dimId, chunkX, sectionY, chunkZ));
        if (active == null) {
            return false;
        }

        int slot = active.slotIndex();
        int idx = ((blockY & 15) << 8) | ((blockZ & 15) << 4) | (blockX & 15);
        int statePos = (int) (stateIdsOffset + (long) slot * STATE_ID_PLANE_BYTES + (long) idx * 2L);
        int maskPos = (int) (masksOffset + (long) slot * MASK_PLANE_BYTES + idx);
        int metaPos = (int) (metaOffset + (long) slot * META_STRIDE);

        int prevStateId = Short.toUnsignedInt((short) SHORT_VIEW.getOpaque(buffer, statePos));
        int nextStateId = stateId & 0xFFFF;

        // Write cold stateId first, then hot mask, then update non_empty_count
        SHORT_VIEW.setRelease(buffer, statePos, (short) nextStateId);
        buffer.put(maskPos, (byte) (semanticMask & 0xFF));

        int nonEmpty = Short.toUnsignedInt((short) SHORT_VIEW.getOpaque(buffer, metaPos + 28));
        if (prevStateId == 0 && nextStateId != 0) {
            nonEmpty = Math.min(MASK_PLANE_BYTES, nonEmpty + 1);
            SHORT_VIEW.setRelease(buffer, metaPos + 28, (short) nonEmpty);
        } else if (prevStateId != 0 && nextStateId == 0) {
            nonEmpty = Math.max(0, nonEmpty - 1);
            SHORT_VIEW.setRelease(buffer, metaPos + 28, (short) nonEmpty);
        }

        writeSeq++;
        LONG_VIEW.setRelease(buffer, HEADER_WRITE_SEQ_OFFSET, writeSeq);
        return true;
    }

    /**
     * Unmaps all sections belonging to {@code (dimId, chunkX, chunkZ)} and queues their slots
     * for reclamation after {@link #graceTicks} server ticks.
     */
    public List<UnmappedSlot> unmapChunk(int dimId, int chunkX, int chunkZ, long serverTick) {
        if (closed || activeSlots.isEmpty()) {
            return List.of();
        }
        List<UnmappedSlot> unmapped = new ArrayList<>();
        Iterator<Map.Entry<SectionCoord, PublishedSlot>> it = activeSlots.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<SectionCoord, PublishedSlot> entry = it.next();
            SectionCoord coord = entry.getKey();
            if (coord.dimId() == dimId && coord.chunkX() == chunkX && coord.chunkZ() == chunkZ) {
                PublishedSlot slot = entry.getValue();
                int metaPos = (int) (metaOffset + (long) slot.slotIndex() * META_STRIDE);
                int prevFlags = (int) INT_VIEW.getOpaque(buffer, metaPos + 24);
                INT_VIEW.setRelease(buffer, metaPos + 24, prevFlags | FLAG_UNMAPPED);

                // Advance generation to odd so readers checking slot liveness immediately see unmapped
                long prevGen = (long) LONG_VIEW.getOpaque(buffer, metaPos);
                long retiredGen = (prevGen & 1L) == 0L ? prevGen + 1L : prevGen;
                LONG_VIEW.setRelease(buffer, metaPos, retiredGen);

                graceQueue.addLast(new PendingFree(slot.slotIndex(), serverTick + graceTicks));
                unmapped.add(new UnmappedSlot(
                        coord.dimId(),
                        coord.chunkX(),
                        coord.sectionY(),
                        coord.chunkZ(),
                        slot.slotIndex(),
                        retiredGen));
                it.remove();
            }
        }
        if (!unmapped.isEmpty()) {
            writeSeq++;
            LONG_VIEW.setRelease(buffer, HEADER_WRITE_SEQ_OFFSET, writeSeq);
        }
        return unmapped;
    }

    /**
     * Returns slots whose grace window has elapsed back to the free-list.
     * Must be called once per tick from the server main thread.
     */
    public int reclaimRetiredSlots(long serverTick) {
        int reclaimed = 0;
        while (!graceQueue.isEmpty() && graceQueue.peekFirst().readyTick() <= serverTick) {
            PendingFree pending = graceQueue.pollFirst();
            freeSlots.addLast(pending.slotIndex());
            reclaimed++;
        }
        return reclaimed;
    }

    public ShmArenaInfo arenaInfo() {
        return ShmArenaInfo.newBuilder()
                .setPath(path.toAbsolutePath().toString())
                .setSizeBytes(totalBytes)
                .setMetaOffset(metaOffset)
                .setDataOffset(masksOffset)
                .setSlotCount(slotCount)
                .setSlotStride(SLOT_STRIDE)
                .build();
    }

    public Path path() {
        return path;
    }

    public int slotCount() {
        return slotCount;
    }

    public int activeSlotCount() {
        return activeSlots.size();
    }

    public int freeSlotCount() {
        return freeSlots.size();
    }

    public int retiredSlotCount() {
        return graceQueue.size();
    }

    public long metaOffset() {
        return metaOffset;
    }

    public long dataOffset() {
        return masksOffset;
    }

    public long masksOffset() {
        return masksOffset;
    }

    public long stateIdsOffset() {
        return stateIdsOffset;
    }

    public long skyLightOffset() {
        return skyLightOffset;
    }

    public long blockLightOffset() {
        return blockLightOffset;
    }

    public long totalBytes() {
        return totalBytes;
    }

    public long writeSeq() {
        return writeSeq;
    }

    @Override
    public void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        channel.close();
        if (deleteOnClose) {
            Files.deleteIfExists(path);
        }
    }

    private static long alignUp(long value, long alignment) {
        return (value + alignment - 1L) & ~(alignment - 1L);
    }
}
