/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.engine.netty;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.handler.codec.http3.DefaultHttp3DataFrame;
import io.netty.handler.codec.http3.DefaultHttp3HeadersFrame;
import io.netty.handler.codec.http3.Http3;
import io.netty.handler.codec.http3.Http3ClientConnectionHandler;
import io.netty.handler.codec.http3.Http3DataFrame;
import io.netty.handler.codec.http3.Http3HeadersFrame;
import io.netty.handler.codec.http3.Http3RequestStreamInboundHandler;
import io.netty.handler.codec.quic.Quic;
import io.netty.handler.codec.quic.QuicChannel;
import io.netty.handler.codec.quic.QuicSslContext;
import io.netty.handler.codec.quic.QuicSslContextBuilder;
import io.netty.handler.codec.quic.QuicStreamChannel;
import io.netty.handler.ssl.util.InsecureTrustManagerFactory;
import io.netty.util.CharsetUtil;
import io.netty.util.ResourceLeakDetector;
import java.io.InputStream;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.Server;
import org.restlet.data.Protocol;
import org.restlet.engine.Engine;
import org.restlet.engine.connector.HttpsServerHelper;

/**
 * Checks what the HTTP/3 server does with the rest of a request body that its call stopped reading:
 * the request streams must still end, so that they give their credit back to the client, which can
 * then open as many streams as it wants over one connection, and no buffer leaks.
 */
class Http3UnreadRequestBodyTestCase {

    /** More exchanges than the 100 concurrent streams that the server allows. */
    private static final int EXCHANGES = 110;

    @TempDir static Path keyStores;

    private final Logger leakLogger = Logger.getLogger(ResourceLeakDetector.class.getName());

    private final List<String> leaks = new CopyOnWriteArrayList<>();

    private final Handler leakHandler =
            new Handler() {
                @Override
                public void publish(LogRecord entry) {
                    if (entry.getMessage() != null && entry.getMessage().contains("LEAK")) {
                        leaks.add(entry.getMessage());
                    }
                }

                @Override
                public void flush() {}

                @Override
                public void close() {}
            };

    private final Semaphore bodyClosed = new Semaphore(0);

    private final Semaphore answer = new Semaphore(0);

    private ResourceLeakDetector.Level level;

    private Server server;

    private EventLoopGroup group;

    private Channel datagramChannel;

    @BeforeAll
    static void requireQuic() {
        assumeTrue(Quic.isAvailable(), "The native QUIC library is not available");
    }

    @BeforeEach
    void setUp() throws InterruptedException {
        Engine.register(false);
        Engine.getInstance().getRegisteredServers().add(new HttpsServerHelper(null));
        group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        level = ResourceLeakDetector.getLevel();
        leakLogger.addHandler(leakHandler);
        ResourceLeakDetector.setLevel(ResourceLeakDetector.Level.PARANOID);
        collectLeaks(5);
        leaks.clear();
    }

