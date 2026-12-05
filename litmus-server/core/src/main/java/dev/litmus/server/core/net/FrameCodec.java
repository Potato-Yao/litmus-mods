package dev.litmus.server.core.net;

import net.jpountz.lz4.LZ4Compressor;
import net.jpountz.lz4.LZ4Factory;
import net.jpountz.lz4.LZ4SafeDecompressor;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

/**
 * Reads and writes the litmus binary frame format.
 *
 * <pre>
 * +----------+---------+-------+-------+---------+----------------+
 * | magic    | version | flags | type  | length  | payload        |
 * | 'L' 'M'  | u8 (=1) | u8    | u8    | u32 LE  | length bytes   |
 * | 2 bytes  | 1 byte  | 1 B   | 1 B   | 4 bytes |                |
 * +----------+---------+-------+-------+---------+----------------+
 * </pre>
 *
 * <p>Flag {@link #FLAG_LZ4} marks a compressed payload. Compressed payloads are
 * {@code [u32 LE decompressed length][LZ4 block]}, a layout both the Rust and Go
 * peers can reproduce without depending on {@code lz4-java}'s private stream
 * framing. The payload handed to callers is always decompressed.</p>
 *
 * <p>Instances are safe for concurrent use on distinct streams; a single stream
 * must not be read or written by two threads at once.</p>
 */
public final class FrameCodec {
    public static final int MAGIC_0 = 0x4C; // 'L'
    public static final int MAGIC_1 = 0x4D; // 'M'
    public static final int VERSION = 1;
    public static final int FLAG_LZ4 = 0x01;
    public static final int KNOWN_FLAGS = FLAG_LZ4;
    public static final int HEADER_SIZE = 9;
    public static final int DEFAULT_MAX_PAYLOAD = 1 << 20;
    /** Payloads at or above this size are compressed when that makes them smaller. */
    public static final int COMPRESSION_THRESHOLD = 256;

    private static final LZ4Compressor COMPRESSOR = LZ4Factory.fastestJavaInstance().fastCompressor();
    private static final LZ4SafeDecompressor DECOMPRESSOR = LZ4Factory.fastestJavaInstance().safeDecompressor();

    private final int maxPayload;

    public FrameCodec() {
        this(DEFAULT_MAX_PAYLOAD);
    }

    /**
     * @param maxPayload largest accepted decompressed payload, in bytes.
     */
    public FrameCodec(int maxPayload) {
        if (maxPayload <= 0) {
            throw new IllegalArgumentException("maxPayload must be positive: " + maxPayload);
        }
        this.maxPayload = maxPayload;
    }

    public int maxPayload() {
        return maxPayload;
    }

    /**
     * Read one frame, blocking until it is complete.
     *
     * @return the frame, or {@code null} when the peer closed the stream cleanly at a
     *         frame boundary.
     * @throws ProtocolException if the header is malformed, the peer is unreachable, or
     *                           the payload exceeds {@link #maxPayload}.
     * @throws java.io.EOFException if the stream ends in the middle of a frame.
     */
    public Frame readOrNull(DataInputStream in) throws IOException {
        int magic0 = in.read();
        if (magic0 < 0) {
            return null;
        }
        int magic1 = in.readUnsignedByte();
        if (magic0 != MAGIC_0 || magic1 != MAGIC_1) {
            throw new ProtocolException(String.format(
                    "bad frame magic 0x%02X 0x%02X, expected 0x%02X 0x%02X",
                    magic0, magic1, MAGIC_0, MAGIC_1));
        }
        int version = in.readUnsignedByte();
        if (version != VERSION) {
            throw new ProtocolException("unsupported protocol version " + version + ", expected " + VERSION);
        }
        int flags = in.readUnsignedByte();
        if ((flags & ~KNOWN_FLAGS) != 0) {
            throw new ProtocolException("unsupported frame flags 0x" + Integer.toHexString(flags));
        }
        int type = in.readUnsignedByte();
        long length = readUnsignedIntLE(in);
        if (length > maxPayload) {
            throw new ProtocolException("frame payload of " + length + " bytes exceeds limit " + maxPayload);
        }
        byte[] payload = new byte[(int) length];
        in.readFully(payload);
        if ((flags & FLAG_LZ4) != 0) {
            payload = decompress(payload);
        }
        return new Frame(type, flags, payload);
    }

