package org.hongxi.jaws.transport;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import org.hongxi.jaws.common.UrlParam;
import org.hongxi.jaws.common.threadpool.AbortPolicyWithStats;
import org.hongxi.jaws.common.threadpool.DefaultThreadFactory;
import org.hongxi.jaws.common.threadpool.EagerThreadPoolExecutor;
import org.hongxi.jaws.common.threadpool.ThreadPoolIndex;
import org.hongxi.jaws.rpc.URL;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Base implementation of {@link Server} for Netty-based servers, holding
 * the bound {@link URL}, the volatile {@link ChannelState} lifecycle flag,
 * and everything that is protocol independent: the boss/worker event loops,
 * the business thread pool, the {@code ServerBootstrap} bind skeleton,
 * graceful shutdown with draining of in-flight requests, and failure cleanup
 * on open/close errors.
 * <p>
 * Subclasses implement {@link #initChannel(SocketChannel)} to assemble the
 * per-connection pipeline — this is where the protocol semantics live
 * (jaws binary protocol for {@link org.hongxi.jaws.transport.netty.NettyServer},
 * {@code Http2FrameCodec} + multiplex for
 * {@link org.hongxi.jaws.transport.http2.AbstractHttp2Server}).
 * <p>
 * Boss/worker event loop threads are created as non-daemon (via
 * {@link DefaultThreadFactory}) so the JVM stays alive after the main thread
 * exits.
 *
 * @author shenhongxi
 */
public abstract class AbstractNettyServer implements Server {
    private static final Logger log = LoggerFactory.getLogger(AbstractNettyServer.class);

    protected final URL url;

    /** Human-readable server name used in log messages and thread names. */
    protected final String serverName;

    protected EventLoopGroup bossGroup;
    protected EventLoopGroup workerGroup;
    // volatile: written under the instance lock in open(), read lock-free in stopAccept()
    protected volatile io.netty.channel.Channel serverChannel;
    protected volatile ChannelState state = ChannelState.UNINIT;
    protected ExecutorService serverExecutor;
    /** Name the business pool is published under in {@link ThreadPoolIndex}; null once closed. */
    private String poolName;

    /** Tracks in-flight business requests for graceful shutdown draining. */
    protected final AtomicInteger inflightRequests = new AtomicInteger(0);

    /**
     * Cleared by {@link #stopAccept()} and consulted by every request accept
     * path. Closing the listening socket does nothing to connections that are
     * already open, so without this gate those connections keep feeding new
     * work into the very counter {@link #drainInflightRequests(long)} is
     * waiting to reach zero: the drain window then bounds only how long we
     * wait, never what we wait for.
     */
    protected final AtomicBoolean accepting = new AtomicBoolean(true);

    /** Accepted connections still open; the denominator of the connection cap. */
    private final AtomicInteger openConnections = new AtomicInteger(0);
    /** Ceiling read once in {@link #open()}; {@code maxServerConnections}. */
    private int maxConnections;

    protected AbstractNettyServer(URL url, String serverName) {
        this.url = url;
        this.serverName = serverName;
    }

    @Override
    public synchronized boolean open() {
        if (isAvailable()) {
            log.debug("{} server already open, url={}", serverName, url);
            return true;
        }

        // Business pool aligned across transports: bounded and config-driven
        // (minWorkerThreads/maxWorkerThreads/workerQueueSize). The rejection
        // policy logs pool statistics and throws, so the pipeline handler
        // holding the request context can answer with an error response
        // (fail fast) instead of queuing or dropping the request.
        EagerThreadPoolExecutor executor = new EagerThreadPoolExecutor(
                url.getIntParameter(UrlParam.Server.MIN_WORKER_THREADS),
                url.getIntParameter(UrlParam.Server.MAX_WORKER_THREADS),
                EagerThreadPoolExecutor.DEFAULT_KEEPALIVE_MILLIS, TimeUnit.MILLISECONDS,
                url.getIntParameter(UrlParam.Server.WORKER_QUEUE_SIZE),
                new DefaultThreadFactory(serverName + "-" + url.getHostPort(), true),
                new AbortPolicyWithStats(serverName + "-" + url.getHostPort()));
        executor.prestartAllCoreThreads();
        serverExecutor = executor;
        // Publish the live pool for operational views (QoS) under the same name
        // the threads and the rejection log carry.
        poolName = serverName + "-" + url.getHostPort();
        ThreadPoolIndex.register(poolName, executor);
        maxConnections = url.getIntParameter(UrlParam.Server.MAX_CONNECTIONS);

        // Non-daemon event loops keep the JVM alive after main() exits.
        bossGroup = new NioEventLoopGroup(1,
                new DefaultThreadFactory(serverName + "Boss-" + url.getHostPort(), false));
        workerGroup = new NioEventLoopGroup(0,
                new DefaultThreadFactory(serverName + "Worker-" + url.getHostPort(), false));

        try {
            onOpen();

            ServerBootstrap bootstrap = new ServerBootstrap()
                    .group(bossGroup, workerGroup)
                    .channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) throws Exception {
                            if (openConnections.incrementAndGet() > maxConnections) {
                                // Refuse at accept time rather than half-open the
                                // connection: an installed pipeline that never
                                // serves a request would hold a worker and hide
                                // the ceiling from the caller.
                                log.warn("{} reached maxServerConnections={}, refusing: remote={}",
                                        serverName, maxConnections, ch.remoteAddress());
                                ch.close();
                                openConnections.decrementAndGet();
                                return;
                            }
                            ch.closeFuture().addListener(f -> openConnections.decrementAndGet());
                            AbstractNettyServer.this.initChannel(ch);
                        }
                    })
                    .childOption(ChannelOption.TCP_NODELAY, true)
                    .childOption(ChannelOption.SO_KEEPALIVE, true);

            ChannelFuture channelFuture = bootstrap
                    .bind(new InetSocketAddress(url.getPort()))
                    .syncUninterruptibly();
            serverChannel = channelFuture.channel();
            state = ChannelState.ALIVE;
            log.info("{} server started on port {}: url={}", serverName, url.getPort(), url);
        } catch (Exception e) {
            cleanup();
            throw new RuntimeException("Failed to start " + serverName + " server on port " + url.getPort(), e);
        }

        return true;
    }

    /**
     * Assemble the per-connection pipeline for a newly accepted channel.
     *
     * @param ch the newly accepted connection channel
     */
    protected abstract void initChannel(SocketChannel ch);

    /**
     * Hook called inside {@link #open()} after the event loops and business
     * pool are ready but before the bind, for subclass-specific preparation
     * (e.g. building an SSL context or a sharable pipeline handler).
     * Failures thrown here trigger the same cleanup as a bind failure.
     */
    protected void onOpen() {
        // no-op by default
    }

    /**
     * Hook for extra steps in {@link #stopAccept()} after the listening
     * socket is closed, e.g. sending GOAWAY on existing HTTP/2 connections.
     */
    protected void stopAcceptExtra() {
        // no-op by default
    }

    /**
     * Hook to release protocol-specific connection resources during
     * {@link #close(int)} and failure cleanup, e.g. tracked connection
     * channels of an HTTP/2 server. Called before the event loops are shut
     * down, so the close it issues still reaches a live executor.
     */
    protected void closeConnections() {
        // no-op by default
    }

    @Override
    public synchronized void close() {
        close(0);
    }

    @Override
    public synchronized void close(int timeout) {
        if (state.isCloseState()) return;

        int waitMs = timeout > 0 ? timeout : url.getIntParameter(UrlParam.Server.GRACEFUL_SHUTDOWN_TIMEOUT);
        try {
            if (serverChannel != null) {
                serverChannel.close().syncUninterruptibly();
                serverChannel = null;
            }
            // Tracked connections go first, while their event loops can still
            // run the close: once shutdownGracefully has terminated them every
            // task submitted to them is rejected, so a close issued from here
            // on never lands — it only logs a RejectedExecutionException and
            // leaves the peer holding a socket that will never see a FIN.
            closeConnections();
            if (bossGroup != null) {
                bossGroup.shutdownGracefully(0, waitMs, TimeUnit.MILLISECONDS).syncUninterruptibly();
                bossGroup = null;
            }
            if (workerGroup != null) {
                workerGroup.shutdownGracefully(0, waitMs, TimeUnit.MILLISECONDS).syncUninterruptibly();
                workerGroup = null;
            }
            if (serverExecutor != null) {
                unregisterPool();
                serverExecutor.shutdown();
                serverExecutor = null;
            }
            state = ChannelState.CLOSE;
            log.info("{} server closed: url={}", serverName, url);
        } catch (Exception e) {
            log.error("{} server close error: url={}", serverName, url, e);
            cleanup();
            state = ChannelState.CLOSE;
        }
    }

    private void cleanup() {
        if (serverChannel != null) {
            serverChannel.close();
            serverChannel = null;
        }
        // Same ordering as close(int): the connections must be closed while
        // their event loops are still able to run the task.
        closeConnections();
        if (bossGroup != null) {
            bossGroup.shutdownGracefully();
            bossGroup = null;
        }
        if (workerGroup != null) {
            workerGroup.shutdownGracefully();
            workerGroup = null;
        }
        if (serverExecutor != null) {
            unregisterPool();
            serverExecutor.shutdownNow();
            serverExecutor = null;
        }
    }

    private void unregisterPool() {
        if (poolName != null) {
            ThreadPoolIndex.unregister(poolName);
            poolName = null;
        }
    }

    @Override
    public URL getUrl() {
        return url;
    }

    @Override
    public boolean isAvailable() {
        return state.isAliveState();
    }

    @Override
    public void stopAccept() {
        // Close the gate before touching the socket: a request that races with
        // this method on an existing connection must be refused rather than
        // served after we decided to start draining.
        accepting.set(false);
        if (serverChannel != null && serverChannel.isOpen()) {
            // Close the listening socket only; existing connections and
            // in-flight requests are left untouched so they can drain naturally.
            serverChannel.close();
            log.info("{} server stopAccept: no longer accepting new connections, url={}", serverName, url);
        }
        stopAcceptExtra();
    }

    @Override
    public void drainInflightRequests(long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (inflightRequests.get() > 0 && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        int remaining = inflightRequests.get();
        if (remaining > 0) {
            log.warn("Graceful shutdown timeout reached, {} requests still in-flight, uri={}",
                    remaining, url.getUri());
        } else {
            log.info("All in-flight requests completed before shutdown, uri={}", url.getUri());
        }
    }

    /**
     * @return the number of in-flight business requests, for monitoring and testing
     */
    public int getInflightRequestCount() {
        return inflightRequests.get();
    }

    /**
     * @return whether this server still takes on new requests; {@code false}
     *         from {@link #stopAccept()} until the process exits
     */
    public boolean isAccepting() {
        return accepting.get();
    }
}
