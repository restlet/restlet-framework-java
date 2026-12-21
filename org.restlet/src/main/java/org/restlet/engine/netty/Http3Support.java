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
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.handler.codec.http3.Http3;
import io.netty.handler.codec.http3.Http3ClientConnectionHandler;
import io.netty.handler.codec.http3.Http3ErrorCode;
import io.netty.handler.codec.http3.Http3FrameToHttpObjectCodec;
import io.netty.handler.codec.http3.Http3RequestStreamInitializer;
import io.netty.handler.codec.http3.Http3ServerConnectionHandler;
import io.netty.handler.codec.quic.InsecureQuicTokenHandler;
import io.netty.handler.codec.quic.Quic;
import io.netty.handler.codec.quic.QuicChannel;
import io.netty.handler.codec.quic.QuicSslContext;
import io.netty.handler.codec.quic.QuicSslContextBuilder;
import io.netty.handler.codec.quic.QuicStreamChannel;
import io.netty.handler.ssl.ClientAuth;
import io.netty.handler.ssl.SniCompletionEvent;
import io.netty.util.AttributeKey;
import io.netty.util.concurrent.Future;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSession;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedKeyManager;
import org.restlet.engine.connector.AddressFilters;
import org.restlet.engine.connector.AddressRefusedException;
import org.restlet.engine.ssl.DefaultSslContextFactory;
import org.restlet.engine.ssl.SslContextFactory;

/**
 * Experimental HTTP/3 support, over QUIC. All the references to the Netty QUIC and HTTP/3 classes
 * are kept in this class and in {@link Http3ConnectUdp}, so that the optional {@code
 * io.netty:netty-codec-http3} dependency and its native QUIC library are only needed when HTTP/3 is
 * enabled.
 *
 * <p>Limits of this experimental support:
 *
 * <ul>
 *   <li>It requires the native QUIC library of Netty, available for Linux, macOS (x86_64 and
 *       aarch64) and Windows (x86_64).
 *   <li>TLS is provided by BoringSSL, configured from the key and trust stores of the {@link
 *       DefaultSslContextFactory}, and from those of the factories chosen by server name (SNI),
 *       which must have the client authentication settings of the default one. Custom {@link
 *       SslContextFactory} implementations, and the enabled cipher suites and protocols settings,
 *       are not supported.
 *   <li>The client only uses HTTP/3 when asked to ("httpClientTransportMode" set to HTTP3), for
 *       HTTPS URIs, without proxy or, when "proxyConnectUdp" is true, through the CONNECT-UDP
 *       tunnel (RFC 9298) of an HTTP/3 proxy. It doesn't discover HTTP/3 with the "Alt-Svc" header.
 *   <li>Server push, 0-RTT and connection migration are not supported.
 *   <li>QUIC address validation tokens are not cryptographically protected (Netty's insecure token
 *       handler), so the server doesn't resist address spoofing as well as a production QUIC server
 *       would.
 *   <li>HTTP/3 shares the TCP connector's limits ("server.maxConnections", idle timeout), but not
 *       its accept queue or "connector.acceptQueueSize".
 * </ul>
 */
final class Http3Support {

    /** The origin of a client connection, used for SNI and the server certificate check. */
    private static final AttributeKey<InetSocketAddress> PEER =
            AttributeKey.valueOf(Http3Support.class, "peer");

    /** The server name that the client of a QUIC connection requested (SNI). */
    private static final AttributeKey<String> SERVER_NAME =
            AttributeKey.valueOf(Http3Support.class, "serverName");

    /** Default QUIC flow control windows. */
    private static final long MAX_DATA = 16L * 1024 * 1024;

    private static final long MAX_STREAM_DATA = 1024L * 1024;

    private static final long MAX_STREAMS = 100;

    /** The QUIC DATAGRAM frames queued for sending and reading, per connection. */
    private static final int DATAGRAM_QUEUE = 1024;

    private Http3Support() {}

    /**
     * Checks that the native QUIC library can be loaded. Call {@link
     * Http3Availability#ensureAvailable()} instead, which first checks the presence of the optional
     * classes.
     *
     * @throws IllegalStateException If the native QUIC library is not available.
     */
    static void ensureNativeLibrary() {
        if (!Quic.isAvailable()) {
            throw new IllegalStateException(
                    "HTTP/3 requires the native QUIC library of Netty, which is not available on"
                            + " this platform",
                    Quic.unavailabilityCause());
        }
    }

    // ------------------------------------------------------------------ server

