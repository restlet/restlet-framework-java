/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.engine.netty;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.ChannelInputShutdownEvent;
import io.netty.channel.socket.DatagramPacket;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.handler.codec.http3.DefaultHttp3DataFrame;
import io.netty.handler.codec.http3.DefaultHttp3HeadersFrame;
import io.netty.handler.codec.http3.DefaultHttp3SettingsFrame;
import io.netty.handler.codec.http3.Http3;
import io.netty.handler.codec.http3.Http3DataFrame;
import io.netty.handler.codec.http3.Http3Headers;
import io.netty.handler.codec.http3.Http3HeadersFrame;
import io.netty.handler.codec.http3.Http3ServerConnectionHandler;
import io.netty.handler.codec.http3.Http3Settings;
import io.netty.handler.codec.quic.InsecureQuicTokenHandler;
import io.netty.handler.codec.quic.QuicChannel;
import io.netty.handler.codec.quic.QuicDatagramExtensionEvent;
import io.netty.handler.codec.quic.QuicServerCodecBuilder;
import io.netty.handler.codec.quic.QuicSslContext;
import io.netty.handler.codec.quic.QuicSslContextBuilder;
import io.netty.handler.codec.quic.QuicStreamChannel;
import io.netty.util.ReferenceCountUtil;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.KeyManagerFactory;

/**
 * A minimal MASQUE proxy for the tests: an HTTP/3 proxy accepting CONNECT-UDP requests (RFC 9298)
 * to the default URI template, relaying the UDP payloads of HTTP Datagrams carried by QUIC DATAGRAM
 * frames or DATAGRAM capsules, and, on the same port number over TCP, a CONNECT proxy for the
 * fallback.
 */
final class ConnectUdpProxy {

    private static final Pattern PATH =
            Pattern.compile("/\\.well-known/masque/udp/([^/]+)/(\\d+)/");

    /** Whether the settings advertise the extended CONNECT method and HTTP Datagrams. */
    volatile boolean advertiseConnectUdp = true;

    /**
     * Whether the QUIC DATAGRAM frames are supported. Without them, advertising HTTP Datagrams
     * breaks RFC 9297.
     */
    volatile boolean quicDatagrams = true;

    /**
     * Whether the UDP payloads are limited to 1200 bytes, so that the QUIC DATAGRAM frames are too
     * small for the inner packets, which then go in capsules.
     */
    volatile boolean smallUdpPayload;

    /** Whether the acceptance has a Content-Type, which the capsule protocol forbids. */
    volatile boolean malformedAcceptance;

    /** Whether an unknown capsule, larger than a DATAGRAM capsule may be, precedes the others. */
    volatile boolean largeUnknownCapsule;

    /** Whether the CONNECT-UDP requests are left unanswered. */
    volatile boolean silent;

    /** The status refusing CONNECT-UDP requests, or 0 to accept them. */
    volatile int refusal;

    /** The "Proxy-Authorization" required, or null. */
    volatile String requiredAuthorization;

    /** Whether the UDP side is started at all. */
    volatile boolean udp = true;

    /** The CONNECT-UDP requests. */
    final AtomicInteger requests = new AtomicInteger();

    /** The tunnels opened. */
    final AtomicInteger tunnels = new AtomicInteger();

    /** The request paths of CONNECT-UDP. */
    final List<String> paths = new CopyOnWriteArrayList<>();

    /** The "Proxy-Authorization" headers of CONNECT-UDP, "" when missing. */
    final List<String> authorizations = new CopyOnWriteArrayList<>();

    final AtomicInteger quicDatagramsIn = new AtomicInteger();

    final AtomicInteger quicDatagramsOut = new AtomicInteger();

    final AtomicInteger capsulesIn = new AtomicInteger();

    final AtomicInteger capsulesOut = new AtomicInteger();

    /** The open relays to the targets. */
    final Set<Channel> relays = ConcurrentHashMap.newKeySet();

    /** The CONNECT requests over TCP. */
    final AtomicInteger tcpTunnels = new AtomicInteger();

    private EventLoopGroup group;

    private Channel udpChannel;

    private ServerSocket tcp;

    private int port;

