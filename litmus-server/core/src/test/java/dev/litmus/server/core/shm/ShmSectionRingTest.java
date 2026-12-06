package dev.litmus.server.core.shm;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ShmSectionRingTest {
    @TempDir
    Path tempDir;

    @Test
    void writesHeaderAndPublishesAlignedImmutableSlotsWithWrap() throws Exception {
        Path shmPath = tempDir.resolve("ring.shm");
        try (ShmSectionRing ring = new ShmSectionRing(shmPath, 4, true)) {
            ring.setPaletteHash(0x123456789ABCDEF0L);

            byte[] masks = new byte[ShmSectionRing.MASK_PLANE_BYTES];
            byte[] stateIds = new byte[ShmSectionRing.STATE_ID_PLANE_BYTES];
            byte[] sky = new byte[ShmSectionRing.LIGHT_PLANE_BYTES];
            byte[] block = new byte[ShmSectionRing.LIGHT_PLANE_BYTES];

            masks[0] = 0x01;
            masks[4095] = 0x07;
            // u16 LE = 0x012B (299) at index 0
            stateIds[0] = 0x2B;
            stateIds[1] = 0x01;
            sky[0] = 0x0F;
            block[2047] = 0x5A;

            ShmSectionRing.PublishedSlot s0 = ring.publishSection(
                    0, 10, 4, -3, ShmSectionRing.FLAG_HAS_LIGHT, (short) 42, masks, stateIds, sky, block);
            assertEquals(0, s0.slotIndex());
            assertEquals(2L, s0.generation());
            assertEquals(ShmSectionRing.SLOT_STRIDE, s0.dataSize());

            // Verify via independent read-only mapping (simulating Rust reader)
            try (FileChannel ro = FileChannel.open(shmPath, StandardOpenOption.READ)) {
                ByteBuffer buf = ro.map(FileChannel.MapMode.READ_ONLY, 0, ring.totalBytes())
                        .order(ByteOrder.LITTLE_ENDIAN);

                assertEquals(ShmSectionRing.MAGIC, buf.getLong(0));
                assertEquals(ShmSectionRing.VERSION, buf.getInt(8));
                assertEquals(4, buf.getInt(12));
                assertEquals(ShmSectionRing.SLOT_STRIDE, buf.getInt(16));
                assertEquals(0x123456789ABCDEF0L, buf.getLong(48));

                int metaPos = (int) ring.metaOffset();
                assertEquals(2L, buf.getLong(metaPos));
                assertEquals(0, buf.getInt(metaPos + 8));
                assertEquals(10, buf.getInt(metaPos + 12));
                assertEquals(4, buf.getInt(metaPos + 16));
                assertEquals(-3, buf.getInt(metaPos + 20));
                assertEquals(ShmSectionRing.FLAG_HAS_LIGHT, buf.getInt(metaPos + 24));
                assertEquals((short) 42, buf.getShort(metaPos + 28));

                int dataPos = (int) s0.dataOffset();
                assertEquals(0x01, buf.get(dataPos));
                assertEquals(0x07, buf.get(dataPos + 4095));
                assertEquals((short) 0x012B, buf.getShort(dataPos + ShmSectionRing.STATE_ID_PLANE_OFFSET));
                assertEquals((byte) 0x0F, buf.get(dataPos + ShmSectionRing.SKY_LIGHT_PLANE_OFFSET));
                assertEquals((byte) 0x5A, buf.get(dataPos + ShmSectionRing.BLOCK_LIGHT_PLANE_OFFSET + 2047));
            }

            // Wrap around 4-slot ring and verify slot 0 increments generation to 4
            for (int i = 1; i <= 4; i++) {
                ring.publishSection(0, i, 0, 0, 0, (short) 1, masks, stateIds, null, null);
            }
            assertEquals(5L, ring.writeSeq());
            try (FileChannel ro = FileChannel.open(shmPath, StandardOpenOption.READ)) {
                ByteBuffer buf = ro.map(FileChannel.MapMode.READ_ONLY, 0, ring.totalBytes())
                        .order(ByteOrder.LITTLE_ENDIAN);
                int metaPos = (int) ring.metaOffset();
                assertEquals(4L, buf.getLong(metaPos));
                assertEquals(4, buf.getInt(metaPos + 12));
            }
            assertTrue(Files.exists(shmPath));
        }
        assertFalse(Files.exists(shmPath));
    }
}
