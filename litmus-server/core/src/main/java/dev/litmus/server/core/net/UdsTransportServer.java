package dev.litmus.server.core.net;

import dev.litmus.server.core.LitmusServerConfig;
import dev.litmus.server.core.protocol.Frame;
import dev.litmus.server.core.protocol.FrameCodec;
import dev.litmus.server.core.protocol.ProtocolException;
import dev.litmus.server.core.session.ClientSession;
import dev.litmus.server.core.session.FrameSink;
import dev.litmus.server.core.session.SessionManager;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.epoll.Epoll;
import io.netty.channel.epoll.EpollEventLoopGroup;
import io.netty.channel.epoll.EpollServerDomainSocketChannel;
import io.netty.channel.unix.DomainSocketAddress;
import io.netty.channel.unix.DomainSocketChannel;
import io.netty.handler.codec.ByteToMessageDecoder;
import io.netty.handler.codec.MessageToByteEncoder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * High-performance Unix Domain Socket (UDS) server using Netty Epoll on Linux,
 * with a Java 17 {@link StandardProtocolFamily#UNIX} fallback for non-Epoll environments.
 */
public final class UdsTransportServer implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(UdsTransportServer.class);
    private static final WriteBufferWaterMark WATER_MARK = new WriteBufferWaterMark(64 * 1024, 512 * 1024);

    private final LitmusServerConfig config;
    private final SessionManager sessionManager;
    private final ScheduledExecutorService authTimeoutScheduler;
    private final AtomicBoolean running = new AtomicBoolean(false);

    // Netty Epoll backend
    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    private Channel serverChannel;

    // NIO fallback backend
    private ServerSocketChannel nioServerChannel;
    private ExecutorService nioExecutor;

    public UdsTransportServer(LitmusServerConfig config, SessionManager sessionManager) {
        this.config = config;
        this.sessionManager = sessionManager;
        this.authTimeoutScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "litmus-auth-timeout");
            t.setDaemon(true);
            return t;
        });
    }

    public void start() throws IOException {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        Path socketPath = config.socketPath();
        if (socketPath.getParent() != null) {
            Files.createDirectories(socketPath.getParent());
        }
        Files.deleteIfExists(socketPath);

        if (Epoll.isAvailable()) {
            startNettyEpoll(socketPath);
        } else {
            startNioUnixFallback(socketPath);
        }
        applyOwnerOnlyPermissions(socketPath);
        LOGGER.info("Litmus UDS server listening on {}", socketPath);
    }

    private void startNettyEpoll(Path socketPath) throws IOException {
        bossGroup = new EpollEventLoopGroup(1);
        workerGroup = new EpollEventLoopGroup(2);
        try {
            ServerBootstrap bootstrap = new ServerBootstrap()
                    .group(bossGroup, workerGroup)
                    .channel(EpollServerDomainSocketChannel.class)
                    .option(ChannelOption.SO_BACKLOG, 64)
                    .option(ChannelOption.ALLOCATOR, PooledByteBufAllocator.DEFAULT)
                    .childOption(ChannelOption.ALLOCATOR, PooledByteBufAllocator.DEFAULT)
                    .childOption(ChannelOption.WRITE_BUFFER_WATER_MARK, WATER_MARK)
                    .childHandler(new ChannelInitializer<DomainSocketChannel>() {
                        @Override
                        protected void initChannel(DomainSocketChannel ch) {
                            NettyFrameSink sink = new NettyFrameSink(ch);
                            ClientSession session = sessionManager.openSession(sink);
                            scheduleAuthTimeout(session);
                            ch.pipeline()
                                    .addLast("frameDecoder", new NettyFrameDecoder())
                                    .addLast("frameEncoder", new NettyFrameEncoder())
                                    .addLast("sessionHandler", new NettySessionHandler(session));
                        }
                    });
            serverChannel = bootstrap.bind(new DomainSocketAddress(socketPath.toFile())).syncUninterruptibly().channel();
        } catch (Exception e) {
            bossGroup.shutdownGracefully();
            workerGroup.shutdownGracefully();
            throw new IOException("Failed to bind Netty Epoll UDS at " + socketPath, e);
        }
    }

    private void startNioUnixFallback(Path socketPath) throws IOException {
        nioServerChannel = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        nioServerChannel.bind(UnixDomainSocketAddress.of(socketPath), 64);
        nioExecutor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "litmus-uds-nio");
            t.setDaemon(true);
            return t;
        });
        nioExecutor.submit(() -> {
            while (running.get() && nioServerChannel.isOpen()) {
                try {
                    SocketChannel client = nioServerChannel.accept();
                    NioFrameSink sink = new NioFrameSink(client);
                    ClientSession session = sessionManager.openSession(sink);
                    scheduleAuthTimeout(session);
                    nioExecutor.submit(() -> runNioClientLoop(client, session));
                } catch (IOException e) {
                    if (running.get()) {
                        LOGGER.warn("UDS accept error", e);
                    }
                }
            }
        });
    }

    private void runNioClientLoop(SocketChannel client, ClientSession session) {
        ByteBuf accumulator = Unpooled.buffer(8192);
        ByteBuffer readBuf = ByteBuffer.allocate(8192);
        try {
            while (running.get() && client.isOpen()) {
                readBuf.clear();
                int n = client.read(readBuf);
                if (n < 0) {
                    break;
                }
                if (n == 0) {
                    continue;
                }
                readBuf.flip();
                accumulator.writeBytes(readBuf);
                while (true) {
                    Frame frame = FrameCodec.decode(accumulator);
                    if (frame == null) {
                        break;
                    }
                    sessionManager.onFrameReceived(session, frame);
                }
                accumulator.discardSomeReadBytes();
            }
        } catch (ProtocolException e) {
            SessionManager.sendError(session, 0L, e.errorCode(), e.getMessage());
        } catch (IOException ignored) {
            // Client disconnected
        } finally {
            accumulator.release();
            sessionManager.closeSession(session);
        }
    }

    private void scheduleAuthTimeout(ClientSession session) {
        authTimeoutScheduler.schedule(() -> {
            if (session.isOpen() && !session.isAuthenticated()) {
                SessionManager.sendError(session, 0L, 408, "Authentication timeout");
                sessionManager.closeSession(session);
            }
        }, config.authTimeoutMillis(), TimeUnit.MILLISECONDS);
    }

    private static void applyOwnerOnlyPermissions(Path socketPath) {
        try {
            Set<PosixFilePermission> perms = EnumSet.of(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE);
            Files.setPosixFilePermissions(socketPath, perms);
        } catch (UnsupportedOperationException | IOException e) {
            LOGGER.debug("Could not set 0600 permissions on {}: {}", socketPath, e.getMessage());
        }
    }

    @Override
    public void close() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        sessionManager.broadcastShutdown("Server stopping");
        authTimeoutScheduler.shutdownNow();

        if (serverChannel != null) {
            serverChannel.close().syncUninterruptibly();
        }
        if (bossGroup != null) {
            bossGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS);
        }
        if (workerGroup != null) {
            workerGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS);
        }
        if (nioServerChannel != null) {
            try {
                nioServerChannel.close();
            } catch (IOException ignored) {
            }
        }
        if (nioExecutor != null) {
            nioExecutor.shutdownNow();
        }
        try {
            Files.deleteIfExists(config.socketPath());
        } catch (IOException ignored) {
        }
    }

    // ---- Netty Pipeline Components ----

    private static final class NettyFrameDecoder extends ByteToMessageDecoder {
        @Override
        protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
            Frame frame = FrameCodec.decode(in);
            if (frame != null) {
                out.add(frame);
            }
        }
    }

    private record OutboundFrame(Frame frame, boolean allowCompression) {}

    private static final class NettyFrameEncoder extends MessageToByteEncoder<OutboundFrame> {
        @Override
        protected void encode(ChannelHandlerContext ctx, OutboundFrame msg, ByteBuf out) {
            FrameCodec.encode(msg.frame(), out, msg.allowCompression());
        }
    }

    private final class NettySessionHandler extends ChannelInboundHandlerAdapter {
        private final ClientSession session;

        NettySessionHandler(ClientSession session) {
            this.session = session;
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (msg instanceof Frame frame) {
                sessionManager.onFrameReceived(session, frame);
            }
        }

        @Override
        public void channelWritabilityChanged(ChannelHandlerContext ctx) {
            session.onWritabilityChanged();
            ctx.fireChannelWritabilityChanged();
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            sessionManager.closeSession(session);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            if (cause instanceof ProtocolException pe) {
                SessionManager.sendError(session, 0L, pe.errorCode(), pe.getMessage());
            } else {
                LOGGER.debug("Netty session error on {}: {}", session.sessionId(), cause.getMessage());
            }
            sessionManager.closeSession(session);
        }
    }

    private static final class NettyFrameSink implements FrameSink {
        private final Channel channel;

        NettyFrameSink(Channel channel) {
            this.channel = channel;
        }

        @Override
        public boolean isOpen() {
            return channel.isOpen();
        }

        @Override
        public boolean isWritable() {
            return channel.isWritable();
        }

        @Override
        public void writeAndFlush(Frame frame, boolean allowCompression) {
            if (channel.isActive()) {
                channel.writeAndFlush(new OutboundFrame(frame, allowCompression))
                        .addListener(ChannelFutureListener.FIRE_EXCEPTION_ON_FAILURE);
            }
        }

        @Override
        public void close() {
            if (channel.isOpen()) {
                channel.close();
            }
        }
    }

    private static final class NioFrameSink implements FrameSink {
        private final SocketChannel channel;
        private final Object writeLock = new Object();

        NioFrameSink(SocketChannel channel) {
            this.channel = channel;
        }

        @Override
        public boolean isOpen() {
            return channel.isOpen();
        }

        @Override
        public boolean isWritable() {
            return channel.isOpen();
        }

        @Override
        public void writeAndFlush(Frame frame, boolean allowCompression) {
            byte[] bytes = FrameCodec.encodeToBytes(frame, allowCompression);
            ByteBuffer buf = ByteBuffer.wrap(bytes);
            synchronized (writeLock) {
                try {
                    while (buf.hasRemaining() && channel.isOpen()) {
                        channel.write(buf);
                    }
                } catch (IOException ignored) {
                    close();
                }
            }
        }

        @Override
        public void close() {
            try {
                channel.close();
            } catch (IOException ignored) {
            }
        }
    }
}
