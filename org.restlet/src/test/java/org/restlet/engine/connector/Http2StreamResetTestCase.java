/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.engine.connector;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http2.DefaultHttp2DataFrame;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.DefaultHttp2HeadersFrame;
import io.netty.handler.codec.http2.DefaultHttp2ResetFrame;
import io.netty.handler.codec.http2.Http2FrameCodecBuilder;
import io.netty.handler.codec.http2.Http2HeadersFrame;
import io.netty.handler.codec.http2.Http2MultiplexHandler;
import io.netty.handler.codec.http2.Http2StreamChannel;
import io.netty.util.ReferenceCountUtil;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Client;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.Method;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import org.restlet.engine.Engine;

/**
 * An HTTP/2 stream reset by the server is reported to the client with its RST_STREAM error code, as
 * a {@link StreamResetException}, rather than as a connection closed by the peer, and leaves the
 * connection usable.
 */
class Http2StreamResetTestCase {

    private EventLoopGroup group;

    private Client client;

    private String base;

    private final AtomicInteger connections = new AtomicInteger();

    @BeforeEach
    void setUp() throws Exception {
        Engine.clearThreadLocalVariables();
        Engine.register(false);
        Engine.getInstance().getRegisteredClients().add(new HttpClientHelper(null));
        base = "http://localhost:" + startServer();
        Context context = new Context();
        context.getParameters().add("httpClientTransportMode", "HTTP2");
        client = new Client(context, Protocol.HTTP);
        client.start();
    }

    @AfterEach
    void tearDown() throws Exception {
        try {
            client.stop();
        } finally {
            group.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
            Engine.clearThreadLocalVariables();
        }
    }

    @Test
    void aResetBeforeTheResponseHeadIsReportedWithItsCode() throws Exception {
        Request request = new Request(Method.GET, base + "/reset/7");
        Response response = client.handle(request);
        assertEquals(Status.CONNECTOR_ERROR_COMMUNICATION, response.getStatus());
        var reset =
                assertInstanceOf(StreamResetException.class, response.getStatus().getThrowable());
        assertEquals(7, reset.getErrorCode());
        assertEquals(
                "HTTP/2 stream reset by peer with error code REFUSED_STREAM", reset.getMessage());
        assertEquals(
                reset,
                request.getDisconnectSignal().toCompletableFuture().get(10, TimeUnit.SECONDS));
        assertEquals("ok", client.handle(new Request(Method.GET, base + "/ok")).getEntityAsText());
        assertEquals(1, connections.get(), "The reset stream left the connection usable");
    }

    @Test
    void aResetDuringTheResponseBodyFailsItsReadWithItsCode() throws Exception {
        Response response = client.handle(new Request(Method.GET, base + "/late/66"));
        assertEquals(Status.SUCCESS_OK, response.getStatus());
        InputStream body = response.getEntity().getStream();
        var received = new java.io.ByteArrayOutputStream();
        var reset =
                assertThrows(
                        StreamResetException.class,
                        () -> {
                            for (int b = body.read(); b >= 0; b = body.read()) {
                                received.write(b);
                            }
                        });
        assertArrayEquals(
                "partial".getBytes(StandardCharsets.US_ASCII),
                received.toByteArray(),
                received::toString);
        assertEquals(66, reset.getErrorCode());
        assertEquals("HTTP/2 stream reset by peer with error code 66", reset.getMessage());
        response.getEntity().release();
        assertEquals("ok", client.handle(new Request(Method.GET, base + "/ok")).getEntityAsText());
        assertEquals(1, connections.get(), "The reset stream left the connection usable");
    }

    /**
     * Starts an HTTP/2 server resetting "/reset/{code}" at once, "/late/{code}" after its response
     * headers and a few bytes, and answering "ok" otherwise.
     *
     * @return The port.
     */
    private int startServer() throws InterruptedException {
        group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        Channel listener =
                new ServerBootstrap()
                        .group(group)
                        .channel(NioServerSocketChannel.class)
                        .childHandler(
                                new ChannelInitializer<SocketChannel>() {
                                    @Override
                                    protected void initChannel(SocketChannel channel) {
                                        connections.incrementAndGet();
                                        channel.pipeline()
                                                .addLast(
                                                        Http2FrameCodecBuilder.forServer().build(),
                                                        new Http2MultiplexHandler(
                                                                new ChannelInitializer<
                                                                        Http2StreamChannel>() {
                                                                    @Override
                                                                    protected void initChannel(
                                                                            Http2StreamChannel
                                                                                    stream) {
                                                                        stream.pipeline()
                                                                                .addLast(
                                                                                        new Resetting());
                                                                    }
                                                                }));
                                    }
                                })
                        .bind(new InetSocketAddress("localhost", 0))
                        .sync()
                        .channel();
        return ((InetSocketAddress) listener.localAddress()).getPort();
    }

    /** One stream of the server, answered or reset as its path says. */
    private static final class Resetting extends ChannelInboundHandlerAdapter {
        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            try {
                if (msg instanceof Http2HeadersFrame headers) {
                    String[] path = headers.headers().path().toString().split("/");
                    if (path.length == 3 && path[1].equals("reset")) {
                        ctx.writeAndFlush(new DefaultHttp2ResetFrame(Long.parseLong(path[2])));
                    } else if (path.length == 3 && path[1].equals("late")) {
                        respond(ctx, "partial", false);
                        // Reset once the response is flushed, which the multiplexer defers to the
                        // end of the read: a reset written before would discard the queued data.
                        long code = Long.parseLong(path[2]);
                        ctx.executor()
                                .execute(() -> ctx.writeAndFlush(new DefaultHttp2ResetFrame(code)));
                    } else {
                        respond(ctx, "ok", true);
                    }
                }
            } finally {
                ReferenceCountUtil.release(msg);
            }
        }

        private static void respond(ChannelHandlerContext ctx, String text, boolean end) {
            ctx.write(
                    new DefaultHttp2HeadersFrame(
                            new DefaultHttp2Headers()
                                    .status("200")
                                    .add("content-type", "text/plain")));
            ctx.writeAndFlush(
                    new DefaultHttp2DataFrame(
                            Unpooled.copiedBuffer(text, StandardCharsets.US_ASCII), end));
        }
    }
}
