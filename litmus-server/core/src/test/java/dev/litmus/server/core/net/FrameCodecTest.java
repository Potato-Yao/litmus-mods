package dev.litmus.server.core.net;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FrameCodecTest {
    private final FrameCodec codec = new FrameCodec();

    @Test
    void roundTripsSmallFrame() throws IOException {
        byte[] payload = {1, 2, 3, 4, 5};
        Frame decoded = decode(codec, encode(codec, Frame.of(MessageType.SPAWN_FAKE_PLAYER, payload)));

        assertEquals(MessageType.SPAWN_FAKE_PLAYER, decoded.type());
        assertArrayEquals(payload, decoded.payload());
    }

    @Test
    void compressesLargePayloadsAndRoundTrips() throws IOException {
        byte[] payload = new byte[8192];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) ('A' + (i % 7));
        }

        byte[] wire = encode(codec, Frame.of(MessageType.LIST_FAKE_PLAYERS_RESULT, payload));

        assertTrue((wire[3] & FrameCodec.FLAG_LZ4) != 0, "large repetitive payload should be compressed");
        assertTrue(wire.length < payload.length, "compressed frame should be smaller than the payload");
        assertArrayEquals(payload, decode(codec, wire).payload());
    }

    @Test
    void leavesIncompressiblePayloadsUncompressed() throws IOException {
        byte[] payload = new byte[4096];
        new Random(42).nextBytes(payload);

        byte[] wire = encode(codec, Frame.of(MessageType.LIST_FAKE_PLAYERS_RESULT, payload));

        assertFalse((wire[3] & FrameCodec.FLAG_LZ4) != 0, "random payload must not claim compression");
        assertEquals(FrameCodec.HEADER_SIZE + payload.length, wire.length);
        assertArrayEquals(payload, decode(codec, wire).payload());
    }

    @Test
    void returnsNullOnCleanEndOfStream() throws IOException {
        assertNull(codec.readOrNull(new DataInputStream(new ByteArrayInputStream(new byte[0]))));
    }

    @Test
    void rejectsTruncatedHeader() {
        byte[] truncated = {'L', 'M', FrameCodec.VERSION};
        assertThrows(EOFException.class,
                () -> codec.readOrNull(new DataInputStream(new ByteArrayInputStream(truncated))));
    }

    @Test
    void rejectsBadMagic() {
        byte[] wire = {0x00, 0x00, FrameCodec.VERSION, 0, 0x01, 0, 0, 0, 0};
        assertThrows(ProtocolException.class, () -> decode(codec, wire));
    }

    @Test
    void rejectsUnsupportedVersion() {
        byte[] wire = header(FrameCodec.VERSION + 1, 0, MessageType.CLIENT_HELLO, 0);
        assertThrows(ProtocolException.class, () -> decode(codec, wire));
    }

    @Test
    void rejectsUnknownFlags() {
        byte[] wire = header(FrameCodec.VERSION, 0x80, MessageType.CLIENT_HELLO, 0);
        assertThrows(ProtocolException.class, () -> decode(codec, wire));
    }

    @Test
    void rejectsPayloadOverLimit() {
        FrameCodec small = new FrameCodec(512);
        byte[] wire = header(FrameCodec.VERSION, 0, MessageType.SPAWN_FAKE_PLAYER, 513);
        assertThrows(ProtocolException.class, () -> decode(small, wire));
    }

    @Test
    void rejectsLz4PayloadThatExpandsOverLimit() {
        FrameCodec small = new FrameCodec(512);
        byte[] payload = {0, 2, 0, 0, 1, 2, 3, 4}; // declares 512 bytes, carries 4
        byte[] wire = header(FrameCodec.VERSION, FrameCodec.FLAG_LZ4, MessageType.LIST_FAKE_PLAYERS_RESULT, payload.length);
        byte[] combined = concatenate(wire, payload);

        assertThrows(ProtocolException.class, () -> decode(small, combined));
    }

    @Test
    void rejectsMalformedLz4Block() {
        FrameCodec small = new FrameCodec(512);
        byte[] payload = {4, 0, 0, 0, 9, 9, 9, 9}; // says 4 bytes, block is not valid lz4
        byte[] wire = header(FrameCodec.VERSION, FrameCodec.FLAG_LZ4, MessageType.LIST_FAKE_PLAYERS_RESULT, payload.length);
        byte[] combined = concatenate(wire, payload);

        assertThrows(ProtocolException.class, () -> decode(small, combined));
    }

    @Test
    void refusesToWriteOversizedFrame() throws IOException {
        FrameCodec small = new FrameCodec(16);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);

        assertThrows(ProtocolException.class, () -> small.write(out, Frame.of(MessageType.SPAWN_FAKE_PLAYER, new byte[17])));
        assertEquals(0, bytes.size(), "a rejected frame must not be partially written");
    }

    @Test
    void frameCopiesPayloadOnConstruction() {
        byte[] source = {1, 2, 3};
        Frame frame = Frame.of(MessageType.CLIENT_HELLO, source);
        source[0] = 99;

        assertEquals(1, frame.payload()[0]);
        assertNotEquals(0, frame.payload().length);
    }

    private static byte[] encode(FrameCodec codec, Frame frame) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        codec.write(out, frame);
        return bytes.toByteArray();
    }

    private static Frame decode(FrameCodec codec, byte[] wire) throws IOException {
        return codec.readOrNull(new DataInputStream(new ByteArrayInputStream(wire)));
    }

    private static byte[] header(int version, int flags, int type, long length) {
        return new byte[]{
                (byte) FrameCodec.MAGIC_0,
                (byte) FrameCodec.MAGIC_1,
                (byte) version,
                (byte) flags,
                (byte) type,
                (byte) length,
                (byte) (length >>> 8),
                (byte) (length >>> 16),
                (byte) (length >>> 24)
        };
    }

    private static byte[] concatenate(byte[] first, byte[] second) {
        byte[] result = new byte[first.length + second.length];
        System.arraycopy(first, 0, result, 0, first.length);
        System.arraycopy(second, 0, result, first.length, second.length);
        return result;
    }
}