    /**
     * Binds an HTTP/3 server on a UDP port.
     *
     * @param group The event loop group.
     * @param address The address to bind.
     * @param factory The SSL context factory of the connector.
     * @param serverNameFactories The SSL context factories by normalized server name (SNI).
     * @param rejectUnknownServerNames True to refuse a requested server name that is not mapped.
     * @param idleTimeoutMs The connection idle timeout, 0 for none.
     * @param admit Called with each new QUIC connection; returning false closes it.
     * @param streamHandler Supplies the handler of each request stream.
     * @param logger The logger of the connector.
     * @return The bound UDP channel.
     * @throws GeneralSecurityException If the TLS settings are invalid.
     * @throws IOException If the key or trust store can't be read.
     * @throws InterruptedException If interrupted while binding.
     */
    static Channel bindServer(
            EventLoopGroup group,
            InetSocketAddress address,
            SslContextFactory factory,
            Map<String, SslContextFactory> serverNameFactories,
            boolean rejectUnknownServerNames,
            long idleTimeoutMs,
            final Predicate<Channel> admit,
            final Supplier<ChannelHandler> streamHandler,
            final Logger logger)
            throws GeneralSecurityException, IOException, InterruptedException {
        DefaultSslContextFactory defaultFactory = toDefaultFactory(factory);
        Map<String, QuicSslContext> byServerName = new HashMap<>();
        for (Map.Entry<String, SslContextFactory> entry : serverNameFactories.entrySet()) {
            DefaultSslContextFactory nameFactory = toDefaultFactory(entry.getValue());
            checkSameClientAuthentication(entry.getKey(), nameFactory, defaultFactory);
            byServerName.put(entry.getKey(), serverSslContext(nameFactory).build());
        }
        // The server name callback always runs, also when the client requests no name, so that
        // the requested name is known. An unknown name to refuse is given a context without
        // certificate, which fails the handshake: a callback that selects no context would leave
        // the connection unanswered.
        QuicSslContext fallback = serverSslContext(defaultFactory).build();
        QuicSslContext unknown =
                rejectUnknownServerNames
                        ? QuicSslContextBuilder.forServer(NO_CERTIFICATE, null)
                                .applicationProtocols(Http3.supportedApplicationProtocols())
                                .build()
                        : fallback;
        QuicSslContext sslContext =
                serverSslContext(defaultFactory)
                        .sni(ServerNames.mapping(byServerName, unknown, fallback))
                        .build();

        final ChannelHandler connectionHandler = new ConnectionHandler(logger);
        final ChannelInitializer<QuicStreamChannel> requestStreamInitializer =
                new ChannelInitializer<>() {
                    @Override
                    protected void initChannel(QuicStreamChannel stream) {
                        stream.pipeline().addLast(new Http3FrameToHttpObjectCodec(true));
                        stream.pipeline().addLast(Writability.HANDLER);
                        stream.pipeline().addLast(streamHandler.get());
                    }
                };

        ChannelHandler codec =
                configure(Http3.newQuicServerCodecBuilder(), idleTimeoutMs)
                        .sslContext(sslContext)
                        .tokenHandler(InsecureQuicTokenHandler.INSTANCE)
                        .handler(
                                new ChannelInitializer<QuicChannel>() {
                                    @Override
                                    protected void initChannel(QuicChannel connection) {
                                        if (!admit.test(connection)) {
                                            connection.close();
                                            return;
                                        }
                                        connection.pipeline().addLast(connectionHandler);
                                        connection
                                                .pipeline()
                                                .addLast(
                                                        new Http3ServerConnectionHandler(
                                                                requestStreamInitializer));
                                    }
                                })
                        .build();

        return new Bootstrap()
                .group(group)
                .channel(NioDatagramChannel.class)
                .handler(codec)
                .bind(address)
                .sync()
                .channel();
    }

    /**
     * Creates a builder of a server QUIC SSL context from an SSL context factory.
     *
     * @param factory The SSL context factory.
     * @return The builder.
     * @throws GeneralSecurityException If the TLS settings are invalid.
     * @throws IOException If the key or trust store can't be read.
     */
    private static QuicSslContextBuilder serverSslContext(DefaultSslContextFactory factory)
            throws GeneralSecurityException, IOException {
        KeyManagerFactory kmf = keyManagerFactory(factory);
        if (kmf == null) {
            throw new IllegalArgumentException("HTTP/3 requires a key store");
        }
        QuicSslContextBuilder builder =
                QuicSslContextBuilder.forServer(kmf, null)
                        .applicationProtocols(Http3.supportedApplicationProtocols());
        TrustManagerFactory tmf = trustManagerFactory(factory);
        if (tmf != null) {
            builder.trustManager(tmf);
        }
        if (factory.isNeedClientAuthentication()) {
            builder.clientAuth(ClientAuth.REQUIRE);
        } else if (factory.isWantClientAuthentication()) {
            builder.clientAuth(ClientAuth.OPTIONAL);
        }
        return builder;
    }

