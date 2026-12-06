package org.hongxi.jaws.transport.http2;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.codec.http2.DefaultHttp2GoAwayFrame;
import io.netty.handler.codec.http2.Http2Error;
import io.netty.handler.codec.http2.Http2FrameCodecBuilder;
import io.netty.handler.codec.http2.Http2MultiplexHandler;
import io.netty.handler.flush.FlushConsolidationHandler;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.handler.ssl.ApplicationProtocolConfig;
import io.netty.handler.ssl.ApplicationProtocolNames;
import io.netty.handler.ssl.ClientAuth;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslProvider;
import io.netty.util.concurrent.GlobalEventExecutor;
import org.hongxi.jaws.common.UrlParam;
import org.hongxi.jaws.rpc.URL;
import org.hongxi.jaws.transport.AbstractNettyServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;

/**
 * Base class for HTTP/2 based servers, adding the HTTP/2-specific parts on top
 * of {@link AbstractNettyServer}: the {@code Http2FrameCodec} +
 * {@code Http2MultiplexHandler} pipeline, connection tracking with GOAWAY on
 * graceful shutdown, and optional TLS with ALPN.
 * <p>
 * Subclasses implement {@link #initStreamChannel(io.netty.channel.Channel)}
 * to install their per-stream handler — this is where the protocol semantics
 * live (jaws payload encoding for {@link Http2Server}, gRPC wire format for
 * the wire module's server). The pipeline assembled here is:
 * <pre>
 *   [ssl] → flush_consolidation → http2_codec → http2_multiplex → stream_teardown → exception_handler
 * </pre>
 * where {@code stream_teardown} closes whatever stream channels are still open
 * when the connection dies (the per-stream handlers hang off the multiplex).
 * <p>
 * Speaks plain h2c (HTTP/2 prior-knowledge) by default; TLS is enabled when
 * {@code sslCertChain} and {@code sslPrivateKey} are configured on the URL.
 * When {@code sslTrustCert} is additionally configured, the server requires
 * clients to present a certificate signed by the trusted CA (mutual TLS).
 *
 * @author shenhongxi
 */
public abstract class AbstractHttp2Server extends AbstractNettyServer {
    private static final Logger log = LoggerFactory.getLogger(AbstractHttp2Server.class);

    /** Tracks all active connection channels for GOAWAY on graceful shutdown. */
    private final ChannelGroup connectionChannels;

    private SslContext sslContext;

    protected AbstractHttp2Server(URL url, String serverName) {
        super(url, serverName);
        this.connectionChannels = new DefaultChannelGroup(
                serverName.toLowerCase() + "-connections", GlobalEventExecutor.INSTANCE);
    }

    /**
     * View of one tracked connection channel, for tests that must kill the TCP
     * connection itself instead of closing the server politely. Protected so a
     * subclass in another package can hand it to its own tests without widening
     * the public API.
     *
     * @return an active connection channel, or null if none was opened yet
     */
    protected io.netty.channel.Channel firstConnectionChannel() {
        return connectionChannels.isEmpty() ? null : connectionChannels.iterator().next();
    }

    /**
     * Install the protocol-specific handler for a newly opened HTTP/2 stream.
     * Called once per stream by the multiplex handler; the implementation
     * typically adds exactly one inbound handler to the stream channel
     * pipeline and hands business work to {@link #serverExecutor}.
     *
     * @param streamChannel the channel representing this HTTP/2 stream
     */
    protected abstract void initStreamChannel(io.netty.channel.Channel streamChannel);

    /**
     * Hook for optional channel-level handlers, invoked between
     * {@code http2_codec} and {@code http2_multiplex}. Default no-op;
     * subclasses may install e.g. a keepalive PING policy guard. Handlers
     * must use {@code acceptInboundMessage} filtering — stream frames still
     * pass through this point.
     *
     * @param pipeline the connection channel pipeline
     */
    protected void addOptionalChannelHandlers(ChannelPipeline pipeline) {
        // no-op by default
    }

    /**
     * Hook to customize the HTTP/2 frame codec builder before it is built.
     * Subclasses may override to set parameters such as
     * {@code maxHeaderListSize} (inbound metadata size limit).
     *
     * @param builder the codec builder with default settings
     * @return the customized builder (may be the same instance)
     */
    protected Http2FrameCodecBuilder configureHttp2Codec(Http2FrameCodecBuilder builder) {
        // Advertise an 8 MiB stream window (aligned with Dubbo TripleConfig):
        // the protocol default 64 KiB throttles bulk streams on non-trivial RTT
        return builder.initialSettings(new io.netty.handler.codec.http2.Http2Settings()
                .initialWindowSize(Http2Constants.INITIAL_WINDOW_SIZE));
    }

    @Override
    protected void onOpen() {
        // Initialize TLS if configured
        sslContext = buildSslContext();
        if (sslContext != null) {
            String trustCert = url.getParameter(UrlParam.Transport.SSL_TRUST_CERT);
            boolean mutualTls = trustCert != null && !trustCert.isEmpty();
            log.info("{} server TLS enabled with ALPN h2{}: url={}", serverName,
                    mutualTls ? " (mTLS)" : "", url);
        }
    }

