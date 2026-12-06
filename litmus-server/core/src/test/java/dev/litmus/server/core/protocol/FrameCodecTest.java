package dev.litmus.server.core.protocol;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FrameCodecTest {
    @Test
    void roundtripsSmallUncompressedFrame() throws Exception {
        byte[] payload = "hello-litmus".getBytes(StandardCharsets.UTF_8);
        Frame original = Frame.request(MessageType.BOT_SPAWN, 42L, payload);

        ByteBuf buf = Unpooled.buffer();
        try {
            FrameCodec.encode(original, buf, true);
            assertEquals(Frame.HEADER_SIZE + payload.length, buf.readableBytes());

            Frame decoded = FrameCodec.decode(buf);
            assertNotNull(decoded);
            assertEquals(MessageType.BOT_SPAWN, decoded.type());
            assertEquals(42L, decoded.seqId());
            assertEquals(Frame.PROTOCOL_VERSION, decoded.version());
            assertFalse(decoded.isCompressed());
            assertArrayEquals(payload, decoded.payload());
        } finally {
            buf.release();
        }
    }

    @Test
    void roundtripsLargeCompressibleFrameWithLz4() throws Exception {
        byte[] payload = new byte[4096];
        Arrays.fill(payload, (byte) 0x5A);
        Frame original = Frame.push(MessageType.CHUNK_SECTION_DATA, 99L, payload);

        ByteBuf buf = Unpooled.buffer();
        try {
            FrameCodec.encode(original, buf, true);
            assertTrue(buf.readableBytes() < payload.length);

            Frame decoded = FrameCodec.decode(buf);
            assertNotNull(decoded);
            assertTrue(decoded.isCompressed());
            assertEquals(MessageType.CHUNK_SECTION_DATA, decoded.type());
            assertEquals(99L, decoded.seqId());
            assertArrayEquals(payload, decoded.payload());
        } finally {
            buf.release();
        }
    }

    @Test
    void returnsNullOnPartialHeaderOrPayload() throws Exception {
        byte[] payload = "partial-test".getBytes(StandardCharsets.UTF_8);
        Frame original = Frame.request(MessageType.BOT_LIST, 7L, payload);

        ByteBuf full = Unpooled.buffer();
        ByteBuf partial = Unpooled.buffer();
        try {
            FrameCodec.encode(original, full, false);
            byte[] all = new byte[full.readableBytes()];
            full.readBytes(all);

            partial.writeBytes(all, 0, 8);
            assertNull(FrameCodec.decode(partial));

            partial.writeBytes(all, 8, 6);
            assertNull(FrameCodec.decode(partial));

            partial.writeBytes(all, 14, all.length - 14);
            Frame decoded = FrameCodec.decode(partial);
            assertNotNull(decoded);
            assertArrayEquals(payload, decoded.payload());
        } finally {
            full.release();
            partial.release();
        }
    }

    @Test
    void rejectsOversizedPayloadAndUnsupportedVersion() {
        ByteBuf buf = Unpooled.buffer();
        try {
            buf.writeIntLE(Frame.MAX_PAYLOAD_BYTES + 1);
            buf.writeShortLE(MessageType.AUTH_REQ.code());
            buf.writeByte(0);
            buf.writeByte(Frame.PROTOCOL_VERSION);
            buf.writeIntLE(1);
            assertThrows(ProtocolException.class, () -> FrameCodec.decode(buf));

            buf.clear();
            buf.writeIntLE(2);
            buf.writeShortLE(MessageType.AUTH_REQ.code());
            buf.writeByte(0);
            buf.writeByte(99);
            buf.writeIntLE(1);
            buf.writeBytes(new byte[]{1, 2});
            assertThrows(ProtocolException.class, () -> FrameCodec.decode(buf));
        } finally {
            buf.release();
        }
    }
}