    /** A key manager without certificate, refusing the handshake of an unknown server name. */
    private static final X509ExtendedKeyManager NO_CERTIFICATE =
            new X509ExtendedKeyManager() {
                @Override
                public String[] getClientAliases(String keyType, Principal[] issuers) {
                    return new String[0];
                }

                @Override
                public String chooseClientAlias(
                        String[] keyType, Principal[] issuers, Socket socket) {
                    return null;
                }

                @Override
                public String[] getServerAliases(String keyType, Principal[] issuers) {
                    return new String[0];
                }

                @Override
                public String chooseServerAlias(
                        String keyType, Principal[] issuers, Socket socket) {
                    return null;
                }

                @Override
                public String chooseEngineServerAlias(
                        String keyType, Principal[] issuers, SSLEngine engine) {
                    return null;
                }

                @Override
                public X509Certificate[] getCertificateChain(String alias) {
                    return null;
                }

                @Override
                public PrivateKey getPrivateKey(String alias) {
                    return null;
                }
            };

    /**
     * Checks that a factory chosen by server name has the client authentication settings of the
     * default factory. A QUIC connection is created with the default SSL context, and the server
     * name only switches it to the certificate of another context, not to its client authentication
     * settings.
     *
     * @param name The server name.
     * @param nameFactory The SSL context factory of the server name.
     * @param defaultFactory The default SSL context factory.
     * @throws IllegalArgumentException If the settings differ.
     */
    private static void checkSameClientAuthentication(
            String name,
            DefaultSslContextFactory nameFactory,
            DefaultSslContextFactory defaultFactory) {
        boolean clientAuthentication =
                defaultFactory.isNeedClientAuthentication()
                        || defaultFactory.isWantClientAuthentication();
        boolean same =
                nameFactory.isNeedClientAuthentication()
                                == defaultFactory.isNeedClientAuthentication()
                        && nameFactory.isWantClientAuthentication()
                                == defaultFactory.isWantClientAuthentication()
                        && (!clientAuthentication
                                || (Objects.equals(
                                                nameFactory.getTrustStorePath(),
                                                defaultFactory.getTrustStorePath())
                                        && Objects.equals(
                                                nameFactory.getTrustStoreType(),
                                                defaultFactory.getTrustStoreType())
                                        && Objects.equals(
                                                nameFactory.getTrustStoreProvider(),
                                                defaultFactory.getTrustStoreProvider())
                                        && Objects.equals(
                                                nameFactory.getTrustManagerAlgorithm(),
                                                defaultFactory.getTrustManagerAlgorithm())));
        if (!same) {
            throw new IllegalArgumentException(
                    "With HTTP/3, the SSL context factory of the server name '"
                            + name
                            + "' must have the client authentication settings (need, want and"
                            + " trust store) of the default SSL context factory");
        }
    }

    /**
     * Handles the events of a QUIC connection: records the server name that its client requested
     * (SNI), and logs a failed TLS handshake as a client error.
     */
    private static final class ConnectionHandler extends ChannelInboundHandlerAdapter {

        private final Logger logger;

        ConnectionHandler(Logger logger) {
            this.logger = logger;
        }

        @Override
        public boolean isSharable() {
            return true;
        }

        @Override
        public void userEventTriggered(ChannelHandlerContext ctx, Object event) throws Exception {
            if (event instanceof SniCompletionEvent sni
                    && sni.isSuccess()
                    && sni.hostname() != null) {
                ctx.channel().attr(SERVER_NAME).set(sni.hostname().toLowerCase(Locale.ROOT));
            }
            super.userEventTriggered(ctx, event);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            if (cause instanceof SSLException) {
                // A client that fails the handshake, for example with a server name refused by
                // "rejectUnknownServerNames", is a client error, not a server fault. QUIC closes
                // the connection itself, telling the client why: closing it here could stop that.
                logger.log(
                        Level.FINE,
                        "TLS handshake with {0} failed: {1}",
                        new Object[] {remoteSocketAddress(ctx.channel()), cause.getMessage()});
            } else {
                ctx.fireExceptionCaught(cause);
            }
        }
    }