    @AfterEach
    void tearDown() throws Exception {
        try {
            if (datagramChannel != null) {
                datagramChannel.close().awaitUninterruptibly(5, TimeUnit.SECONDS);
            }
            group.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS);
            if (server != null) {
                server.stop();
            }
        } finally {
            ResourceLeakDetector.setLevel(level);
            leakLogger.removeHandler(leakHandler);
            Engine.clearThreadLocalVariables();
        }
    }

    /** Has the leaks of the garbage-collected buffers reported, in a few rounds. */
    private static void collectLeaks(int rounds) throws InterruptedException {
        for (int i = 0; i < rounds; i++) {
            System.gc();
            // Collected buffers are reported when the detector tracks a new one.
            ByteBuf probe = ByteBufAllocator.DEFAULT.buffer(1);
            probe.release();
            Thread.sleep(20);
        }
    }

    /**
     * Reads the first chunk of the body only, then closes it, like a streaming call ended early.
     */
    private final Restlet readsTheFirstChunk =
            new Restlet() {
                @Override
                public void handle(Request request, Response response) {
                    try (InputStream body = request.getEntity().getStream()) {
                        body.readNBytes(5);
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                    bodyClosed.release();
                    try {
                        answer.tryAcquire(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    response.setEntity("ok", null);
                }
            };

    private void startServer() throws Exception {
        Context context = new Context();
        context.getAttributes()
                .put("sslContextFactory", NettyServerSniTestCase.factory(keyStores, "localhost"));
        context.getParameters().add("http.transport.protocols", "HTTP1_1,HTTP3");
        // On a busy machine, the UDP port having the number of the ephemeral TCP port may stay
        // taken through the connector's own attempts: try again with a new server.
        for (int attempt = 1; ; attempt++) {
            server = new Server(context, Protocol.HTTPS, 0, readsTheFirstChunk);
            try {
                server.start();
                return;
            } catch (BindException e) {
                server = null;
                if (attempt == 3) {
                    throw e;
                }
            }
        }
    }

    private QuicChannel connect() throws Exception {
        int port = server.getActualPort();
        QuicSslContext sslContext =
                QuicSslContextBuilder.forClient()
                        .trustManager(InsecureTrustManagerFactory.INSTANCE)
                        .applicationProtocols(Http3.supportedApplicationProtocols())
                        .build();
        ChannelHandler codec =
                Http3.newQuicClientCodecBuilder()
                        .sslContext(sslContext)
                        .maxIdleTimeout(30_000, TimeUnit.MILLISECONDS)
                        .initialMaxData(10_000_000)
                        .initialMaxStreamDataBidirectionalLocal(1_000_000)
                        .build();
        datagramChannel =
                new Bootstrap()
                        .group(group)
                        .channel(NioDatagramChannel.class)
                        .handler(codec)
                        .bind(0)
                        .sync()
                        .channel();
        return QuicChannel.newBootstrap(datagramChannel)
                .handler(new Http3ClientConnectionHandler())
                .remoteAddress(new InetSocketAddress("127.0.0.1", port))
                .connect()
                .get(30, TimeUnit.SECONDS);
    }

    /** Posts a body that the call stops reading after its first chunk, and returns the answer. */
    private String exchange(QuicChannel connection, int index) throws Exception {
        CompletableFuture<String> reply = new CompletableFuture<>();
        StringBuilder content = new StringBuilder();
        QuicStreamChannel stream =
                Http3.newRequestStream(
                                connection,
                                new Http3RequestStreamInboundHandler() {
                                    @Override
                                    protected void channelRead(
                                            ChannelHandlerContext ctx, Http3HeadersFrame frame) {
                                        // Only the body matters.
                                    }

                                    @Override
                                    protected void channelRead(
                                            ChannelHandlerContext ctx, Http3DataFrame frame) {
                                        content.append(frame.content().toString(CharsetUtil.UTF_8));
                                        frame.release();
                                    }

                                    @Override
                                    protected void channelInputClosed(ChannelHandlerContext ctx) {
                                        reply.complete(content.toString());
                                    }
                                })
                        .get(10, TimeUnit.SECONDS);
        DefaultHttp3HeadersFrame request = new DefaultHttp3HeadersFrame();
        request.headers()
                .method("POST")
                .path("/")
                .scheme("https")
                .authority("127.0.0.1:" + server.getActualPort());
        stream.write(request);
        stream.writeAndFlush(new DefaultHttp3DataFrame(ascii("first")));
        assertTrue(
                bodyClosed.tryAcquire(10, TimeUnit.SECONDS),
                "Exchange " + index + ": the call read and closed its body");
        // Sent while the call still runs, after it stopped reading the body.
        stream.writeAndFlush(new DefaultHttp3DataFrame(ascii("more")))
                .addListener(QuicStreamChannel.SHUTDOWN_OUTPUT);
        Thread.sleep(20);
        answer.release();
        return reply.get(10, TimeUnit.SECONDS);
    }

    private static ByteBuf ascii(String text) {
        return Unpooled.copiedBuffer(text, StandardCharsets.US_ASCII);
    }

    @Test
    void streamsLeftWithAnUnreadBodyStillEnd() throws Exception {
        startServer();
        QuicChannel connection = connect();
        try {
            for (int i = 1; i <= EXCHANGES; i++) {
                assertEquals("ok", exchange(connection, i), "Exchange " + i);
            }
        } finally {
            connection.close().awaitUninterruptibly(5, TimeUnit.SECONDS);
        }
        server.stop();
        server = null;

        collectLeaks(10);
        assertTrue(leaks.isEmpty(), () -> "Leaked buffers: " + leaks);
    }
}
