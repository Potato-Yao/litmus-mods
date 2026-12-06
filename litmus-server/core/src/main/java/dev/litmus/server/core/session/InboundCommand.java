package dev.litmus.server.core.session;

import dev.litmus.server.core.protocol.Frame;

/**
 * Inbound authenticated command queued from a Netty I/O thread for the server tick thread.
 */
public record InboundCommand(ClientSession session, Frame frame) {}