    /**
     * Stops reading a request stream whose response is complete, which asks the client to stop
     * sending the request with H3_NO_ERROR (RFC 9114, section 4.1.2), and discards what is left of
     * it.
     *
     * @param stream The request stream.
     */
    static void stopReading(Channel stream) {
        if (stream instanceof QuicStreamChannel quicStream) {
            quicStream.shutdownInput(Http3ErrorCode.H3_NO_ERROR.code());
        }
    }

    /**
     * Returns the server name that the client of a QUIC connection requested (SNI).
     *
     * @param connection The QUIC connection.
     * @return The requested server name in lower case, or null if none.
     */
    static String serverName(Channel connection) {
        return connection.attr(SERVER_NAME).get();
    }

    private static <B extends io.netty.handler.codec.quic.QuicCodecBuilder<B>> B configure(
            B builder, long idleTimeoutMs) {
        if (idleTimeoutMs > 0) {
            builder.maxIdleTimeout(idleTimeoutMs, TimeUnit.MILLISECONDS);
        }
        return builder.initialMaxData(MAX_DATA)
                .initialMaxStreamDataBidirectionalLocal(MAX_STREAM_DATA)
                .initialMaxStreamDataBidirectionalRemote(MAX_STREAM_DATA)
                .initialMaxStreamsBidirectional(MAX_STREAMS);
    }

    /**
     * Returns the UDP address of the peer of a QUIC connection.
     *
     * @param connection The QUIC connection.
     * @return The UDP address of the peer.
     */
    static SocketAddress remoteSocketAddress(Channel connection) {
        return ((QuicChannel) connection).remoteSocketAddress();
    }

    /**
     * Returns the local UDP address of a QUIC connection.
     *
     * @param connection The QUIC connection.
     * @return The local UDP address.
     */
    static SocketAddress localSocketAddress(Channel connection) {
        return ((QuicChannel) connection).localSocketAddress();
    }

    /**
     * Returns the TLS session of a QUIC connection.
     *
     * @param connection The QUIC connection.
     * @return The TLS session, or null.
     */
    static SSLSession sslSession(Channel connection) {
        return (connection instanceof QuicChannel quic && quic.sslEngine() != null)
                ? quic.sslEngine().getSession()
                : null;
    }

    // ------------------------------------------------------------------ client

    /**
     * HTTP/3 client: one UDP channel shared by the QUIC connections of a client connector, and
     * another one, opened on first use, by its QUIC connections to CONNECT-UDP proxies.
     */
    static final class Client {

        private final EventLoopGroup group;

        private final QuicSslContext sslContext;

        private final long idleTimeoutMs;

        /** The UDP channel of the direct connections, bound on creation. */
        private Channel datagramChannel;

        /** The UDP channel of the connections to CONNECT-UDP proxies, opened on first use. */
        private Channel proxyDatagramChannel;

        private Client(EventLoopGroup group, QuicSslContext sslContext, long idleTimeoutMs) {
            this.group = group;
            this.sslContext = sslContext;
            this.idleTimeoutMs = idleTimeoutMs;
        }

        /**
         * Creates a QUIC client codec, choosing the TLS peer of each connection from its {@link
         * #PEER} attribute.
         *
         * @param maxUdpPayload The max UDP payload to send and receive, or 0 for the default.
         * @param datagrams True to support QUIC DATAGRAM frames.
         * @return The codec.
         */
        private ChannelHandler newCodec(long maxUdpPayload, boolean datagrams) {
            var builder =
                    configure(Http3.newQuicClientCodecBuilder(), idleTimeoutMs)
                            .sslEngineProvider(
                                    connection -> {
                                        InetSocketAddress peer = connection.attr(PEER).get();
                                        return (peer == null)
                                                ? sslContext.newEngine(connection.alloc())
                                                : sslContext.newEngine(
                                                        connection.alloc(),
                                                        NettyClientHelper.peerHost(
                                                                peer.getHostString()),
                                                        peer.getPort());
                                    });
            if (maxUdpPayload > 0) {
                builder.maxSendUdpPayloadSize(maxUdpPayload).maxRecvUdpPayloadSize(maxUdpPayload);
            }
            if (datagrams) {
                builder.datagram(DATAGRAM_QUEUE, DATAGRAM_QUEUE);
            }
            return builder.build();
        }

