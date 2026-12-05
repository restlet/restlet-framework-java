/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.grpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.google.protobuf.StringValue;
import io.grpc.CallOptions;
import io.grpc.ClientCall;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Status;
import io.grpc.protobuf.ProtoUtils;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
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
import io.netty.handler.codec.http2.DefaultHttp2WindowUpdateFrame;
import io.netty.handler.codec.http2.Http2DataFrame;
import io.netty.handler.codec.http2.Http2FrameCodecBuilder;
import io.netty.handler.codec.http2.Http2FrameStream;
import io.netty.handler.codec.http2.Http2HeadersFrame;
import io.netty.util.ReferenceCountUtil;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.restlet.Client;
import org.restlet.Context;
import org.restlet.data.Protocol;
import org.restlet.engine.connector.StreamResetException;

/**
 * A server resetting the HTTP/2 stream of a call: the client reports the status mapped from the
 * RST_STREAM error code as the gRPC over HTTP/2 specification does, before or after the response
 * headers, instead of a closed connection, and the connection stays usable.
 */
class GrpcStreamResetTestCase {
    private static final MethodDescriptor<StringValue, StringValue> WATCH =
            MethodDescriptor.<StringValue, StringValue>newBuilder()
                    .setType(MethodDescriptor.MethodType.SERVER_STREAMING)
                    .setFullMethodName("review.Reset/Watch")
                    .setRequestMarshaller(ProtoUtils.marshaller(StringValue.getDefaultInstance()))
                    .setResponseMarshaller(ProtoUtils.marshaller(StringValue.getDefaultInstance()))
                    .build();

    /** The RST_STREAM error code the server resets the stream with, absent to answer "ok". */
    private static final Metadata.Key<String> CODE =
            Metadata.Key.of("x-reset-code", Metadata.ASCII_STRING_MARSHALLER);

    /** Whether the server sends the response headers and a message before the reset. */
    private static final Metadata.Key<String> LATE =
            Metadata.Key.of("x-reset-late", Metadata.ASCII_STRING_MARSHALLER);

    private final GrpcClientAdapter adapter = new GrpcClientAdapter();
    private final List<Channel> connections = new CopyOnWriteArrayList<>();
    private EventLoopGroup group;
    private Channel server;
    private Client client;

    /** Starts a raw HTTP/2 server resetting the streams as asked, and the adapter calling it. */
    @BeforeEach
    void start() throws Exception {
        group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        server =
                new ServerBootstrap()
                        .group(group)
                        .channel(NioServerSocketChannel.class)
                        .childHandler(
                                new ChannelInitializer<SocketChannel>() {
                                    @Override
                                    protected void initChannel(SocketChannel channel) {
                                        connections.add(channel);
                                        channel.pipeline()
                                                .addLast(
                                                        Http2FrameCodecBuilder.forServer().build(),
                                                        new Resetting());
                                    }
                                })
                        .bind("127.0.0.1", 0)
                        .sync()
                        .channel();
        Context context = new Context();
        context.getParameters().set("httpClientTransportMode", "HTTP2");
        context.getParameters().set("followRedirects", "false");
        client = new Client(context, Protocol.HTTP);
        client.start();
        adapter.setClient(client);
        adapter.setTarget(
                "dns:///127.0.0.1:"
                        + ((java.net.InetSocketAddress) server.localAddress()).getPort());
        adapter.setPlaintext(true);
        adapter.start();
    }

    @AfterEach
    void cleanup() throws Exception {
        try {
            adapter.stop();
        } finally {
            try {
                client.stop();
            } finally {
                server.close().sync();
                group.shutdownGracefully(0, 5, TimeUnit.SECONDS).sync();
            }
        }
    }

    /**
     * Answers each request stream at its end: with the response headers, a message and an OK
     * status, or with a reset, possibly after the response headers and a message.
     */
    private static final class Resetting extends ChannelInboundHandlerAdapter {
        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            try {
                if (msg instanceof Http2HeadersFrame headers) {
                    CharSequence code = headers.headers().get(CODE.name());
                    CharSequence late = headers.headers().get(LATE.name());
                    if (code == null || late != null) {
                        respond(ctx, headers.stream(), code == null);
                    }
                    ctx.flush();
                    if (code != null) {
                        // Once the response is flushed, which the codec defers to the end of the
                        // read: a reset written before would discard the queued data.
                        var reset =
                                new DefaultHttp2ResetFrame(Long.parseLong(code.toString()))
                                        .stream(headers.stream());
                        ctx.executor().execute(() -> ctx.writeAndFlush(reset));
                    }
                } else if (msg instanceof Http2DataFrame data
                        && data.initialFlowControlledBytes() > 0) {
                    ctx.writeAndFlush(
                            new DefaultHttp2WindowUpdateFrame(data.initialFlowControlledBytes())
                                    .stream(data.stream()));
                }
            } finally {
                ReferenceCountUtil.release(msg);
            }
        }

