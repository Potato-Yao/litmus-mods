package dev.litmus.server.core.protocol;

import io.netty.buffer.ByteBuf;
import net.jpountz.lz4.LZ4Compressor;
import net.jpountz.lz4.LZ4Exception;
import net.jpountz.lz4.LZ4Factory;
import net.jpountz.lz4.LZ4FastDecompressor;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Encodes and decodes 12-byte little-endian binary frames with optional LZ4 compression.
 */
public final class FrameCodec {
    public static final int DEFAULT_COMPRESSION_THRESHOLD = 512;

    private static final LZ4Factory LZ4 = LZ4Factory.fastestInstance();
    private static final LZ4Compressor COMPRESSOR = LZ4.fastCompressor();
    private static final LZ4FastDecompressor DECOMPRESSOR = LZ4.fastDecompressor();
    private static final ThreadLocal<byte[]> COMPRESS_SCRATCH = new ThreadLocal<>();

    private FrameCodec() {}

    private record EncodedPayload(byte[] bytes, int offset, int length, int flags) {}

    private static byte[] scratchBuffer(int needed) {
        byte[] buf = COMPRESS_SCRATCH.get();
        if (buf == null || buf.length < needed) {
            buf = new byte[Math.max(needed, 32_768)];
            COMPRESS_SCRATCH.set(buf);
        }
        return buf;
    }

    private static EncodedPayload preparePayload(Frame frame, boolean allowCompression) {
        byte[] raw = frame.payload();
        int flags = frame.flags() & ~Frame.FLAG_LZ4_COMPRESSED;
        if (!allowCompression || raw.length < DEFAULT_COMPRESSION_THRESHOLD) {
            return new EncodedPayload(raw, 0, raw.length, flags);
        }
        int maxCompressed = COMPRESSOR.maxCompressedLength(raw.length);
        byte[] compressed = scratchBuffer(4 + maxCompressed);
        compressed[0] = (byte) (raw.length & 0xFF);
        compressed[1] = (byte) ((raw.length >>> 8) & 0xFF);
        compressed[2] = (byte) ((raw.length >>> 16) & 0xFF);
        compressed[3] = (byte) ((raw.length >>> 24) & 0xFF);
        int compressedLen = COMPRESSOR.compress(raw, 0, raw.length, compressed, 4, maxCompressed);
        if (4 + compressedLen >= raw.length) {
            return new EncodedPayload(raw, 0, raw.length, flags);
        }
        return new EncodedPayload(compressed, 0, 4 + compressedLen, flags | Frame.FLAG_LZ4_COMPRESSED);
    }

    /**
     * Writes {@code frame} into {@code out}, optionally compressing payloads above {@code DEFAULT_COMPRESSION_THRESHOLD}.
     */
    public static void encode(Frame frame, ByteBuf out, boolean allowCompression) {
        EncodedPayload encoded = preparePayload(frame, allowCompression);
        out.writeIntLE(encoded.length());
        out.writeShortLE(frame.type().code());
        out.writeByte(encoded.flags());
        out.writeByte(frame.version());
        out.writeIntLE((int) frame.seqId());
        out.writeBytes(encoded.bytes(), encoded.offset(), encoded.length());
    }

    /**
     * Attempts to decode one frame from {@code in}. Returns {@code null} if insufficient bytes are buffered.
     */
    public static Frame decode(ByteBuf in) throws ProtocolException {
        if (in.readableBytes() < Frame.HEADER_SIZE) {
            return null;
        }
        in.markReaderIndex();
        long payloadLenUnsigned = in.readUnsignedIntLE();
        if (payloadLenUnsigned > Frame.MAX_PAYLOAD_BYTES) {
            in.resetReaderIndex();
            throw new ProtocolException(413, "Payload exceeds max frame size: " + payloadLenUnsigned);
        }
        int payloadLen = (int) payloadLenUnsigned;
        int msgCode = in.readUnsignedShortLE();
        int flags = in.readUnsignedByte();
        int version = in.readUnsignedByte();
        long seqId = in.readUnsignedIntLE();

        if (in.readableBytes() < payloadLen) {
            in.resetReaderIndex();
            return null;
        }

        if (version != Frame.PROTOCOL_VERSION) {
            in.skipBytes(payloadLen);
            throw new ProtocolException(400, "Unsupported protocol version: " + version);
        }

        MessageType type = MessageType.fromCode(msgCode);
        byte[] wirePayload = new byte[payloadLen];
        in.readBytes(wirePayload);

        byte[] decodedPayload = wirePayload;
        if ((flags & Frame.FLAG_LZ4_COMPRESSED) != 0) {
            decodedPayload = decompressLz4(wirePayload);
        }
        return new Frame(type, flags, version, seqId, decodedPayload);
    }

    /**
     * Pure-NIO helper for fallback Unix socket transport.
     */
    public static byte[] encodeToBytes(Frame frame, boolean allowCompression) {
        EncodedPayload encoded = preparePayload(frame, allowCompression);
        ByteBuffer buf = ByteBuffer.allocate(Frame.HEADER_SIZE + encoded.length())
                .order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(encoded.length());
        buf.putShort((short) frame.type().code());
        buf.put((byte) encoded.flags());
        buf.put((byte) frame.version());
        buf.putInt((int) frame.seqId());
        buf.put(encoded.bytes(), encoded.offset(), encoded.length());
        return buf.array();
    }

    private static byte[] decompressLz4(byte[] wirePayload) throws ProtocolException {
        if (wirePayload.length < 4) {
            throw new ProtocolException(400, "Compressed payload missing uncompressed length prefix");
        }
        int uncompressedLen = (wirePayload[0] & 0xFF)
                | ((wirePayload[1] & 0xFF) << 8)
                | ((wirePayload[2] & 0xFF) << 16)
                | ((wirePayload[3] & 0xFF) << 24);
        if (uncompressedLen < 0 || uncompressedLen > Frame.MAX_PAYLOAD_BYTES) {
            throw new ProtocolException(413, "Invalid uncompressed payload length: " + uncompressedLen);
        }
        byte[] out = new byte[uncompressedLen];
        try {
            int read = DECOMPRESSOR.decompress(wirePayload, 4, out, 0, uncompressedLen);
            if (read != wirePayload.length - 4) {
                throw new ProtocolException(400, "LZ4 compressed length mismatch");
            }
            return out;
        } catch (LZ4Exception e) {
            throw new ProtocolException(400, "Corrupt LZ4 payload", e);
        }
    }
}
