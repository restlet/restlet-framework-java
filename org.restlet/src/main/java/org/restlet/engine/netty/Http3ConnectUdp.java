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
import io.netty.buffer.Unpooled;
import io.netty.channel.AbstractChannel;
import io.netty.channel.Channel;
import io.netty.channel.ChannelConfig;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelMetadata;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelOutboundBuffer;
import io.netty.channel.ChannelPromise;
import io.netty.channel.DefaultChannelConfig;
import io.netty.channel.EventLoop;
import io.netty.channel.socket.ChannelInputShutdownEvent;
import io.netty.channel.socket.DatagramPacket;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http3.DefaultHttp3DataFrame;
import io.netty.handler.codec.http3.DefaultHttp3Headers;
import io.netty.handler.codec.http3.DefaultHttp3HeadersFrame;
import io.netty.handler.codec.http3.DefaultHttp3SettingsFrame;
import io.netty.handler.codec.http3.Http3;
import io.netty.handler.codec.http3.Http3ClientConnectionHandler;
import io.netty.handler.codec.http3.Http3DataFrame;
import io.netty.handler.codec.http3.Http3ErrorCode;
import io.netty.handler.codec.http3.Http3Headers;
import io.netty.handler.codec.http3.Http3HeadersFrame;
import io.netty.handler.codec.http3.Http3RequestStreamInitializer;
import io.netty.handler.codec.http3.Http3Settings;
import io.netty.handler.codec.http3.Http3SettingsFrame;
import io.netty.handler.codec.quic.QuicChannel;
import io.netty.handler.codec.quic.QuicChannelBootstrap;
import io.netty.handler.codec.quic.QuicDatagramExtensionEvent;
import io.netty.handler.codec.quic.QuicStreamChannel;
import io.netty.handler.proxy.HttpProxyHandler.HttpProxyConnectException;
import io.netty.util.AttributeKey;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.GlobalEventExecutor;
import io.netty.util.concurrent.Promise;
import java.io.IOException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Experimental HTTP/3 through an HTTP/3 proxy, with the CONNECT-UDP method of MASQUE (RFC 9298).
 *
 * <p>The client opens a QUIC connection to the proxy, waits for its SETTINGS to advertise the
 * extended CONNECT method (RFC 9220) and HTTP Datagrams (RFC 9297), then sends an extended CONNECT
 * request with the "connect-udp" protocol and the "Capsule-Protocol: ?1" header to the URI template
 * path naming the origin server. Once the proxy answers with a 2xx status, the request stream stays
 * open as the tunnel, and the QUIC connection to the origin server runs inside it: its UDP packets
 * are carried by HTTP Datagrams of context 0, sent in QUIC DATAGRAM frames on the proxy connection
 * (prefixed with the quarter stream ID of the request stream) when they fit, and otherwise in
 * DATAGRAM capsules on the request stream.
 *
 * <p>The inner QUIC connection uses a virtual datagram channel, {@link TunnelChannel}, as its
 * transport: the QUIC codec of Netty only reads and writes {@link DatagramPacket}s on its parent
 * channel, so it doesn't need to know that the packets travel through the proxy.
 *
 * <p>Each tunnel has its own QUIC connection to the proxy, closed with the tunnel. Netty's HTTP/3
 * codec has no API for HTTP Datagrams yet, so they are framed here.
 */
final class Http3ConnectUdp {

    /** The "connect-udp" protocol of the extended CONNECT request (RFC 9298, section 3). */
    static final String PROTOCOL = "connect-udp";

    /** The default URI template path, from the well-known location of RFC 9298, section 2. */
    static final String DEFAULT_PATH = "/.well-known/masque/udp/{target_host}/{target_port}/";

    /** The type of the DATAGRAM capsule (RFC 9297, section 3.5). */
    static final long DATAGRAM_CAPSULE = 0x00;

    /** The context ID of UDP payloads (RFC 9298, section 4). */
    static final long UDP_CONTEXT = 0;

    /**
     * The max UDP payload sent to the proxy, which must leave room for the inner QUIC packets of
     * {@link #INNER_UDP_PAYLOAD} bytes in QUIC DATAGRAM frames. The QUIC default of 1200 bytes
     * would force them all into capsules.
     */
    static final long OUTER_UDP_PAYLOAD = 1350;

    /** The max UDP payload of the inner QUIC connection: the QUIC minimum. */
    static final long INNER_UDP_PAYLOAD = 1200;

    /** How long to wait for a connection past its own timeout. */
    private static final long CONNECT_GRACE = 1000;

    /** The max size of a capsule read on the request stream. */
    static final int MAX_CAPSULE = 65_536 + 16;

    private Http3ConnectUdp() {}

    /**
     * The refusal of a proxy to tunnel with CONNECT-UDP, so that the request goes through the TCP
     * tunnel instead.
     */
    static final class RefusedException extends IOException {