        private static void respond(
                ChannelHandlerContext ctx, Http2FrameStream stream, boolean end) {
            ctx.write(
                    new DefaultHttp2HeadersFrame(
                                    new DefaultHttp2Headers()
                                            .status("200")
                                            .set("content-type", "application/grpc"))
                            .stream(stream));
            ctx.write(new DefaultHttp2DataFrame(message("partial")).stream(stream));
            if (end) {
                ctx.write(
                        new DefaultHttp2HeadersFrame(
                                        new DefaultHttp2Headers().set("grpc-status", "0"), true)
                                .stream(stream));
            }
        }

        /** Returns a gRPC message: not compressed, its length, and its protobuf encoding. */
        private static ByteBuf message(String value) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try {
                StringValue.of(value).writeTo(bytes);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
            ByteBuf result = Unpooled.buffer(5 + bytes.size());
            result.writeByte(0).writeInt(bytes.size()).writeBytes(bytes.toByteArray());
            return result;
        }
    }

    /** The observations of one call. */
    private record Outcome(Status status, List<String> messages) {}

    private Outcome call(Long code, boolean late) throws Exception {
        Metadata headers = new Metadata();
        if (code != null) {
            headers.put(CODE, Long.toString(code));
        }
        if (late) {
            headers.put(LATE, "true");
        }
        var call =
                adapter.getChannel()
                        .newCall(
                                WATCH, CallOptions.DEFAULT.withDeadlineAfter(30, TimeUnit.SECONDS));
        var closed = new CompletableFuture<Status>();
        List<String> messages = new CopyOnWriteArrayList<>();
        call.start(
                new ClientCall.Listener<>() {
                    @Override
                    public void onMessage(StringValue message) {
                        messages.add(message.getValue());
                    }

                    @Override
                    public void onClose(Status status, Metadata trailers) {
                        closed.complete(status);
                    }
                },
                headers);
        call.request(10);
        call.sendMessage(StringValue.of("watch"));
        call.halfClose();
        return new Outcome(closed.get(30, TimeUnit.SECONDS), messages);
    }

    @ParameterizedTest
    @CsvSource({
        "0, INTERNAL, NO_ERROR",
        "1, INTERNAL, PROTOCOL_ERROR",
        "2, INTERNAL, INTERNAL_ERROR",
        "7, UNAVAILABLE, REFUSED_STREAM",
        "8, CANCELLED, CANCEL",
        "11, RESOURCE_EXHAUSTED, ENHANCE_YOUR_CALM",
        "12, PERMISSION_DENIED, INADEQUATE_SECURITY",
        "13, INTERNAL, HTTP_1_1_REQUIRED",
        "66, INTERNAL, 66"
    })
    void resetCodesMapToTheirStatus(long code, Status.Code expected, String name) throws Exception {
        for (boolean late : new boolean[] {false, true}) {
            Outcome outcome = call(code, late);
            String context = name + (late ? " after a message" : " before the headers");
            assertEquals(expected, outcome.status().getCode(), context + ": " + outcome.status());
            assertEquals(
                    "Received RST_STREAM with error code " + name,
                    outcome.status().getDescription(),
                    context);
            var reset = assertInstanceOf(StreamResetException.class, root(outcome.status()));
            assertEquals(code, reset.getErrorCode(), context);
            assertEquals(late ? List.of("partial") : List.of(), outcome.messages(), context);
        }
        // A reset stream leaves the connection usable.
        Outcome next = call(null, false);
        assertEquals(Status.Code.OK, next.status().getCode(), next.status().toString());
        assertEquals(List.of("partial"), next.messages());
        assertEquals(1, connections.size(), "One connection carried every call");
    }

    private static Throwable root(Status status) {
        Throwable cause = status.getCause();
        while (cause != null
                && !(cause instanceof StreamResetException)
                && cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause;
    }
}