    /**
     * Starts the proxy.
     *
     * @param keystore The PKCS12 key store of the certificate of the proxy.
     * @param password The password of the key store and key.
     */
    void start(Path keystore, String password) throws Exception {
        group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(keystore)) {
            ks.load(in, password.toCharArray());
        }
        KeyManagerFactory kmf =
                KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, password.toCharArray());
        QuicSslContext ssl =
                QuicSslContextBuilder.forServer(kmf, null)
                        .applicationProtocols(Http3.supportedApplicationProtocols())
                        .build();

        // The TCP port is chosen first, as Windows reserves some TCP port ranges that a UDP port
        // can fall in. The TCP ports whose UDP port is taken stay bound until a pair is found, so
        // that they don't come back.
        List<ServerSocket> taken = new ArrayList<>();
        try {
            for (int attempt = 1; ; attempt++) {
                tcp = new ServerSocket(0);
                port = tcp.getLocalPort();
                if (!udp) {
                    break;
                }
                try {
                    udpChannel =
                            new Bootstrap()
                                    .group(group)
                                    .channel(NioDatagramChannel.class)
                                    .handler(codec(ssl))
                                    .bind(new InetSocketAddress(port))
                                    .sync()
                                    .channel();
                    break;
                } catch (Exception e) {
                    // Netty rethrows the BindException, undeclared.
                    taken.add(tcp);
                    tcp = null;
                    if (!(e instanceof BindException) || attempt == 20) {
                        throw e;
                    }
                }
            }
        } finally {
            for (ServerSocket socket : taken) {
                socket.close();
            }
        }
        Thread.ofVirtual().name("connect-udp-proxy-tcp").start(this::acceptTcp);
    }

    int port() {
        return port;
    }

    private ChannelHandler codec(QuicSslContext ssl) {
        QuicServerCodecBuilder builder =
                Http3.newQuicServerCodecBuilder()
                        .sslContext(ssl)
                        .maxIdleTimeout(30, TimeUnit.SECONDS)
                        .initialMaxData(16L * 1024 * 1024)
                        .initialMaxStreamDataBidirectionalLocal(1024L * 1024)
                        .initialMaxStreamDataBidirectionalRemote(1024L * 1024)
                        .initialMaxStreamsBidirectional(100)
                        .maxSendUdpPayloadSize(smallUdpPayload ? 1200 : 1350)
                        .maxRecvUdpPayloadSize(smallUdpPayload ? 1200 : 1350)
                        .tokenHandler(InsecureQuicTokenHandler.INSTANCE);
        if (quicDatagrams) {
            builder.datagram(1024, 1024);
        }
        return builder.handler(
                        new ChannelInitializer<QuicChannel>() {
                            @Override
                            protected void initChannel(QuicChannel connection) {
                                final ConnectionState state = new ConnectionState();
                                Http3Settings settings =
                                        new Http3Settings()
                                                .enableConnectProtocol(advertiseConnectUdp)
                                                .enableH3Datagram(advertiseConnectUdp);
                                connection
                                        .pipeline()
                                        .addLast(
                                                new Http3ServerConnectionHandler(
                                                        new ChannelInitializer<
                                                                QuicStreamChannel>() {
                                                            @Override
                                                            protected void initChannel(
                                                                    QuicStreamChannel stream) {
                                                                stream.pipeline()
                                                                        .addLast(
                                                                                new ProxyStream(
                                                                                        state));
                                                            }
                                                        },
                                                        null,
                                                        null,
                                                        new DefaultHttp3SettingsFrame(settings),
                                                        true));
                                connection.pipeline().addLast(state);
                            }
                        })
                .build();
    }

    /** The QUIC connection of a client: receives its QUIC DATAGRAM frames. */
    private final class ConnectionState extends ChannelInboundHandlerAdapter {

        private volatile int maxDatagramLength = -1;

        private final Map<Long, ProxyStream> streams = new ConcurrentHashMap<>();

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
                long quarterStreamId = Http3ConnectUdp.readVarInt(datagram);
                long context = Http3ConnectUdp.readVarInt(datagram);
                ProxyStream stream = streams.get(quarterStreamId);
                if (stream != null && context == 0) {
                    quicDatagramsIn.incrementAndGet();
                    stream.toTarget(datagram.retainedSlice());
                }
            } finally {
                datagram.release();
            }
        }
    }

    /** A request stream: a CONNECT-UDP request, then its tunnel. */
    private final class ProxyStream extends ChannelInboundHandlerAdapter {

        private final ConnectionState state;

        private QuicStreamChannel stream;

        private Channel relay;

        private InetSocketAddress target;

        private ByteBuf pending;

        private final Http3ConnectUdp.CapsuleReader capsules = new Http3ConnectUdp.CapsuleReader();

        ProxyStream(ConnectionState state) {
            this.state = state;
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
            try {
                if (msg instanceof Http3HeadersFrame headers) {
                    handleRequest(ctx, headers.headers());
                } else if (msg instanceof Http3DataFrame data && relay != null) {
                    if (pending == null) {
                        pending = ctx.alloc().buffer();
                    }
                    pending.writeBytes(data.content());
                    capsules.read(
                            pending,
                            payload -> {
                                capsulesIn.incrementAndGet();
                                toTarget(payload);
                            });
                    pending.discardReadBytes();
                }
            } finally {
                ReferenceCountUtil.release(msg);
            }
        }

        private void handleRequest(ChannelHandlerContext ctx, Http3Headers headers) {
            stream = (QuicStreamChannel) ctx.channel();
            requests.incrementAndGet();
            String path = String.valueOf(headers.path());
            paths.add(path);
            CharSequence authorization = headers.get("proxy-authorization");
            authorizations.add((authorization == null) ? "" : authorization.toString());

            Matcher matcher = PATH.matcher(path);
            if (!"CONNECT".contentEquals(headers.method())
                    || !Http3ConnectUdp.PROTOCOL.contentEquals(String.valueOf(headers.protocol()))
                    || !"?1".contentEquals(String.valueOf(headers.get("capsule-protocol")))
                    || !matcher.matches()) {
                respond(ctx, 400, true);
                return;
            }
            String required = requiredAuthorization;
            if (required != null
                    && (authorization == null || !required.contentEquals(authorization))) {
                DefaultHttp3HeadersFrame refusal = new DefaultHttp3HeadersFrame();
                refusal.headers().status("407").set("proxy-authenticate", "Basic realm=\"proxy\"");
                ctx.writeAndFlush(refusal).addListener(QuicStreamChannel.SHUTDOWN_OUTPUT);
                return;
            }
            if (refusal != 0) {
                respond(ctx, refusal, true);
                return;
            }
            if (silent) {
                // Never answers.
                return;
            }

            try {
                String host = URLDecoder.decode(matcher.group(1), StandardCharsets.UTF_8);
                InetAddress address = InetAddress.getByName(host);
                target = new InetSocketAddress(address, Integer.parseInt(matcher.group(2)));
            } catch (IOException e) {
                respond(ctx, 502, true);
                return;
            }
            ChannelFuture bound =
                    new Bootstrap()
                            .group(ctx.channel().eventLoop())
                            .channel(NioDatagramChannel.class)
                            .handler(
                                    new SimpleChannelInboundHandler<DatagramPacket>() {
                                        @Override
                                        protected void channelRead0(
                                                ChannelHandlerContext relayCtx,
                                                DatagramPacket packet) {
                                            toClient(packet.content());
                                        }
                                    })
                            .bind(new InetSocketAddress(0));
            bound.addListener(
                    f -> {
                        if (!f.isSuccess()) {
                            respond(ctx, 502, true);
                            return;
                        }
                        relay = bound.channel();
                        relays.add(relay);
                        relay.closeFuture().addListener(c -> relays.remove(relay));
                        state.streams.put(stream.streamId() / 4, this);
                        tunnels.incrementAndGet();
                        DefaultHttp3HeadersFrame ok = new DefaultHttp3HeadersFrame();
                        ok.headers().status("200").set("capsule-protocol", "?1");
                        if (malformedAcceptance) {
                            ok.headers().set("content-type", "application/octet-stream");
                        }
                        ctx.write(ok);
                        if (largeUnknownCapsule) {
                            // Skipped by the client, as RFC 9297 asks, in several DATA frames.
                            int length = Http3ConnectUdp.MAX_CAPSULE + 4096;
                            ByteBuf header = ctx.alloc().buffer(16);
                            Http3ConnectUdp.writeVarInt(header, 0x2A);
                            Http3ConnectUdp.writeVarInt(header, length);
                            ctx.write(new DefaultHttp3DataFrame(header));
                            for (int sent = 0; sent < length; sent += 16_384) {
                                ByteBuf chunk = ctx.alloc().buffer(16_384);
                                chunk.writeZero(Math.min(16_384, length - sent));
                                ctx.write(new DefaultHttp3DataFrame(chunk));
                            }
                        }
                        ctx.flush();
                    });
        }

        private void respond(ChannelHandlerContext ctx, int status, boolean end) {
            DefaultHttp3HeadersFrame response = new DefaultHttp3HeadersFrame();
            response.headers().status(Integer.toString(status));
            ChannelFuture future = ctx.writeAndFlush(response);
            if (end) {
                future.addListener(QuicStreamChannel.SHUTDOWN_OUTPUT);
            }
        }

        /** Sends a UDP payload of the client to the target. */
        void toTarget(ByteBuf payload) {
            Channel current = relay;
            if (current == null) {
                payload.release();
                return;
            }
            current.writeAndFlush(new DatagramPacket(payload, target));
        }

        /** Sends a UDP payload of the target to the client. */
        private void toClient(ByteBuf payload) {
            long quarterStreamId = stream.streamId() / 4;
            int length = Http3ConnectUdp.varIntSize(quarterStreamId) + 1 + payload.readableBytes();
            if (quicDatagrams && length <= state.maxDatagramLength) {
                ByteBuf datagram = stream.parent().alloc().directBuffer(length);
                Http3ConnectUdp.writeHttpDatagram(datagram, quarterStreamId, payload);
                quicDatagramsOut.incrementAndGet();
                stream.parent().writeAndFlush(datagram);
            } else {
                ByteBuf capsule = stream.alloc().buffer(length + 8);
                Http3ConnectUdp.writeDatagramCapsule(capsule, payload);
                capsulesOut.incrementAndGet();
                stream.writeAndFlush(new DefaultHttp3DataFrame(capsule));
            }
        }

        @Override
        public void userEventTriggered(ChannelHandlerContext ctx, Object event) {
            if (event == ChannelInputShutdownEvent.INSTANCE) {
                ctx.close();
            }
            ctx.fireUserEventTriggered(event);
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            if (stream != null) {
                state.streams.remove(stream.streamId() / 4);
            }
            if (relay != null) {
                relay.close();
            }
            if (pending != null) {
                pending.release();
                pending = null;
            }
            ctx.fireChannelInactive();
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            ctx.close();
        }
    }

    // ------------------------------------------------------------------ TCP

    private void acceptTcp() {
        while (!tcp.isClosed()) {
            try {
                Socket client = tcp.accept();
                Thread.ofVirtual().start(() -> tunnelTcp(client));
            } catch (IOException e) {
                return;
            }
        }
    }

    private void tunnelTcp(Socket client) {
        try (client) {
            InputStream in = client.getInputStream();
            StringBuilder head = new StringBuilder();
            while (!head.toString().endsWith("\r\n\r\n")) {
                int b = in.read();
                if (b < 0) {
                    return;
                }
                head.append((char) b);
            }
            String[] requestLine = head.substring(0, head.indexOf("\r\n")).split(" ");
            String authority = requestLine[1];
            int colon = authority.lastIndexOf(':');
            tcpTunnels.incrementAndGet();
            try (Socket origin =
                    new Socket(
                            authority.substring(0, colon),
                            Integer.parseInt(authority.substring(colon + 1)))) {
                OutputStream out = client.getOutputStream();
                out.write(
                        "HTTP/1.1 200 Connection established\r\n\r\n"
                                .getBytes(StandardCharsets.US_ASCII));
                out.flush();
                Thread upstream =
                        Thread.ofVirtual()
                                .start(
                                        () -> {
                                            try {
                                                in.transferTo(origin.getOutputStream());
                                                origin.shutdownOutput();
                                            } catch (IOException e) {
                                                // Closed.
                                            }
                                        });
                origin.getInputStream().transferTo(out);
                upstream.join(5000);
            }
        } catch (IOException e) {
            // Closed.
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Stops the proxy. */
    void close() throws Exception {
        if (tcp != null) {
            tcp.close();
        }
        if (udpChannel != null) {
            udpChannel.close().sync();
        }
        if (group != null) {
            group.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
        }
    }
}