        private static final long serialVersionUID = 1L;

        /** Indicates whether the proxy can't tunnel to any origin, not only to this one. */
        private final boolean proxyWide;

        RefusedException(String message, boolean proxyWide, Throwable cause) {
            super(message, cause);
            this.proxyWide = proxyWide;
        }

        /**
         * Indicates whether the proxy can't tunnel to any origin: it can't be reached over HTTP/3
         * or doesn't support CONNECT-UDP. Otherwise it only refused this origin.
         *
         * @return True if the proxy can't tunnel to any origin.
         */
        boolean isProxyWide() {
            return proxyWide;
        }
    }

    /**
     * The tunnel to open.
     *
     * @param proxyHost The host name of the proxy, for its certificate and the authority.
     * @param proxyPort The UDP port of the proxy.
     * @param path The path of the request, expanded from the URI template.
     * @param host The host name of the origin server, for its certificate.
     * @param port The port of the origin server.
     * @param proxyAuthorization The "Proxy-Authorization" header value, or null.
     */
    record Target(
            String proxyHost,
            int proxyPort,
            String path,
            String host,
            int port,
            String proxyAuthorization) {}

    /**
     * Opens a QUIC connection to an origin server, through a CONNECT-UDP tunnel of a proxy.
     *
     * @param proxyUdp The UDP channel of the connections to proxies, whose QUIC codec supports
     *     DATAGRAM frames.
     * @param proxyAddress The resolved address of the proxy.
     * @param target The tunnel to open.
     * @param innerCodec Creates the QUIC client codec of the connection to the origin server, once
     *     the tunnel is accepted: a codec holds native memory until added to a channel.
     * @param peer The attribute giving the TLS peer of a QUIC connection.
     * @param timeoutMs The timeout of the whole opening, 0 for none.
     * @return The QUIC connection to the origin server, with an HTTP/3 connection handler.
     * @throws RefusedException If the proxy can't or won't tunnel with CONNECT-UDP.
     * @throws HttpProxyConnectException If the proxy requires authentication (407).
     * @throws IOException If the tunnel or the connection through it fails.
     */
    static QuicChannel open(
            Channel proxyUdp,
            InetSocketAddress proxyAddress,
            Target target,
            Supplier<ChannelHandler> innerCodec,
            AttributeKey<InetSocketAddress> peer,
            long timeoutMs)
            throws IOException {
        long deadline = (timeoutMs > 0) ? System.nanoTime() + ms(timeoutMs) : 0;
        String proxy = target.proxyHost() + ":" + target.proxyPort();
        final ProxyConnection proxyConnection = new ProxyConnection();
        Http3Settings localSettings = new Http3Settings().enableH3Datagram(true);
        final Http3SettingsFrame settingsFrame = new DefaultHttp3SettingsFrame(localSettings);
        QuicChannel outer;
        try {
            outer =
                    connect(
                            QuicChannel.newBootstrap(proxyUdp)
                                    .attr(
                                            peer,
                                            InetSocketAddress.createUnresolved(
                                                    target.proxyHost(), target.proxyPort()))
                                    .handler(
                                            new ChannelInitializer<QuicChannel>() {
                                                @Override
                                                protected void initChannel(QuicChannel ch) {
                                                    ch.pipeline()
                                                            .addLast(
                                                                    new Http3ClientConnectionHandler(
                                                                            proxyConnection
                                                                                    .settingsHandler(),
                                                                            null,
                                                                            null,
                                                                            settingsFrame,
                                                                            true));
                                                    ch.pipeline().addLast(proxyConnection);
                                                }
                                            })
                                    .remoteAddress(proxyAddress),
                            remaining(deadline),
                            "Unable to connect with HTTP/3 to the proxy " + proxy);
        } catch (ConnectException e) {
            throw new RefusedException(e.getMessage(), true, e);
        }

        boolean opened = false;
        try {
            Http3Settings settings;
            try {
                settings =
                        NettyFutures.await(
                                proxyConnection.settings,
                                remaining(deadline),
                                "No HTTP/3 settings received from the proxy " + proxy);
            } catch (ConnectException e) {
                throw new RefusedException(e.getMessage(), true, e);
            }
            if (Boolean.TRUE.equals(settings.h3DatagramEnabled())
                    && !proxyConnection.supportsQuicDatagrams()) {
                // RFC 9297, section 2.1.1: HTTP Datagrams require the QUIC DATAGRAM extension,
                // known once the connection is established, before the SETTINGS are read.
                outer.close(true, Http3ErrorCode.H3_SETTINGS_ERROR.code(), Unpooled.EMPTY_BUFFER);
                throw new RefusedException(
                        "The proxy "
                                + proxy
                                + " advertises HTTP Datagrams without the QUIC DATAGRAM extension",
                        true,
                        null);
            }
            if (!Boolean.TRUE.equals(settings.connectProtocolEnabled())
                    || !Boolean.TRUE.equals(settings.h3DatagramEnabled())) {
                throw new RefusedException(
                        "The proxy "
                                + proxy
                                + " doesn't support the extended CONNECT method and HTTP"
                                + " Datagrams that CONNECT-UDP requires",
                        true,
                        null);
            }

            final ConnectStream connectStream = new ConnectStream(outer, proxyConnection);
            try {
                NettyFutures.await(
                        Http3.newRequestStreamBootstrap(
                                        outer,
                                        new Http3RequestStreamInitializer() {
                                            @Override
                                            protected void initRequestStream(QuicStreamChannel ch) {
                                                ch.pipeline().addLast(connectStream);
                                            }
                                        })
                                .create(),
                        remaining(deadline),
                        "Unable to open a CONNECT-UDP stream to the proxy " + proxy);
            } catch (ConnectException e) {
                // Such as a proxy that grants no request stream.
                throw new RefusedException(e.getMessage(), true, e);
            }
            connectStream.sendRequest(target);

            Http3Headers response;
            try {
                response =
                        NettyFutures.await(
                                connectStream.response,
                                remaining(deadline),
                                "No answer from the proxy " + proxy + " to CONNECT-UDP");
            } catch (ConnectException e) {
                // A proxy that resets the stream, closes the connection or doesn't answer in
                // time can't tunnel with CONNECT-UDP for now: the refusal is only remembered for
                // a while.
                throw new RefusedException(e.getMessage(), true, e);
            }
            int status = status(response);
            if (status == 407) {
                throw new HttpProxyConnectException(
                        "The proxy " + proxy + " requires authentication for CONNECT-UDP",
                        toHttpHeaders(response));
            }
            if (status >= 200 && status <= 299 && !connectStream.isEstablished()) {
                throw new RefusedException(
                        "The proxy "
                                + proxy
                                + " answered CONNECT-UDP with a message body framing that the"
                                + " capsule protocol forbids",
                        true,
                        null);
            }
            if (!connectStream.isEstablished()) {
                throw new RefusedException(
                        "The proxy "
                                + proxy
                                + " refused CONNECT-UDP to "
                                + target.host()
                                + ":"
                                + target.port()
                                + " with the status "
                                + status,
                        false,
                        null);
            }

            final TunnelChannel tunnel =
                    new TunnelChannel(
                            outer,
                            connectStream,
                            (InetSocketAddress) outer.localSocketAddress(),
                            (InetSocketAddress) outer.remoteSocketAddress());
            ChannelFuture registered = outer.eventLoop().register(tunnel);
            // Closes along with the proxy connection, even if the opening fails from now on: once
            // registered, as the tasks of the event loop run in order.
            outer.closeFuture().addListener(f -> outer.eventLoop().execute(tunnel::close));
            tunnel.closeFuture().addListener(f -> connectStream.closeConnection());
            connectStream.closeFuture().addListener(f -> outer.eventLoop().execute(tunnel::close));
            // Runs on the event loop after the registration, before the inner connection sends
            // anything. The inner codec, which holds native memory until removed, is only added to
            // a registered tunnel, whose closing removes it.
            NettyFutures.await(
                    outer.eventLoop()
                            .submit(
                                    () -> {
                                        if (!registered.isSuccess() || !tunnel.isOpen()) {
                                            throw new ConnectException(
                                                    "The CONNECT-UDP tunnel is closed");
                                        }
                                        connectStream.attach(tunnel);
                                        tunnel.pipeline().addLast(innerCodec.get());
                                        return null;
                                    }),
                    remaining(deadline),
                    "Unable to open the CONNECT-UDP tunnel");
            if (!outer.isActive()) {
                tunnel.close();
            }

            QuicChannel inner =
                    connect(
                            QuicChannel.newBootstrap(tunnel)
                                    .attr(
                                            peer,
                                            InetSocketAddress.createUnresolved(
                                                    target.host(), target.port()))
                                    .handler(new Http3ClientConnectionHandler())
                                    .remoteAddress(tunnel.remoteAddress()),
                            remaining(deadline),
                            "Unable to connect with HTTP/3 to "
                                    + target.host()
                                    + ":"
                                    + target.port()
                                    + " through the proxy "
                                    + proxy);
            inner.closeFuture().addListener(f -> tunnel.close());
            opened = true;
            return inner;
        } finally {
            if (!opened) {
                closeConnection(outer);
            }
        }
    }

