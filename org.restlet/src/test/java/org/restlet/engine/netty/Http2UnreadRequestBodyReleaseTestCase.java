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

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.http2.DefaultHttp2DataFrame;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.DefaultHttp2HeadersFrame;
import io.netty.handler.codec.http2.Http2DataFrame;
import io.netty.handler.codec.http2.Http2FrameCodecBuilder;
import io.netty.handler.codec.http2.Http2HeadersFrame;
import io.netty.handler.codec.http2.Http2MultiplexHandler;
import io.netty.handler.codec.http2.Http2StreamChannel;
import io.netty.handler.codec.http2.Http2StreamChannelBootstrap;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.ResourceLeakDetector;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.Server;
import org.restlet.data.Protocol;
import org.restlet.engine.Engine;
import org.restlet.engine.connector.HttpServerHelper;

/**
 * Checks that the HTTP/2 server releases the request body frames that arrive after the call stopped
 * reading its body, such as the empty frame that ends the stream (#1824): the stream channel only
 * closes once its queued frames are read.
 */
class Http2UnreadRequestBodyReleaseTestCase {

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

    private ResourceLeakDetector.Level level;

    private EventLoopGroup group;

    private Server server;

    @BeforeEach
    void setUp() throws InterruptedException {
        Engine.register(false);
        Engine.getInstance().getRegisteredServers().add(new HttpServerHelper(null));
        level = ResourceLeakDetector.getLevel();
        leakLogger.addHandler(leakHandler);
        // Each buffer is tracked from now on, and the leaks of earlier tests set aside.
        ResourceLeakDetector.setLevel(ResourceLeakDetector.Level.PARANOID);
        collectLeaks(5);
        leaks.clear();
    }

    @AfterEach
    void tearDown() throws Exception {
        try {
            if (group != null) {
                group.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
            }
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

    @Test
    void theFramesEndingABodyLeftUnreadAreReleased() throws Exception {
        CountDownLatch bodyClosed = new CountDownLatch(1);
        CountDownLatch answer = new CountDownLatch(1);
        Context context = new Context();
        context.getParameters().set("http.transport.protocol", "HTTP2");
        server =
                new Server(
                        context,
                        Protocol.HTTP,
                        0,
                        new Restlet() {
                            @Override
                            public void handle(Request request, Response response) {
                                // Reads the first chunk only, then closes the body, like a
                                // streaming call ended early.
                                try (InputStream body = request.getEntity().getStream()) {
                                    body.readNBytes(5);
                                } catch (Exception e) {
                                    throw new IllegalStateException(e);
                                }
                                bodyClosed.countDown();
                                try {
                                    answer.await(10, TimeUnit.SECONDS);
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                                response.setEntity("ok", null);
                            }
                        });
        server.start();

        CountDownLatch answered = new CountDownLatch(1);
        StringBuilder reply = new StringBuilder();
        Http2StreamChannel stream = openStream(server.getActualPort(), reply, answered);
        stream.writeAndFlush(
                new DefaultHttp2HeadersFrame(
                        new DefaultHttp2Headers()
                                .method("POST")
                                .path("/")
                                .scheme("http")
                                .authority("localhost:" + server.getActualPort()),
                        false));
        stream.writeAndFlush(new DefaultHttp2DataFrame(ascii("first"), false));
        assertTrue(bodyClosed.await(10, TimeUnit.SECONDS), "The call read and closed its body");

        // Sent while the call still runs: the server stopped reading the body, so they wait in
        // the stream channel.
        stream.writeAndFlush(new DefaultHttp2DataFrame(ascii("more"), false));
        stream.writeAndFlush(new DefaultHttp2DataFrame(Unpooled.EMPTY_BUFFER, true));
        Thread.sleep(300);
        answer.countDown();

        assertTrue(answered.await(10, TimeUnit.SECONDS), "The response ended");
        assertEquals("ok", reply.toString());
        stream.parent().close().sync();
        server.stop();
        server = null;

        collectLeaks(10);
        assertTrue(leaks.isEmpty(), () -> "Leaked buffers: " + leaks);
    }

    private static ByteBuf ascii(String text) {
        return Unpooled.copiedBuffer(text, StandardCharsets.US_ASCII);
    }

    /** Connects with HTTP/2 prior knowledge and opens a stream collecting the response body. */
    private Http2StreamChannel openStream(int port, StringBuilder reply, CountDownLatch answered)
            throws InterruptedException {
        group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        Channel connection =
                new Bootstrap()
                        .group(group)
                        .channel(NioSocketChannel.class)
                        .handler(
                                new ChannelInitializer<SocketChannel>() {
                                    @Override
                                    protected void initChannel(SocketChannel channel) {
                                        channel.pipeline()
                                                .addLast(
                                                        Http2FrameCodecBuilder.forClient().build(),
                                                        new Http2MultiplexHandler(
                                                                new ChannelInboundHandlerAdapter()));
                                    }
                                })
                        .connect("localhost", port)
                        .sync()
                        .channel();
        return new Http2StreamChannelBootstrap(connection)
                .handler(
                        new ChannelInboundHandlerAdapter() {
                            @Override
                            public void channelRead(ChannelHandlerContext ctx, Object msg) {
                                try {
                                    if (msg instanceof Http2DataFrame data) {
                                        reply.append(
                                                data.content().toString(StandardCharsets.US_ASCII));
                                        if (data.isEndStream()) {
                                            answered.countDown();
                                        }
                                    } else if (msg instanceof Http2HeadersFrame headers
                                            && headers.isEndStream()) {
                                        answered.countDown();
                                    }
                                } finally {
                                    ReferenceCountUtil.release(msg);
                                }
                            }
                        })
                .open()
                .sync()
                .getNow();
    }
}