        /**
         * Creates an HTTP/3 client.
         *
         * @param group The event loop group.
         * @param factory The SSL context factory of the connector.
         * @param hostnameVerification Whether to check the server certificate host name.
         * @param idleTimeoutMs The connection idle timeout, 0 for none.
         * @return The client.
         * @throws GeneralSecurityException If the TLS settings are invalid.
         * @throws IOException If the key or trust store can't be read.
         * @throws InterruptedException If interrupted while binding.
         */
        static Client create(
                EventLoopGroup group,
                SslContextFactory factory,
                boolean hostnameVerification,
                long idleTimeoutMs)
                throws GeneralSecurityException, IOException, InterruptedException {
            DefaultSslContextFactory defaultFactory = toDefaultFactory(factory);
            TrustManagerFactory tmf = trustManagerFactory(defaultFactory);
            if (tmf == null) {
                tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
                tmf.init((KeyStore) null);
            }

            QuicSslContextBuilder builder =
                    QuicSslContextBuilder.forClient()
                            .trustManager(tmf)
                            .applicationProtocols(Http3.supportedApplicationProtocols());
            KeyManagerFactory kmf = keyManagerFactory(defaultFactory);
            if (kmf != null) {
                builder.keyManager(kmf, null);
            }
            if (hostnameVerification) {
                builder.endpointIdentificationAlgorithm("HTTPS");
            }
            Client result = new Client(group, builder.build(), idleTimeoutMs);
            result.datagramChannel = result.bind(0, false);
            return result;
        }

        /**
         * Binds a UDP channel with a QUIC client codec.
         *
         * @param maxUdpPayload The max UDP payload, or 0 for the default.
         * @param datagrams True to support QUIC DATAGRAM frames.
         * @return The UDP channel.
         * @throws InterruptedException If interrupted while binding.
         */
        private Channel bind(long maxUdpPayload, boolean datagrams) throws InterruptedException {
            return new Bootstrap()
                    .group(group)
                    .channel(NioDatagramChannel.class)
                    .handler(newCodec(maxUdpPayload, datagrams))
                    .bind(0)
                    .sync()
                    .channel();
        }

        /**
         * Closes the UDP channels, once the connector closed its QUIC connections, so that their
         * CONNECTION_CLOSE frames, and those of the proxy connections that the tunnels close in
         * turn, could still be sent. The UDP channel of the proxy connections closes first, as the
         * tunnels write to it.
         *
         * @param timeoutMs How long to wait for each channel to close.
         */
        void close(long timeoutMs) {
            Channel proxy;
            synchronized (this) {
                proxy = proxyDatagramChannel;
            }
            if (proxy != null) {
                proxy.close().awaitUninterruptibly(timeoutMs);
            }
            datagramChannel.close().awaitUninterruptibly(timeoutMs);
        }

        /**
         * Opens a QUIC connection to an origin.
         *
         * @param host The host name.
         * @param port The port.
         * @param timeoutMs The connect timeout.
         * @param filter The address filter, or null.
         * @return The QUIC connection.
         * @throws IOException If the connection fails.
         * @throws AddressRefusedException If the filter refuses the resolved address.
         */
        Channel connect(String host, int port, long timeoutMs, Predicate<InetSocketAddress> filter)
                throws IOException {
            InetSocketAddress remote = new InetSocketAddress(host, port);
            if (remote.isUnresolved()) {
                throw new java.net.UnknownHostException(host);
            }
            // The resolved address is checked, then connected to as checked.
            if (!AddressFilters.test(filter, remote)) {
                throw new AddressRefusedException(host, remote);
            }
            Future<QuicChannel> future =
                    QuicChannel.newBootstrap(datagramChannel)
                            .attr(PEER, InetSocketAddress.createUnresolved(host, port))
                            .handler(new Http3ClientConnectionHandler())
                            .remoteAddress(remote)
                            .connect();
            return NettyFutures.await(
                    future, timeoutMs, "Unable to connect with HTTP/3 to " + host + ":" + port);
        }

