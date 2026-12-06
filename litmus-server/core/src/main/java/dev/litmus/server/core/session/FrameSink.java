package dev.litmus.server.core.session;

import dev.litmus.server.core.protocol.Frame;

/**
 * Transport-agnostic outbound sink for a connected client session.
 */
public interface FrameSink {
    boolean isOpen();

    boolean isWritable();

    void writeAndFlush(Frame frame, boolean allowCompression);

    void close();
}
