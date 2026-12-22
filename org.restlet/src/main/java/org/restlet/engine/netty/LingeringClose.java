/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.engine.netty;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.channel.socket.ChannelInputShutdownEvent;
import io.netty.channel.socket.DuplexChannel;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Closes an HTTP/1.1 connection without losing its last response when the request body is still
 * arriving. Closing a socket while the peer is still sending makes the system answer the next bytes
 * with a TCP reset, which can make the client drop the response before reading it. Once armed, this
 * handler turns the next close of the connection into a lingering close, as Apache httpd and Jetty
 * do: it shuts down the output, which ends the response with a FIN, then reads and discards the
 * input until the client closes its side, for at most {@link #TIMEOUT_MS} and {@link #MAX_BYTES}
 * bytes, before closing the connection (#1882).
 *
 * <p>It sits first in the pipeline, so that it discards the raw bytes, encrypted or not, and is the
 * last outbound handler that a close goes through: the TLS handler's close_notify is written before
 * the output is shut down.
 */
final class LingeringClose extends ChannelDuplexHandler {

    /** The name of the handler in the pipeline. */
    static final String NAME = "lingering-close";

    /** The maximum time that a closing connection keeps reading, in milliseconds. */
    static final long TIMEOUT_MS = 2000;

    /** The maximum number of bytes that a closing connection discards. */
    static final long MAX_BYTES = 1024L * 1024;

    /**
     * Makes the next close of an HTTP/1.1 connection a lingering one. Does nothing on a connection
     * without this handler.
     *
     * @param channel The connection.
     */
    static void arm(Channel channel) {
        if (channel.pipeline().get(NAME) instanceof LingeringClose handler) {
            handler.armed = true;
        }
    }

    /** True once the next close must linger. Set by the thread completing the call. */
    private volatile boolean armed;

    /** True once the output is shut down and the input discarded. Event loop only. */
    private boolean lingering;

    /** The number of bytes discarded so far. Event loop only. */
    private long discarded;

    /** The task closing the connection after the timeout. Event loop only. */
    private ScheduledFuture<?> timeout;

    @Override
    public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
        Channel channel = ctx.channel();
        if (lingering) {
            // Already closing: the connection closes once the client is done, or on timeout.
            channel.closeFuture().addListener(f -> promise.trySuccess());
            return;
        }
        if (!armed || !(channel instanceof DuplexChannel duplex) || !channel.isActive()) {
            ctx.close(promise);
            return;
        }
        lingering = true;
        channel.closeFuture().addListener(f -> promise.trySuccess());
        duplex.shutdownOutput()
                .addListener(
                        f -> {
                            if (!f.isSuccess()) {
                                ctx.close();
                                return;
                            }
                            timeout =
                                    ctx.executor()
                                            .schedule(
                                                    (Runnable) ctx::close,
                                                    TIMEOUT_MS,
                                                    TimeUnit.MILLISECONDS);
                            // Reads until the client closes its side, which ends the input.
                            channel.config().setAutoRead(true);
                            ctx.read();
                        });
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        if (!lingering) {
            ctx.fireChannelRead(msg);
            return;
        }
        if (msg instanceof ByteBuf buf) {
            discarded += buf.readableBytes();
        }
        ReferenceCountUtil.release(msg);
        if (discarded > MAX_BYTES) {
            ctx.close();
        }
    }

    @Override
    public void channelReadComplete(ChannelHandlerContext ctx) {
        if (!lingering) {
            ctx.fireChannelReadComplete();
        }
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
        if (lingering && evt instanceof ChannelInputShutdownEvent) {
            // The client closed its side of a connection that allows half-closure.
            ctx.close();
            return;
        }
        super.userEventTriggered(ctx, evt);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        if (timeout != null) {
            timeout.cancel(false);
            timeout = null;
        }
        super.channelInactive(ctx);
    }
}