        /**
         * Opens a QUIC connection to an origin through a CONNECT-UDP tunnel of an HTTP/3 proxy (RFC
         * 9298).
         *
         * @param target The tunnel to open.
         * @param timeoutMs The connect timeout.
         * @return The QUIC connection to the origin.
         * @throws Http3ConnectUdp.RefusedException If the proxy can't or won't tunnel.
         * @throws IOException If the tunnel or the connection through it fails, or with an {@link
         *     io.netty.handler.proxy.HttpProxyHandler.HttpProxyConnectException} if the proxy
         *     requires authentication.
         */
        Channel connect(Http3ConnectUdp.Target target, long timeoutMs) throws IOException {
            InetSocketAddress proxy = new InetSocketAddress(target.proxyHost(), target.proxyPort());
            if (proxy.isUnresolved()) {
                throw new Http3ConnectUdp.RefusedException(
                        "Unable to resolve the proxy " + target.proxyHost(),
                        true,
                        new java.net.UnknownHostException(target.proxyHost()));
            }
            return Http3ConnectUdp.open(
                    proxyDatagramChannel(),
                    proxy,
                    target,
                    () -> newCodec(Http3ConnectUdp.INNER_UDP_PAYLOAD, false),
                    PEER,
                    timeoutMs);
        }

        /**
         * Returns the UDP channel of the connections to CONNECT-UDP proxies, opening it on first
         * use. It closes with the UDP channel of the client.
         *
         * @return The UDP channel.
         * @throws IOException If it can't be opened.
         */
        private synchronized Channel proxyDatagramChannel() throws IOException {
            if (proxyDatagramChannel == null) {
                try {
                    final Channel channel = bind(Http3ConnectUdp.OUTER_UDP_PAYLOAD, true);
                    datagramChannel.closeFuture().addListener(f -> channel.close());
                    if (!datagramChannel.isOpen()) {
                        channel.close();
                    }
                    proxyDatagramChannel = channel;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new java.io.InterruptedIOException(
                            "Interrupted while creating the HTTP/3 proxy client");
                }
            }
            return proxyDatagramChannel;
        }

        /**
         * Opens a request stream on a QUIC connection.
         *
         * @param connection The QUIC connection.
         * @param handler The handler of the stream, added after the HTTP/3 to HTTP/1 codec.
         * @param decompressor The response content decompressor, or null.
         * @param timeoutMs The timeout.
         * @return The request stream.
         * @throws IOException If the stream can't be opened.
         */
        Channel openStream(
                Channel connection,
                final ChannelHandler handler,
                final ChannelHandler decompressor,
                long timeoutMs)
                throws IOException {
            Future<QuicStreamChannel> future =
                    Http3.newRequestStreamBootstrap(
                                    (QuicChannel) connection,
                                    new Http3RequestStreamInitializer() {
                                        @Override
                                        protected void initRequestStream(QuicStreamChannel ch) {
                                            ch.pipeline()
                                                    .addLast(
                                                            new Http3FrameToHttpObjectCodec(false));
                                            if (decompressor != null) {
                                                ch.pipeline().addLast(decompressor);
                                            }
                                            ch.pipeline().addLast(Writability.HANDLER);
                                            ch.pipeline().addLast(handler);
                                        }
                                    })
                            .option(ChannelOption.AUTO_READ, false)
                            .create();
            return NettyFutures.await(future, timeoutMs, "Unable to open an HTTP/3 stream");
        }
    }

    private static DefaultSslContextFactory toDefaultFactory(SslContextFactory factory) {
        if (factory instanceof DefaultSslContextFactory defaultFactory) {
            return defaultFactory;
        }
        throw new IllegalArgumentException(
                "HTTP/3 only supports the DefaultSslContextFactory, not "
                        + factory.getClass().getName());
    }

    private static KeyManagerFactory keyManagerFactory(DefaultSslContextFactory factory)
            throws GeneralSecurityException, IOException {
        try {
            return factory.createKeyManagerFactory();
        } catch (Exception e) {
            throw asSslException(e, "Unable to load the key store");
        }
    }

    private static TrustManagerFactory trustManagerFactory(DefaultSslContextFactory factory)
            throws GeneralSecurityException, IOException {
        try {
            return factory.createTrustManagerFactory();
        } catch (Exception e) {
            throw asSslException(e, "Unable to load the trust store");
        }
    }

    /**
     * Rethrows the specific exceptions of the key store loading, and wraps the others.
     *
     * @param e The exception.
     * @param message The message of the wrapping exception.
     * @return The IOException wrapping an unexpected checked exception.
     * @throws GeneralSecurityException If e is one.
     */
    private static IOException asSslException(Exception e, String message)
            throws GeneralSecurityException {
        if (e instanceof RuntimeException re) {
            throw re;
        }
        if (e instanceof GeneralSecurityException gse) {
            throw gse;
        }
        if (e instanceof IOException ioe) {
            return ioe;
        }
        return new IOException(message, e);
    }
}
