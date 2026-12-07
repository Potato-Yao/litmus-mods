package dev.litmus.server.core.shm;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ShmSectionRingTest {
    @TempDir
    Path tempDir;

    @Test
    void writesSoaHeaderPublishesPatchesAndReclaimsAfterGracePeriod() throws Exception {
        Path shmPath = tempDir.resolve("slab.shm");
        try (ShmSectionRing slab = new ShmSectionRing(shmPath, 4, true, 5L)) {
            slab.setPaletteHash(0x123456789ABCDEF0L);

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

            ShmSectionRing.PublishedSlot s0 = slab.publishSection(
                    0, 10, 4, -3, ShmSectionRing.FLAG_HAS_LIGHT, (short) 42, masks, stateIds, sky, block);
            assertNotNull(s0);
            assertEquals(0, s0.slotIndex());
            assertEquals(2L, s0.generation());
            assertEquals(ShmSectionRing.MASK_PLANE_BYTES, s0.dataSize());
            assertEquals(1, slab.activeSlotCount());
            assertEquals(3, slab.freeSlotCount());

            // Verify via independent read-only mapping (simulating zero-copy Rust reader)
            try (FileChannel ro = FileChannel.open(shmPath, StandardOpenOption.READ)) {
                ByteBuffer buf = ro.map(FileChannel.MapMode.READ_ONLY, 0, slab.totalBytes())
                        .order(ByteOrder.LITTLE_ENDIAN);

                assertEquals(ShmSectionRing.MAGIC, buf.getLong(0));
                assertEquals(ShmSectionRing.VERSION, buf.getInt(8));
                assertEquals(4, buf.getInt(12));
                assertEquals(ShmSectionRing.SLOT_STRIDE, buf.getInt(16));
                assertEquals(ShmSectionRing.META_STRIDE, buf.getInt(20));
                assertEquals(slab.metaOffset(), buf.getLong(24));
                assertEquals(slab.masksOffset(), buf.getLong(32));
                assertEquals(0x123456789ABCDEF0L, buf.getLong(48));
                assertEquals(slab.masksOffset(), buf.getLong(56));
                assertEquals(slab.stateIdsOffset(), buf.getLong(64));
                assertEquals(slab.skyLightOffset(), buf.getLong(72));
                assertEquals(slab.blockLightOffset(), buf.getLong(80));

                int metaPos = (int) slab.metaOffset();
                assertEquals(2L, buf.getLong(metaPos));
                assertEquals(0, buf.getInt(metaPos + 8));
                assertEquals(10, buf.getInt(metaPos + 12));
                assertEquals(4, buf.getInt(metaPos + 16));
                assertEquals(-3, buf.getInt(metaPos + 20));
                assertEquals(ShmSectionRing.FLAG_HAS_LIGHT, buf.getInt(metaPos + 24));
                assertEquals((short) 42, buf.getShort(metaPos + 28));

                int masksPos = (int) slab.masksOffset();
                int stateIdsPos = (int) slab.stateIdsOffset();
                int skyPos = (int) slab.skyLightOffset();
                int blockPos = (int) slab.blockLightOffset();
                assertEquals(0x01, buf.get(masksPos));
                assertEquals(0x07, buf.get(masksPos + 4095));
                assertEquals((short) 0x012B, buf.getShort(stateIdsPos));
                assertEquals((byte) 0x0F, buf.get(skyPos));
                assertEquals((byte) 0x5A, buf.get(blockPos + 2047));
            }

            // In-place block patch at chunk (10, 4, -3) local (0, 0, 0) -> world (160, 64, -48)
            assertTrue(slab.patchBlock(0, 160, 64, -48, 0, 0));
            // Patch local (1, 0, 0) -> world (161, 64, -48) from air to solid (stateId=99, mask=0x01)
            assertTrue(slab.patchBlock(0, 161, 64, -48, 99, 0x01));
            // Unmapped chunk returns false
            assertFalse(slab.patchBlock(0, 0, 0, 0, 1, 0x01));

            try (FileChannel ro = FileChannel.open(shmPath, StandardOpenOption.READ)) {
                ByteBuffer buf = ro.map(FileChannel.MapMode.READ_ONLY, 0, slab.totalBytes())
                        .order(ByteOrder.LITTLE_ENDIAN);
                int metaPos = (int) slab.metaOffset();
                int masksPos = (int) slab.masksOffset();
                int stateIdsPos = (int) slab.stateIdsOffset();
                assertEquals(0, buf.get(masksPos));
                assertEquals(0, buf.getShort(stateIdsPos));
                assertEquals(0x01, buf.get(masksPos + 1));
                assertEquals((short) 99, buf.getShort(stateIdsPos + 2));
                // 42 - 1 + 1 = 42
                assertEquals((short) 42, buf.getShort(metaPos + 28));
            }

            // Unmap chunk (10, -3) at tick 100 -> slot 0 retired, not yet free until tick 105
            List<ShmSectionRing.UnmappedSlot> unmapped = slab.unmapChunk(0, 10, -3, 100L);
            assertEquals(1, unmapped.size());
            assertEquals(0, unmapped.get(0).slotIndex());
            assertEquals(3L, unmapped.get(0).generation());
            assertEquals(0, slab.activeSlotCount());
            assertEquals(1, slab.retiredSlotCount());
            assertEquals(3, slab.freeSlotCount());
            assertNull(slab.getActiveSlot(0, 10, 4, -3));

            assertEquals(0, slab.reclaimRetiredSlots(104L));
            assertEquals(3, slab.freeSlotCount());
            assertEquals(1, slab.reclaimRetiredSlots(105L));
            assertEquals(4, slab.freeSlotCount());
            assertEquals(0, slab.retiredSlotCount());

            // Exhaust all 4 slots and verify 5th returns null cleanly
            for (int i = 0; i < 4; i++) {
                assertNotNull(slab.publishSection(0, i, 0, 0, 0, (short) 1, masks, stateIds, null, null));
            }
            assertNull(slab.publishSection(0, 99, 0, 0, 0, (short) 1, masks, stateIds, null, null));
            assertTrue(Files.exists(shmPath));
        }
        assertFalse(Files.exists(shmPath));
    }
}