    @Override
    protected void initChannel(SocketChannel ch) {
        ChannelPipeline pipeline = ch.pipeline();

        // Add TLS if configured
        if (sslContext != null) {
            pipeline.addLast("ssl", sslContext.newHandler(ch.alloc()));
        }

        // Collapse per-message flushes from business-thread response writes into
        // one flush per event-loop turn (teardown paths flush pending writes).
        pipeline.addLast(Http2PipelineSupport.FLUSH_CONSOLIDATION,
                new FlushConsolidationHandler(64, true));

        pipeline.addLast("http2_codec", configureHttp2Codec(Http2FrameCodecBuilder.forServer()).build());

        // Optional channel-level handlers installed by the subclass
        // (e.g. gRPC keepalive PING permitting on the wire server)
        addOptionalChannelHandlers(pipeline);

        // Every stream channel of this connection. The multiplex handler only
        // closes children when the codec reports their streams CLOSED, and the
        // teardown paths below (and subclass handlers such as harbor's GOAWAY
        // observer) remove http2_codec before the connection closes — after
        // that removal no stream event ever reaches the children, so they would
        // sit open until GC collects them unreleased. Tracking them here lets
        // the connection's channelInactive close whatever is left.
        ChannelGroup streamChannels = new DefaultChannelGroup(GlobalEventExecutor.INSTANCE);
        pipeline.addLast("http2_multiplex", new Http2MultiplexHandler(
                new ChannelInitializer<>() {
                    @Override
                    protected void initChannel(io.netty.channel.Channel streamChannel) {
                        initStreamChannel(streamChannel);
                        streamChannels.add(streamChannel);
                    }
                }));

        // The last resort for stream teardown: when the connection goes away,
        // every stream still open must receive channelInactive so its handler
        // can release buffers and give back its in-flight slot. Closing an
        // already-closed child is a no-op, so this coexists with the codec's
        // own stream closure on the paths where the codec is still present.
        pipeline.addLast("stream_teardown", new ChannelInboundHandlerAdapter() {
            @Override
            public void channelInactive(ChannelHandlerContext ctx) {
                streamChannels.close();
                ctx.fireChannelInactive();
            }
        });

        // Add exception handler to gracefully handle expected client disconnects
        // (Connection reset, Broken pipe, etc.) without propagating to the
        // Http2ConnectionHandler which would attempt a GOAWAY and log the failure.
        pipeline.addLast("exception_handler", new ChannelInboundHandlerAdapter() {
            @Override
            public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                if (cause instanceof IOException || cause.getCause() instanceof IOException) {
                    log.debug("client disconnected: {} error={}",
                            ctx.channel().remoteAddress(), cause.getMessage());
                    // Remove the HTTP/2 codec before closing so that
                    // Http2ConnectionHandler does not attempt to send GOAWAY
                    // on the broken socket (which would log "Sending GOAWAY
                    // failed" with a noisy stack trace). Presence-checked:
                    // another teardown path (e.g. a GOAWAY-handling handler)
                    // may have removed it already, and throwing from here
                    // would bury the actual disconnect in a Netty warning.
                    Http2PipelineSupport.removeIfExists(ctx.pipeline(),
                            Http2PipelineSupport.HTTP2_CODEC);
                    ctx.close();
                    return;
                }
                log.error("channel exception: {}", ctx.channel().remoteAddress(), cause);
                ctx.close();
            }
        });

        // Track connection channel for GOAWAY on shutdown
        connectionChannels.add(ch);
    }

    @Override
    protected void stopAcceptExtra() {
        // Send GOAWAY to all active connections so clients stop opening new
        // streams on this server and migrate to other backends.
        if (!connectionChannels.isEmpty()) {
            int count = 0;
            for (io.netty.channel.Channel ch : connectionChannels) {
                if (ch.isActive()) {
                    ch.writeAndFlush(new DefaultHttp2GoAwayFrame(Http2Error.NO_ERROR))
                            .addListener(f -> {
                                if (!f.isSuccess()) {
                                    log.debug("GOAWAY write failed (client likely disconnected): {}",
                                            f.cause().getMessage());
                                }
                            });
                    count++;
                }
            }
            log.info("{} server sent GOAWAY to {} active connections, url={}", serverName, count, url);
        }
    }

    @Override
    protected void closeConnections() {
        connectionChannels.close();
    }

    /**
     * Build an {@link SslContext} for TLS if cert and key are configured.
     * Uses ALPN to negotiate HTTP/2. When {@code sslTrustCert} is set, the
     * server requires client certificates signed by the trusted CA (mTLS).
     *
     * @return the SslContext, or null if TLS is not configured
     */
    private SslContext buildSslContext() {
        String certChain = url.getParameter(UrlParam.Transport.SSL_CERT_CHAIN);
        String privateKey = url.getParameter(UrlParam.Transport.SSL_PRIVATE_KEY);
        if (certChain == null || certChain.isEmpty() || privateKey == null || privateKey.isEmpty()) {
            return null;
        }
        String trustCert = url.getParameter(UrlParam.Transport.SSL_TRUST_CERT);
        boolean mutualTls = trustCert != null && !trustCert.isEmpty();
        try {
            SslContextBuilder builder = SslContextBuilder.forServer(new File(certChain), new File(privateKey))
                    .sslProvider(SslProvider.JDK);
            if (mutualTls) {
                builder.trustManager(new File(trustCert))
                        .clientAuth(ClientAuth.REQUIRE);
            }
            return builder
                    .applicationProtocolConfig(new ApplicationProtocolConfig(
                            ApplicationProtocolConfig.Protocol.ALPN,
                            ApplicationProtocolConfig.SelectorFailureBehavior.NO_ADVERTISE,
                            ApplicationProtocolConfig.SelectedListenerFailureBehavior.ACCEPT,
                            ApplicationProtocolNames.HTTP_2))
                    .build();
        } catch (Exception e) {
            throw new RuntimeException("Failed to build SSL context: certChain=" + certChain
                    + ", privateKey=" + privateKey
                    + (mutualTls ? ", trustCert=" + trustCert + " (mTLS)" : ""), e);
        }
    }
}