    /**
     * Write one frame and flush it.
     *
     * @throws ProtocolException if the outgoing payload exceeds {@link #maxPayload}; the
     *                           frame is then not written at all.
     */
    public void write(DataOutputStream out, Frame frame) throws IOException {
        int type = frame.type();
        int flags = frame.flags() & KNOWN_FLAGS;
        byte[] payload = frame.payload();

        if (payload.length > maxPayload) {
            throw new ProtocolException("outgoing payload of " + payload.length
                    + " bytes exceeds limit " + maxPayload);
        }
        if ((flags & FLAG_LZ4) != 0 || payload.length >= COMPRESSION_THRESHOLD) {
            byte[] compressed = compress(payload);
            if (compressed.length < payload.length) {
                payload = compressed;
                flags |= FLAG_LZ4;
            } else {
                flags &= ~FLAG_LZ4;
            }
        }

        out.writeByte(MAGIC_0);
        out.writeByte(MAGIC_1);
        out.writeByte(VERSION);
        out.writeByte(flags);
        out.writeByte(type);
        writeUnsignedIntLE(out, payload.length);
        out.write(payload);
        out.flush();
    }

    private static byte[] compress(byte[] src) {
        byte[] compressed = new byte[COMPRESSOR.maxCompressedLength(src.length)];
        int size = COMPRESSOR.compress(src, 0, src.length, compressed, 0, compressed.length);
        byte[] framed = new byte[Integer.BYTES + size];
        writeUnsignedIntLE(framed, 0, src.length);
        System.arraycopy(compressed, 0, framed, Integer.BYTES, size);
        return framed;
    }

    private byte[] decompress(byte[] src) throws ProtocolException {
        if (src.length < Integer.BYTES) {
            throw new ProtocolException("truncated lz4 payload");
        }
        long expanded = readUnsignedIntLE(src, 0);
        if (expanded > maxPayload) {
            throw new ProtocolException("lz4 payload expands to " + expanded
                    + " bytes, limit " + maxPayload);
        }
        byte[] out = new byte[(int) expanded];
        int written;
        try {
            written = DECOMPRESSOR.decompress(src, Integer.BYTES, src.length - Integer.BYTES, out, 0, out.length);
        } catch (RuntimeException e) {
            throw new ProtocolException("malformed lz4 payload", e);
        }
        if (written != out.length) {
            throw new ProtocolException("lz4 payload declared " + out.length + " bytes but decoded " + written);
        }
        return out;
    }

    private static void writeUnsignedIntLE(DataOutputStream out, int value) throws IOException {
        out.writeByte(value & 0xFF);
        out.writeByte((value >>> 8) & 0xFF);
        out.writeByte((value >>> 16) & 0xFF);
        out.writeByte((value >>> 24) & 0xFF);
    }

    private static long readUnsignedIntLE(DataInputStream in) throws IOException {
        return (in.readUnsignedByte())
                | ((long) in.readUnsignedByte() << 8)
                | ((long) in.readUnsignedByte() << 16)
                | ((long) in.readUnsignedByte() << 24);
    }

    private static void writeUnsignedIntLE(byte[] target, int offset, int value) {
        target[offset] = (byte) value;
        target[offset + 1] = (byte) (value >>> 8);
        target[offset + 2] = (byte) (value >>> 16);
        target[offset + 3] = (byte) (value >>> 24);
    }

    private static long readUnsignedIntLE(byte[] source, int offset) {
        return (source[offset] & 0xFFL)
                | ((source[offset + 1] & 0xFFL) << 8)
                | ((source[offset + 2] & 0xFFL) << 16)
                | ((source[offset + 3] & 0xFFL) << 24);
    }
}