    private static long ms(long timeoutMs) {
        return TimeUnit.MILLISECONDS.toNanos(timeoutMs);
    }

    /**
     * Connects a QUIC connection, which gives up by itself after the timeout, so that it doesn't
     * keep trying once the wait is over.
     *
     * @param bootstrap The bootstrap of the connection.
     * @param timeoutMs The timeout, 0 for none.
     * @param message The error message prefix.
     * @return The connection.
     * @throws IOException If the connection fails or times out.
     */
    private static QuicChannel connect(
            QuicChannelBootstrap bootstrap, long timeoutMs, String message) throws IOException {
        if (timeoutMs > 0) {
            bootstrap.option(
                    ChannelOption.CONNECT_TIMEOUT_MILLIS,
                    (int) Math.min(Integer.MAX_VALUE, timeoutMs));
        }
        // The connection times out first, failing the future rather than leaving it cancelled.
        return NettyFutures.await(
                bootstrap.connect(), (timeoutMs > 0) ? timeoutMs + CONNECT_GRACE : 0, message);
    }

    /**
     * Returns the time left before a deadline, at least 1 ms.
     *
     * @param deadline The deadline in nanoseconds, 0 for none.
     * @return The time left in milliseconds, 0 for no timeout.
     */
    private static long remaining(long deadline) {
        if (deadline == 0) {
            return 0;
        }
        return Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
    }

