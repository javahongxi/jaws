package org.hongxi.jaws.extensions.qos;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.HttpServerCodec;
import org.hongxi.jaws.common.extension.Extension;
import org.hongxi.jaws.common.extension.ExtensionLoader;
import org.hongxi.jaws.common.threadpool.DefaultThreadFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * The QoS management endpoint: a small Netty HTTP server that routes
 * {@code GET /<command>} (also POST) to the SPI-collected {@link QosCommand}
 * set, mirroring Dubbo's dubbo-qos plugin without its telnet legacy.
 * <p>
 * Design points:
 * <ul>
 *   <li>Independent management port (Dubbo uses 22222), never the business
 *       port: the RPC pipeline's flow control, heartbeats and worker pool are
 *       sized for call traffic, and operational requests must not queue behind
 *       or be shed by them.</li>
 *   <li>Off unless explicitly started — {@link #start(String, int)} or
 *       {@link #startFromSystemProperty()} with {@code jaws.qos.port} set —
 *       so an untouched process opens no extra socket.</li>
 *   <li>Command execution hops to a single worker thread; the event loops only
 *       parse HTTP and write the response back. Boss and worker groups are
 *       daemon, so the endpoint never keeps the JVM alive on its own.</li>
 *   <li>Most commands are read-only views; the few that change state are gated
 *       behind {@code confirm=true}. Routing is a flat name lookup, unknown
 *       paths answer 404 with a pointer to the help page.</li>
 * </ul>
 * <p>
 * Typical scenario: a developer or an operations probe runs
 * {@code curl http://127.0.0.1:22222/threadpool} against a live JVM to inspect
 * business pool saturation during an incident.
 *
 * @author shenhongxi
 */
public final class QosServer {

    private static final Logger log = LoggerFactory.getLogger(QosServer.class);

    /** System property carrying the management port; >= 0 enables auto-start (0 = ephemeral). */
    public static final String QOS_PORT_PROPERTY = "jaws.qos.port";
    /** System property that enables auto-start on the default port without naming one. */
    public static final String QOS_ENABLE_PROPERTY = "jaws.qos.enable";
    /** System property carrying the bind address; defaults to loopback. */
    public static final String QOS_HOST_PROPERTY = "jaws.qos.host";
    public static final String DEFAULT_HOST = "127.0.0.1";
    public static final int DEFAULT_PORT = 22222;

    /** Activation key under which QosCommand extensions declare themselves. */
    static final String QOS_KEY = "qos";

    /** Query parameter a write command must carry with value {@code true} to run. */
    static final String CONFIRM_PARAM = "confirm";

    private static volatile QosServer current;

    /** The routing table of the running (or last built) server, for the help command. */
    private static volatile Map<String, QosCommand> registeredCommands = Collections.emptyMap();

    private final String host;
    private volatile int port;
    private volatile Channel serverChannel;
    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    private ExecutorService commandExecutor;

    private QosServer(String host) {
        this.host = host;
    }

    /**
     * Starts the endpoint, once per JVM: a second call returns the running server.
     *
     * @param host bind address, loopback recommended
     * @param port listen port, 0 for an ephemeral one (read it back via {@link #getPort()})
     * @return the running server
     */
    public static synchronized QosServer start(String host, int port) {
        if (current != null) {
            return current;
        }

        List<QosCommand> commands = loadCommands();
        Map<String, QosCommand> table = new LinkedHashMap<>();
        for (QosCommand command : commands) {
            table.put(command.name(), command);
        }
        registeredCommands = Collections.unmodifiableMap(table);

        QosServer server = new QosServer(host);
        server.bind(port, table);
        current = server;
        log.info("QoS server started on {}:{}", host, server.getPort());
        return server;
    }

    /**
     * Convenience auto-start for bootstraps and starters: binds
     * {@code jaws.qos.host} (default loopback) on {@code jaws.qos.port} — an
     * ephemeral port when the value is 0 — or on {@link #DEFAULT_PORT} when
     * only {@code jaws.qos.enable} is set. With neither property the endpoint
     * stays off and nothing is bound.
     *
     * @return the running server, or null when QoS stays disabled
     */
    public static QosServer startFromSystemProperty() {
        int port = Integer.getInteger(QOS_PORT_PROPERTY, -1);
        if (port < 0) {
            if (!Boolean.getBoolean(QOS_ENABLE_PROPERTY)) {
                return null;
            }
            port = DEFAULT_PORT;
        }
        return start(System.getProperty(QOS_HOST_PROPERTY, DEFAULT_HOST), port);
    }

    /**
     * Stops and clears the running endpoint if any; safe to call repeatedly.
     */
    public static synchronized void stop() {
        QosServer server = current;
        if (server == null) {
            return;
        }
        current = null;
        server.doStop();
        registeredCommands = Collections.emptyMap();
        log.info("QoS server stopped");
    }

    /**
     * @return the running server, or null while QoS is disabled
     */
    public static QosServer current() {
        return current;
    }

    /**
     * @return the immutable command routing table, empty while no server is running
     */
    public static Map<String, QosCommand> registeredCommands() {
        return registeredCommands;
    }

    public int getPort() {
        return port;
    }

    /**
     * Submits a task to the command worker. Package-private seam that lets
     * tests observe which thread command bodies actually run on.
     */
    void executeOnWorker(Runnable task) {
        commandExecutor.execute(task);
    }

    private void bind(int bindPort, Map<String, QosCommand> table) {
        // Daemon event loops: the QoS endpoint is a guest in the process and
        // must never hold the JVM open on its own.
        bossGroup = new NioEventLoopGroup(1, new DefaultThreadFactory("JawsQosBoss", true));
        workerGroup = new NioEventLoopGroup(1, new DefaultThreadFactory("JawsQosWorker", true));
        commandExecutor = Executors.newSingleThreadExecutor(
                new DefaultThreadFactory("JawsQosCommand", true));
        try {
            ServerBootstrap bootstrap = new ServerBootstrap()
                    .group(bossGroup, workerGroup)
                    .channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            ch.pipeline()
                                    .addLast(new HttpServerCodec())
                                    .addLast(new HttpObjectAggregator(64 * 1024))
                                    .addLast(new QosCommandHandler(table));
                        }
                    });
            serverChannel = bootstrap.bind(new InetSocketAddress(host, bindPort))
                    .syncUninterruptibly().channel();
            port = ((InetSocketAddress) serverChannel.localAddress()).getPort();
        } catch (RuntimeException e) {
            doStop();
            throw e;
        }
    }

    private void doStop() {
        if (serverChannel != null) {
            serverChannel.close().syncUninterruptibly();
            serverChannel = null;
        }
        if (bossGroup != null) {
            bossGroup.shutdownGracefully(0, 100, TimeUnit.MILLISECONDS);
            bossGroup = null;
        }
        if (workerGroup != null) {
            workerGroup.shutdownGracefully(0, 100, TimeUnit.MILLISECONDS);
            workerGroup = null;
        }
        if (commandExecutor != null) {
            commandExecutor.shutdownNow();
            commandExecutor = null;
        }
    }

    /**
     * Collects every QosCommand registered in the SPI file under the "qos"
     * activation key, ordered by the numeric order of its Extension annotation.
     */
    private static List<QosCommand> loadCommands() {
        ExtensionLoader<QosCommand> loader = ExtensionLoader.getExtensionLoader(QosCommand.class);
        List<QosCommand> commands = new ArrayList<>();
        for (String name : loader.getExtensionNames(QOS_KEY)) {
            QosCommand command = loader.getExtension(name);
            if (command != null) {
                commands.add(command);
            }
        }
        commands.sort((c1, c2) -> orderOf(c1) - orderOf(c2));
        return commands;
    }

    private static int orderOf(QosCommand command) {
        Extension extension = command.getClass().getAnnotation(Extension.class);
        return extension != null ? extension.order() : 20;
    }

    /**
     * Maps an HTTP request to a command: the first path segment selects it,
     * the root path selects help, and the query string arrives URL-decoded as
     * the parameter map. Execution is handed to the command worker so a slow
     * view never blocks the event loop; the response closes the connection.
     */
    private final class QosCommandHandler extends SimpleChannelInboundHandler<FullHttpRequest> {

        private final Map<String, QosCommand> table;

        QosCommandHandler(Map<String, QosCommand> table) {
            this.table = table;
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest request) {
            if (request.method() != HttpMethod.GET && request.method() != HttpMethod.POST) {
                respond(ctx.channel(), HttpResponseStatus.METHOD_NOT_ALLOWED,
                        "405 Method Not Allowed: use GET or POST\n");
                return;
            }

            String uri = request.uri();
            int queryAt = uri.indexOf('?');
            String path = queryAt >= 0 ? uri.substring(0, queryAt) : uri;
            Map<String, String> params = queryAt >= 0
                    ? parseQuery(uri.substring(queryAt + 1)) : Collections.emptyMap();

            String name = path.startsWith("/") ? path.substring(1) : path;
            if (name.isEmpty()) {
                name = HelpCommand.NAME;
            }
            QosCommand command = table.get(name);
            if (command == null) {
                respond(ctx.channel(), HttpResponseStatus.NOT_FOUND,
                        "404 Unknown command: /" + name + "\nRun 'curl http://" + host + ":" + port
                                + "/help' for the command list\n");
                return;
            }
            // A state-changing command must be explicitly confirmed, so a probe
            // or a browser prefetch cannot take a provider out of rotation.
            if (!command.readOnly() && !"true".equalsIgnoreCase(params.get(CONFIRM_PARAM))) {
                respond(ctx.channel(), HttpResponseStatus.BAD_REQUEST,
                        "400 Command /" + name + " changes state; re-send with " + CONFIRM_PARAM + "=true\n");
                return;
            }

            final Channel channel = ctx.channel();
            final QosCommand chosen = command;
            commandExecutor.execute(() -> {
                String body;
                HttpResponseStatus status = HttpResponseStatus.OK;
                try {
                    body = chosen.execute(params);
                } catch (Throwable t) {
                    log.warn("QoS command failed: /{}", chosen.name(), t);
                    body = "500 Command failed: " + t.getMessage() + "\n";
                    status = HttpResponseStatus.INTERNAL_SERVER_ERROR;
                }
                respond(channel, status, body);
            });
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            // Malformed HTTP or a handler bug: the endpoint has nothing worth
            // keeping on this connection, drop it quietly with one log line.
            log.debug("QoS connection failed", cause);
            ctx.close();
        }
    }

    private static Map<String, String> parseQuery(String query) {
        Map<String, String> params = new LinkedHashMap<>();
        for (String pair : query.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String key = eq >= 0 ? pair.substring(0, eq) : pair;
            String value = eq >= 0 ? pair.substring(eq + 1) : "";
            params.put(URLDecoder.decode(key, StandardCharsets.UTF_8),
                    URLDecoder.decode(value, StandardCharsets.UTF_8));
        }
        return params;
    }

    private static void respond(Channel channel, HttpResponseStatus status, String body) {
        if (!channel.isActive()) {
            return;
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        FullHttpResponse response = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1, status, Unpooled.wrappedBuffer(bytes));
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/plain; charset=UTF-8");
        response.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, bytes.length);
        HttpUtil.setKeepAlive(response, false);
        channel.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE);
    }
}
