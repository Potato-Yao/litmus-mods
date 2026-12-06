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
import java.util.Objects;

/**
 * Lock-free, append-only shared-memory ring of immutable 16 KB chunk section snapshots.
 *
 * <p>Layout:
 * <ul>
 *   <li>{@code [0 .. 4096)}: {@code ArenaHeader} (magic, version, geometry, monotonic write_seq, palette_hash)</li>
 *   <li>{@code [4096 .. dataOffset)}: {@code SlotMeta[slotCount]} (64 bytes per slot, seqlock {@code gen} at +0)</li>
 *   <li>{@code [dataOffset .. end)}: {@code SlotData[slotCount]} (16,384 bytes per slot: 4 KB semantic masks,
 *       8 KB little-endian u16 block state IDs, 2 KB sky light, 2 KB block light)</li>
 * </ul>
 *
 * <p>Single-writer (Minecraft server main thread) using {@code VarHandle} release semantics;
 * readers map the file read-only and verify {@code meta[slot].gen == expectedGen} before and after reading.
 */
public final class ShmSectionRing implements Closeable {
    public static final long MAGIC = 0x315253554D54494CL; // "LITMUSR1" little-endian
    public static final int VERSION = 1;
    public static final int HEADER_SIZE = 4096;
    public static final int META_STRIDE = 64;
    public static final int SLOT_STRIDE = 16384;

    public static final int MASK_PLANE_OFFSET = 0;
    public static final int MASK_PLANE_BYTES = 4096;
    public static final int STATE_ID_PLANE_OFFSET = 4096;
    public static final int STATE_ID_PLANE_BYTES = 8192;
    public static final int SKY_LIGHT_PLANE_OFFSET = 12288;
    public static final int LIGHT_PLANE_BYTES = 2048;
    public static final int BLOCK_LIGHT_PLANE_OFFSET = 14336;

    public static final int FLAG_EMPTY = 1;
    public static final int FLAG_HAS_LIGHT = 1 << 1;

    private static final int HEADER_WRITE_SEQ_OFFSET = 40;
    private static final int HEADER_PALETTE_HASH_OFFSET = 48;

    private static final VarHandle LONG_VIEW =
            MethodHandles.byteBufferViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

    private static final byte[] ZERO_LIGHT = new byte[LIGHT_PLANE_BYTES];

    public record PublishedSlot(
            int slotIndex,
            long dataOffset,
            int dataSize,
            long generation,
            int flags) {}

    private final Path path;
    private final int slotCount;
    private final int slotMask;
    private final long metaOffset;
    private final long dataOffset;
    private final long totalBytes;
    private final FileChannel channel;
    private final MappedByteBuffer buffer;
    private final boolean deleteOnClose;

    private long writeSeq = 0L;
    private boolean closed = false;

    public ShmSectionRing(Path path, int slotCount, boolean deleteOnClose) throws IOException {
        Objects.requireNonNull(path, "path");
        if (slotCount <= 0 || (slotCount & (slotCount - 1)) != 0) {
            throw new IllegalArgumentException("slotCount must be a positive power of two, got: " + slotCount);
        }
        this.path = path;
        this.slotCount = slotCount;
        this.slotMask = slotCount - 1;
        this.metaOffset = HEADER_SIZE;
        this.dataOffset = alignUp(HEADER_SIZE + (long) slotCount * META_STRIDE, HEADER_SIZE);
        this.totalBytes = this.dataOffset + (long) slotCount * SLOT_STRIDE;
        if (this.totalBytes > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("SHM arena exceeds 2 GiB MappedByteBuffer limit: " + this.totalBytes);
        }
        this.deleteOnClose = deleteOnClose;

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
        buffer.putLong(32, dataOffset);
        LONG_VIEW.setRelease(buffer, HEADER_WRITE_SEQ_OFFSET, 0L);
        LONG_VIEW.setRelease(buffer, HEADER_PALETTE_HASH_OFFSET, 0L);
    }

    public void setPaletteHash(long paletteHash) {
        if (!closed) {
            LONG_VIEW.setRelease(buffer, HEADER_PALETTE_HASH_OFFSET, paletteHash);
        }
    }

    /**
     * Appends an immutable section snapshot into the next ring slot.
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

        int slot = (int) (writeSeq & slotMask);
        int metaPos = (int) (metaOffset + (long) slot * META_STRIDE);
        long prevGen = (long) LONG_VIEW.getOpaque(buffer, metaPos);
        long writingGen = prevGen + 1L;
        long publishedGen = writingGen + 1L;

        // 1. Mark slot as odd (writing) before mutating metadata or data planes
        LONG_VIEW.setRelease(buffer, metaPos, writingGen);

        // 2. Write 64-byte SlotMeta
        buffer.putInt(metaPos + 8, dimId);
        buffer.putInt(metaPos + 12, chunkX);
        buffer.putInt(metaPos + 16, sectionY);
        buffer.putInt(metaPos + 20, chunkZ);
        buffer.putInt(metaPos + 24, flags);
        buffer.putShort(metaPos + 28, nonEmptyCount);

        // 3. Bulk-write 16 KB SlotData planes
        long slotDataOffset = dataOffset + (long) slot * SLOT_STRIDE;
        buffer.position((int) slotDataOffset);
        buffer.put(masks4096, 0, MASK_PLANE_BYTES);
        buffer.put(stateIdsLe8192, 0, STATE_ID_PLANE_BYTES);
        if (skyLight2048 != null && skyLight2048.length == LIGHT_PLANE_BYTES) {
            buffer.put(skyLight2048, 0, LIGHT_PLANE_BYTES);
        } else {
            buffer.put(ZERO_LIGHT, 0, LIGHT_PLANE_BYTES);
        }
        if (blockLight2048 != null && blockLight2048.length == LIGHT_PLANE_BYTES) {
            buffer.put(blockLight2048, 0, LIGHT_PLANE_BYTES);
        } else {
            buffer.put(ZERO_LIGHT, 0, LIGHT_PLANE_BYTES);
        }

        // 4. Publish even generation and advance writeSeq
        LONG_VIEW.setRelease(buffer, metaPos, publishedGen);
        writeSeq++;
        LONG_VIEW.setRelease(buffer, HEADER_WRITE_SEQ_OFFSET, writeSeq);

        return new PublishedSlot(slot, slotDataOffset, SLOT_STRIDE, publishedGen, flags);
    }

    public ShmArenaInfo arenaInfo() {
        return ShmArenaInfo.newBuilder()
                .setPath(path.toAbsolutePath().toString())
                .setSizeBytes(totalBytes)
                .setMetaOffset(metaOffset)
                .setDataOffset(dataOffset)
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

    public long metaOffset() {
        return metaOffset;
    }

    public long dataOffset() {
        return dataOffset;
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