    private static void closeConnection(QuicChannel connection) {
        connection.close(true, Http3ErrorCode.H3_NO_ERROR.code(), Unpooled.EMPTY_BUFFER);
    }

    private static int status(Http3Headers headers) {
        CharSequence status = headers.status();
        try {
            return (status == null) ? 0 : Integer.parseInt(status.toString());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * Indicates whether a response of the proxy accepts the tunnel (RFC 9298, section 3.5): a 2xx
     * status, and no Content-Length, Content-Type or Transfer-Encoding header, which the capsule
     * protocol forbids (RFC 9297, section 3.2).
     *
     * @param headers The response headers.
     * @return True if the tunnel is accepted.
     */
    static boolean accepts(Http3Headers headers) {
        int status = status(headers);
        return status >= 200
                && status <= 299
                && !headers.contains("content-length")
                && !headers.contains("content-type")
                && !headers.contains("transfer-encoding");
    }

    /** Copies the headers of an HTTP/3 response, without its pseudo-headers. */
    private static HttpHeaders toHttpHeaders(Http3Headers headers) {
        HttpHeaders result = new DefaultHttpHeaders();
        for (Map.Entry<CharSequence, CharSequence> header : headers) {
            if (header.getKey().length() > 0 && header.getKey().charAt(0) != ':') {
                result.add(header.getKey(), header.getValue());
            }
        }
        return result;
    }

    // ------------------------------------------------------------------ URI template

    /**
     * Expands the "target_host" and "target_port" variables of a URI template path (RFC 9298,
     * section 2), with the expressions of RFC 6570 that such templates use: a simple string
     * expansion ("{target_host}"), a form-style query ("{?target_host,target_port}") or its
     * continuation ("{&amp;target_port}"). The values are percent-encoded outside the unreserved
     * set, such as the colons of an IPv6 literal, given without its brackets.
     *
     * @param template The URI template path.
     * @param host The host name of the origin server, an IPv6 literal being bracketed or not.
     * @param port The port of the origin server.
     * @return The path.
     * @throws IllegalArgumentException If the template doesn't start with "/", such as a full URI
     *     template, doesn't use both variables, which RFC 9298 requires, or is malformed. Other
     *     variables and other kinds of expressions, which RFC 9298 allows, are rejected too: this
     *     client doesn't support them.
     */
    static String expand(String template, String host, int port) {
        if (!template.startsWith("/")) {
            throw new IllegalArgumentException(
                    "Invalid CONNECT-UDP URI template path \""
                            + template
                            + "\": it must be the path of the template, starting with \"/\","
                            + " the proxy being set with proxyHost and proxyPort");
        }
        String bareHost = encode(NettyClientHelper.peerHost(host));
        String portValue = Integer.toString(port);
        StringBuilder result = new StringBuilder();
        boolean hostUsed = false;
        boolean portUsed = false;
        int index = 0;
        while (index < template.length()) {
            int open = template.indexOf('{', index);
            int close = (open < 0) ? -1 : template.indexOf('}', open);
            if (open < 0) {
                result.append(template, index, template.length());
                break;
            }
            int stray = template.indexOf('}', index);
            if (close < 0 || (stray >= 0 && stray < open)) {
                throw invalidTemplate(template);
            }
            result.append(template, index, open);
            String expression = template.substring(open + 1, close);
            char operator = expression.isEmpty() ? 0 : expression.charAt(0);
            boolean query = operator == '?' || operator == '&';
            String[] names = (query ? expression.substring(1) : expression).split(",", -1);
            if (!query && names.length != 1) {
                throw invalidTemplate(template);
            }
            for (int i = 0; i < names.length; i++) {
                String value;
                if ("target_host".equals(names[i])) {
                    value = bareHost;
                    hostUsed = true;
                } else if ("target_port".equals(names[i])) {
                    value = portValue;
                    portUsed = true;
                } else {
                    throw invalidTemplate(template);
                }
                if (query) {
                    result.append((i == 0) ? operator : '&').append(names[i]).append('=');
                }
                result.append(value);
            }
            index = close + 1;
        }
        if (!hostUsed || !portUsed || result.indexOf("}") >= 0) {
            throw invalidTemplate(template);
        }
        return result.toString();
    }

    private static IllegalArgumentException invalidTemplate(String template) {
        return new IllegalArgumentException(
                "Invalid CONNECT-UDP URI template path \""
                        + template
                        + "\": it must use the target_host and target_port variables, and only"
                        + " them, in {var}, {?var,...} or {&var,...} expressions");
    }

    private static String encode(String value) {
        StringBuilder result = new StringBuilder();
        for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
            char c = (char) (b & 0xFF);
            if ((c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '-'
                    || c == '.'
                    || c == '_'
                    || c == '~') {
                result.append(c);
            } else {
                result.append('%').append(Character.toUpperCase(Character.forDigit(c >> 4, 16)));
                result.append(Character.toUpperCase(Character.forDigit(c & 0xF, 16)));
            }
        }
        return result.toString();
    }

    // ------------------------------------------------------------------ framing

    /**
     * Returns the size of a QUIC variable-length integer (RFC 9000, section 16).
     *
     * @param value The value, from 0 to 2^62 - 1.
     * @return The size in bytes.
     */
    static int varIntSize(long value) {
        if (value < 0 || value > 0x3FFF_FFFF_FFFF_FFFFL) {
            throw new IllegalArgumentException("Invalid variable-length integer: " + value);
        }
        if (value < 0x40) {
            return 1;
        }
        if (value < 0x4000) {
            return 2;
        }
        return (value < 0x4000_0000L) ? 4 : 8;
    }

    /**
     * Writes a QUIC variable-length integer.
     *
     * @param out The buffer.
     * @param value The value, from 0 to 2^62 - 1.
     */
    static void writeVarInt(ByteBuf out, long value) {
        switch (varIntSize(value)) {
            case 1 -> out.writeByte((int) value);
            case 2 -> out.writeShort((int) (value | 0x4000));
            case 4 -> out.writeInt((int) (value | 0x8000_0000L));
            default -> out.writeLong(value | 0xC000_0000_0000_0000L);
        }
    }

    /**
     * Reads a QUIC variable-length integer, if complete.
     *
     * @param in The buffer.
     * @return The value, or -1 if the buffer doesn't hold the whole integer, which is then not
     *     read.
     */
    static long readVarInt(ByteBuf in) {
        if (!in.isReadable()) {
            return -1;
        }
        int first = in.getUnsignedByte(in.readerIndex());
        int size = 1 << (first >> 6);
        if (in.readableBytes() < size) {
            return -1;
        }
        return switch (size) {
            case 1 -> in.readUnsignedByte() & 0x3F;
            case 2 -> in.readUnsignedShort() & 0x3FFF;
            case 4 -> in.readUnsignedInt() & 0x3FFF_FFFFL;
            default -> in.readLong() & 0x3FFF_FFFF_FFFF_FFFFL;
        };
    }

    /**
     * Encodes a UDP payload as a DATAGRAM capsule of context 0.
     *
     * @param out The buffer.
     * @param payload The UDP payload, not released.
     */
    static void writeDatagramCapsule(ByteBuf out, ByteBuf payload) {
        int length = varIntSize(UDP_CONTEXT) + payload.readableBytes();
        writeVarInt(out, DATAGRAM_CAPSULE);
        writeVarInt(out, length);
        writeVarInt(out, UDP_CONTEXT);
        out.writeBytes(payload, payload.readerIndex(), payload.readableBytes());
    }

    /**
     * Encodes a UDP payload as the content of a QUIC DATAGRAM frame: an HTTP Datagram with the
     * quarter stream ID of the request stream and context 0.
     *
     * @param out The buffer.
     * @param quarterStreamId The quarter stream ID.
     * @param payload The UDP payload, not released.
     */
    static void writeHttpDatagram(ByteBuf out, long quarterStreamId, ByteBuf payload) {
        writeVarInt(out, quarterStreamId);
        writeVarInt(out, UDP_CONTEXT);
        out.writeBytes(payload, payload.readerIndex(), payload.readableBytes());
    }

    /** Receives the UDP payloads of the capsules read on a request stream. */
    interface CapsuleSink {

        /**
         * Receives a UDP payload.
         *
         * @param payload The payload, to release.
         */
        void udpPayload(ByteBuf payload);
    }

    /**
     * Reads the capsules of a request stream (RFC 9297, section 3.2), giving the UDP payloads of
     * the DATAGRAM capsules of context 0 to a sink. The other capsules, those of unknown types and
     * the DATAGRAM capsules larger than {@link #MAX_CAPSULE}, are skipped as they arrive, without
     * being buffered.
     */
    static final class CapsuleReader {

        /** The bytes of the current capsule still to skip. */
        private long skipping;

        /**
         * Reads the capsules of a buffer.
         *
         * @param in The buffer, whose incomplete last DATAGRAM capsule is left unread, to be
         *     completed by the next bytes of the stream.
         * @param sink The sink of the UDP payloads.
         */
        void read(ByteBuf in, CapsuleSink sink) {
            while (in.isReadable()) {
                if (skipping > 0) {
                    int skipped = (int) Math.min(skipping, in.readableBytes());
                    in.skipBytes(skipped);
                    skipping -= skipped;
                    continue;
                }
                int start = in.readerIndex();
                long type = readVarInt(in);
                long length = (type < 0) ? -1 : readVarInt(in);
                if (length < 0) {
                    in.readerIndex(start);
                    return;
                }
                if (type != DATAGRAM_CAPSULE || length > MAX_CAPSULE) {
                    skipping = length;
                    continue;
                }
                if (in.readableBytes() < length) {
                    in.readerIndex(start);
                    return;
                }
                ByteBuf value = in.readSlice((int) length);
                long context = readVarInt(value);
                if (context == UDP_CONTEXT) {
                    // A copy, as the buffer is compacted once read.
                    sink.udpPayload(value.copy());
                }
            }
        }
    }

    // ------------------------------------------------------------------ proxy connection

    /**
     * Handles the QUIC connection to the proxy: receives its SETTINGS, the max size of the QUIC
     * DATAGRAM frames it accepts, and the HTTP Datagrams for the tunnel.
     */
    static final class ProxyConnection extends ChannelInboundHandlerAdapter {

        /** The SETTINGS of the proxy, awaited by the opening thread. */
        final Promise<Http3Settings> settings = GlobalEventExecutor.INSTANCE.newPromise();

        /** The max size of a QUIC DATAGRAM frame payload, or -1 if not supported. */
        private volatile int maxDatagramLength = -1;

        /** The tunnel, once attached. */
        private ConnectStream stream;

        /** Indicates whether a datagram was delivered to the tunnel since the last completion. */
        private boolean delivered;

        /**
         * Returns the handler of the control stream of the proxy, which receives its SETTINGS.
         *
         * @return The handler.
         */
        ChannelHandler settingsHandler() {
            return new ChannelInboundHandlerAdapter() {
                @Override
                public void channelRead(ChannelHandlerContext ctx, Object msg) {
                    if (msg instanceof Http3SettingsFrame frame) {
                        settings.trySuccess(frame.settings());
                    }
                    ctx.fireChannelRead(msg);
                }

                @Override
                public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                    // A connection error of the control stream, such as a frame other than SETTINGS
                    // first: Netty closes the connection, and the client falls back to TCP.
                    settings.tryFailure(cause);
                }
            };
        }

        /**
         * Indicates whether the proxy supports the QUIC DATAGRAM extension.
         *
         * @return True if the proxy supports the QUIC DATAGRAM extension.
         */
        boolean supportsQuicDatagrams() {
            return maxDatagramLength >= 0;
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            settings.tryFailure(new IOException("The proxy closed the connection"));
            ctx.fireChannelInactive();
        }

        @Override
        public void userEventTriggered(ChannelHandlerContext ctx, Object event) {
            if (event instanceof QuicDatagramExtensionEvent datagrams) {
                maxDatagramLength = datagrams.maxLength();
            }
            ctx.fireUserEventTriggered(event);
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (!(msg instanceof ByteBuf datagram)) {
                ctx.fireChannelRead(msg);
                return;
            }
            try {
                ConnectStream current = stream;
                long quarterStreamId = readVarInt(datagram);
                long context = (quarterStreamId < 0) ? -1 : readVarInt(datagram);
                // HTTP Datagrams of other streams or contexts, if any, are dropped.
                if (current != null
                        && context == UDP_CONTEXT
                        && quarterStreamId == current.quarterStreamId()) {
                    delivered = true;
                    current.deliver(datagram.retainedSlice());
                }
            } finally {
                datagram.release();
            }
        }

        @Override
        public void channelReadComplete(ChannelHandlerContext ctx) {
            if (delivered) {
                delivered = false;
                stream.deliverComplete();
            }
            ctx.fireChannelReadComplete();
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            settings.tryFailure(cause);
            ctx.close();
        }
    }

    // ------------------------------------------------------------------ request stream

    /**
     * Handles the request stream of the CONNECT-UDP tunnel: sends the extended CONNECT request,
     * receives the response, then carries the UDP payloads of the tunnel.
     */
    static final class ConnectStream extends ChannelInboundHandlerAdapter {

        private final QuicChannel connection;

        private final ProxyConnection proxyConnection;

        /** The response of the proxy. */
        final Promise<Http3Headers> response;

        private QuicStreamChannel stream;

        private long quarterStreamId;

        private TunnelChannel tunnel;

        /** The capsule bytes read but not complete yet. */
        private ByteBuf pending;

        /** The reader of the capsules of the tunnel. */
        private final CapsuleReader capsules = new CapsuleReader();

        /** Indicates whether the proxy accepted the tunnel. Read and set on the event loop. */
        private volatile boolean established;

        /** Indicates whether the proxy accepted the tunnel, once the response is received. */
        boolean isEstablished() {
            return established;
        }

        ConnectStream(QuicChannel connection, ProxyConnection proxyConnection) {
            this.connection = connection;
            this.proxyConnection = proxyConnection;
            this.response = connection.eventLoop().newPromise();
        }

        @Override
        public void handlerAdded(ChannelHandlerContext ctx) {
            stream = (QuicStreamChannel) ctx.channel();
            quarterStreamId = stream.streamId() / 4;
        }

        long quarterStreamId() {
            return quarterStreamId;
        }

        Future<Void> closeFuture() {
            return stream.closeFuture();
        }

        /**
         * Sends the extended CONNECT request.
         *
         * @param target The tunnel to open.
         */
        void sendRequest(Target target) {
            Http3Headers headers = new DefaultHttp3Headers();
            headers.method("CONNECT")
                    .protocol(PROTOCOL)
                    .scheme("https")
                    .authority(authority(target.proxyHost(), target.proxyPort()))
                    .path(target.path());
            headers.set("capsule-protocol", "?1");
            if (target.proxyAuthorization() != null) {
                headers.set("proxy-authorization", target.proxyAuthorization());
            }
            stream.writeAndFlush(new DefaultHttp3HeadersFrame(headers))
                    .addListener(
                            f -> {
                                if (!f.isSuccess()) {
                                    response.tryFailure(f.cause());
                                    stream.close();
                                }
                            });
        }

        private static String authority(String host, int port) {
            boolean ipv6 = host.indexOf(':') >= 0 && !host.startsWith("[");
            return (ipv6 ? "[" + host + "]" : host) + ":" + port;
        }

        /**
         * Attaches the tunnel, to which the UDP payloads are then delivered. Called on the event
         * loop.
         *
         * @param tunnel The tunnel.
         */
        void attach(TunnelChannel tunnel) {
            this.tunnel = tunnel;
            proxyConnection.stream = this;
        }

        /**
         * Delivers a UDP payload received from the proxy to the tunnel.
         *
         * @param payload The payload, to release.
         */
        void deliver(ByteBuf payload) {
            TunnelChannel current = tunnel;
            if (current == null) {
                payload.release();
            } else {
                current.deliver(payload);
            }
        }

        void deliverComplete() {
            TunnelChannel current = tunnel;
            if (current != null) {
                current.deliverComplete();
            }
        }

        /**
         * Sends a UDP payload to the proxy: in a QUIC DATAGRAM frame if the proxy accepts one of
         * its size, in a DATAGRAM capsule otherwise. Called on the event loop.
         *
         * @param payload The payload, released.
         */
        void send(ByteBuf payload) {
            try {
                int length = varIntSize(quarterStreamId) + varIntSize(UDP_CONTEXT);
                length += payload.readableBytes();
                if (length <= proxyConnection.maxDatagramLength) {
                    ByteBuf datagram = connection.alloc().directBuffer(length);
                    writeHttpDatagram(datagram, quarterStreamId, payload);
                    // Lost like a UDP packet if it can't be sent: QUIC recovers.
                    connection.write(datagram);
                } else {
                    ByteBuf capsule = stream.alloc().buffer(length + 16);
                    writeDatagramCapsule(capsule, payload);
                    stream.write(new DefaultHttp3DataFrame(capsule))
                            .addListener(ChannelFutureListener.CLOSE_ON_FAILURE);
                }
            } finally {
                payload.release();
            }
        }

        /** Flushes what {@link #send(ByteBuf)} wrote. Called on the event loop. */
        void flush() {
            connection.flush();
            stream.flush();
        }

        /** Closes the QUIC connection to the proxy, ending the tunnel. */
        void closeConnection() {
            Http3ConnectUdp.closeConnection(connection);
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
            try {
                if (msg instanceof Http3HeadersFrame headers) {
                    CharSequence status = headers.headers().status();
                    if (!response.isDone()) {
                        // Interim responses are skipped.
                        if (status == null || status.length() == 0 || status.charAt(0) != '1') {
                            established = accepts(headers.headers());
                            response.trySuccess(headers.headers());
                        }
                    } else {
                        // Trailers end the tunnel.
                        ctx.close();
                    }
                } else if (msg instanceof Http3DataFrame data) {
                    readData(ctx, data.content());
                }
            } finally {
                ReferenceCountUtil.release(msg);
            }
        }

        private void readData(ChannelHandlerContext ctx, ByteBuf content) {
            if (!established) {
                // The body of a refusal is discarded.
                return;
            }
            if (pending == null) {
                pending = ctx.alloc().buffer(content.readableBytes());
            }
            pending.writeBytes(content);
            capsules.read(pending, this::deliver);
            if (!pending.isReadable()) {
                pending.release();
                pending = null;
            } else {
                pending.discardReadBytes();
            }
        }

        @Override
        public void channelReadComplete(ChannelHandlerContext ctx) {
            deliverComplete();
            ctx.fireChannelReadComplete();
        }

        @Override
        public void userEventTriggered(ChannelHandlerContext ctx, Object event) {
            if (event == ChannelInputShutdownEvent.INSTANCE) {
                // The proxy ended the tunnel.
                response.tryFailure(new IOException("The proxy closed the CONNECT-UDP stream"));
                ctx.close();
            }
            ctx.fireUserEventTriggered(event);
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            response.tryFailure(new IOException("The proxy closed the CONNECT-UDP stream"));
            if (pending != null) {
                pending.release();
                pending = null;
            }
            ctx.fireChannelInactive();
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            response.tryFailure(cause);
            ctx.close();
        }
    }

    // ------------------------------------------------------------------ tunnel channel

    /**
     * A virtual datagram channel, transport of the QUIC connection to the origin server: the UDP
     * packets written to it are sent through the tunnel, and those received from the tunnel are
     * read from it. It runs on the event loop of the QUIC connection to the proxy.
     */
    static final class TunnelChannel extends AbstractChannel {

        private static final ChannelMetadata METADATA = new ChannelMetadata(false);

        private final ChannelConfig config = new DefaultChannelConfig(this);

        private final ConnectStream stream;

        private final InetSocketAddress local;

        private final InetSocketAddress remote;

        private volatile boolean open = true;

        TunnelChannel(
                Channel parent,
                ConnectStream stream,
                InetSocketAddress local,
                InetSocketAddress remote) {
            super(parent);
            this.stream = stream;
            this.local = local;
            this.remote = remote;
        }

        @Override
        public InetSocketAddress remoteAddress() {
            return remote;
        }

        /**
         * Delivers a UDP payload received from the proxy. Called on the event loop.
         *
         * @param payload The payload, to release.
         */
        void deliver(ByteBuf payload) {
            if (!isActive()) {
                payload.release();
                return;
            }
            pipeline().fireChannelRead(new DatagramPacket(payload, local, remote));
        }

        /** Completes the delivery of the UDP payloads. Called on the event loop. */
        void deliverComplete() {
            if (isActive()) {
                pipeline().fireChannelReadComplete();
            }
        }

        @Override
        public ChannelConfig config() {
            return config;
        }

        @Override
        public boolean isOpen() {
            return open;
        }

        @Override
        public boolean isActive() {
            return open && isRegistered();
        }

        @Override
        public ChannelMetadata metadata() {
            return METADATA;
        }

        @Override
        protected AbstractUnsafe newUnsafe() {
            return new AbstractUnsafe() {
                @Override
                public void connect(
                        SocketAddress remoteAddress,
                        SocketAddress localAddress,
                        ChannelPromise promise) {
                    promise.setFailure(
                            new UnsupportedOperationException("A tunnel is already connected"));
                }
            };
        }

        @Override
        protected boolean isCompatible(EventLoop loop) {
            return true;
        }

        @Override
        protected SocketAddress localAddress0() {
            return local;
        }

        @Override
        protected SocketAddress remoteAddress0() {
            return remote;
        }

        @Override
        protected void doBind(SocketAddress localAddress) {
            throw new UnsupportedOperationException("A tunnel can't be bound");
        }

        @Override
        protected void doDisconnect() {
            doClose();
        }

        @Override
        protected void doClose() {
            open = false;
            stream.closeConnection();
        }

        @Override
        protected void doBeginRead() {
            // The payloads are delivered as they arrive: the QUIC codec reads them all.
        }

        @Override
        protected Object filterOutboundMessage(Object msg) {
            if (msg instanceof DatagramPacket) {
                return msg;
            }
            throw new UnsupportedOperationException(
                    "Unsupported message type: " + msg.getClass().getName());
        }

        @Override
        protected void doWrite(ChannelOutboundBuffer in) {
            boolean written = false;
            for (; ; ) {
                Object msg = in.current();
                if (msg == null) {
                    break;
                }
                stream.send(((DatagramPacket) msg).content().retain());
                written = true;
                in.remove();
            }
            if (written) {
                stream.flush();
            }
        }
    }
}
