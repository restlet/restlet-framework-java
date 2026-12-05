/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.engine.netty;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.DecoderResultProvider;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpStatusClass;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.codec.http2.Http2Error;
import io.netty.handler.codec.http2.Http2ResetFrame;
import io.netty.util.AttributeKey;
import io.netty.util.ReferenceCountUtil;
import java.io.IOException;
import org.restlet.engine.connector.StreamResetException;

/**
 * Inbound handler feeding the response of the bound {@link NettyClientCall}. One instance per
 * HTTP/1.1 connection, bound to one call at a time, or one instance per HTTP/2 stream.
 *
 * <p>Reads happen on demand: the call requests the first read after sending its request, then this
 * handler keeps reading as long as the response body consumer keeps up.
 */
class NettyClientHandler extends ChannelInboundHandlerAdapter {

    /** Marks the connections closed because the client connector stops. */
    static final AttributeKey<Boolean> CLIENT_STOPPED =
            AttributeKey.valueOf(NettyClientHandler.class, "clientStopped");

    /** The call in progress, if any. */
    private volatile NettyClientCall call;

    /** Skips the content of an interim (1xx) response. */
    private boolean skippingInterim;

    /** The error code of the RST_STREAM frame that reset the HTTP/2 stream, or -1 if none. */
    private volatile long resetCode = -1;

    /**
     * Binds a call to this handler.
     *
     * @param call The call.
     */
    void bind(NettyClientCall call) {
        this.skippingInterim = false;
        this.call = call;
    }

    /** Unbinds the current call. */
    void unbind() {
        this.call = null;
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        NettyClientCall current = this.call;
        if (current == null) {
            // Unsolicited data on an idle connection: it can't be reused.
            ReferenceCountUtil.release(msg);
            ctx.close();
            return;
        }

        if (msg instanceof DecoderResultProvider provider && provider.decoderResult().isFailure()) {
            Throwable cause = provider.decoderResult().cause();
            ReferenceCountUtil.release(msg);
            current.onFailure(
                    new IOException("Invalid HTTP response: " + cause.getMessage(), cause));
            ctx.close();
            return;
        }

        if (msg instanceof HttpResponse response) {
            onHead(current, response);
        }

        boolean readMore = true;
        if (msg instanceof HttpContent content) {
            readMore = onContent(current, content);
        } else if (!(msg instanceof HttpResponse)) {
            ReferenceCountUtil.release(msg);
        }

        if (readMore) {
            ctx.read();
        }
    }

    /** Handles a response head, skipping interim (1xx) responses. */
    private void onHead(NettyClientCall current, HttpResponse response) {
        HttpResponseStatus status = response.status();
        skippingInterim =
                status.codeClass() == HttpStatusClass.INFORMATIONAL
                        && status.code() != HttpResponseStatus.SWITCHING_PROTOCOLS.code();
        if (!skippingInterim) {
            current.onResponseHead(response);
        }
    }

    /**
     * Handles response content, whose ownership is transferred.
     *
     * @return True if the event loop should read more content now.
     */
    private boolean onContent(NettyClientCall current, HttpContent content) {
        boolean last = content instanceof LastHttpContent;
        if (skippingInterim) {
            content.release();
            if (last) {
                skippingInterim = false;
            }
            return true;
        }
        boolean readMore = current.onResponseContent(content.content());
        if (last) {
            current.onResponseComplete(((LastHttpContent) content).trailingHeaders());
            return false;
        }
        return readMore;
    }

    /**
     * Records the error code of an RST_STREAM frame, which the HTTP/2 multiplexer passes as a user
     * event to the stream it resets, and tells the call. The call fails once the stream is closed,
     * after the frames received before the reset are read, even if a request write fails first.
     */
    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
        if (evt instanceof Http2ResetFrame reset) {
            this.resetCode = reset.errorCode();
            NettyClientCall current = this.call;
            if (current != null) {
                current.onStreamReset();
            }
        }
        super.userEventTriggered(ctx, evt);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        NettyClientCall current = this.call;
        if (current != null) {
            current.onFailure(closedCause(ctx.channel()));
        }
        super.channelInactive(ctx);
    }

    /**
     * Returns the cause of a closed stream: the client's stop, a reset by the peer, or the peer.
     */
    private IOException closedCause(Channel channel) {
        if (isClientStopped(channel)) {
            return new IOException("Client stopped");
        }
        long code = this.resetCode;
        if (code >= 0) {
            Http2Error error = Http2Error.valueOf(code);
            return new StreamResetException(
                    "HTTP/2 stream reset by peer with error code "
                            + ((error == null) ? Long.toString(code) : error.name()),
                    code);
        }
        return new IOException("Connection closed by peer");
    }

    /** Indicates whether a channel, or its parent connection, was closed by the client's stop. */
    private static boolean isClientStopped(Channel channel) {
        for (Channel c = channel; c != null; c = c.parent()) {
            if (Boolean.TRUE.equals(c.attr(CLIENT_STOPPED).get())) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        NettyClientCall current = this.call;
        if (current != null) {
            current.onFailure(cause);
        }
        ctx.close();
    }
}
