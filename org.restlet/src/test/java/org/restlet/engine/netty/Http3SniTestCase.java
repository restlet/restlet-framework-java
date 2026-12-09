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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.handler.codec.http3.DefaultHttp3HeadersFrame;
import io.netty.handler.codec.http3.Http3;
import io.netty.handler.codec.http3.Http3ClientConnectionHandler;
import io.netty.handler.codec.http3.Http3DataFrame;
import io.netty.handler.codec.http3.Http3HeadersFrame;
import io.netty.handler.codec.http3.Http3RequestStreamInboundHandler;
import io.netty.handler.codec.quic.Quic;
import io.netty.handler.codec.quic.QuicChannel;
import io.netty.handler.codec.quic.QuicClosedChannelException;
import io.netty.handler.codec.quic.QuicSslContext;
import io.netty.handler.codec.quic.QuicSslContextBuilder;
import io.netty.handler.codec.quic.QuicStreamChannel;
import io.netty.handler.ssl.util.InsecureTrustManagerFactory;
import io.netty.util.CharsetUtil;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.restlet.Context;
import org.restlet.Server;
import org.restlet.data.Protocol;
import org.restlet.engine.Engine;
import org.restlet.engine.connector.HttpsServerHelper;
import org.restlet.engine.ssl.DefaultSslContextFactory;
import org.restlet.engine.ssl.SslContextFactory;
import org.restlet.engine.ssl.SslUtils;

/**
 * Checks that the experimental HTTP/3 server chooses its certificate by the server name that the
 * client requests (SNI), and passes that name to the application (#1816). Skipped when the native
 * QUIC library of Netty is not available on the build platform.
 */
class Http3SniTestCase {

    @TempDir static Path keyStores;

    private Server server;

    private EventLoopGroup group;

    private Channel datagramChannel;

    @BeforeAll
    static void requireQuic() {
        assumeTrue(Quic.isAvailable(), "The native QUIC library is not available");
    }

    @BeforeEach
    void setUp() {
        Engine.register(false);
        Engine.getInstance().getRegisteredServers().add(new HttpsServerHelper(null));
        group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
    }

    @AfterEach
    void tearDown() throws Exception {
        if (datagramChannel != null) {
            datagramChannel.close().awaitUninterruptibly(5, TimeUnit.SECONDS);
        }
        group.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS);
        if (server != null) {
            server.stop();
        }
        Engine.clearThreadLocalVariables();
    }

    private void startServer(String... parameters) throws Exception {
        startServer(NettyServerSniTestCase.factory(keyStores, "a.example.test"), parameters);
    }

    private void startServer(SslContextFactory aFactory, String... parameters) throws Exception {
        Map<String, SslContextFactory> names = new LinkedHashMap<>();
        names.put("a.example.test", aFactory);
        names.put(
                "*.b.example.test",
                NettyServerSniTestCase.factory(keyStores, "wild.b.example.test"));

        Context context = new Context();
        context.getAttributes()
                .put(
                        "sslContextFactory",
                        NettyServerSniTestCase.factory(keyStores, "default.test"));
        context.getAttributes().put(SslUtils.SERVER_NAME_SSL_CONTEXT_FACTORIES, names);
        context.getParameters().add("http.transport.protocols", "HTTP1_1,HTTP3");
        for (int i = 0; i < parameters.length; i += 2) {
            context.getParameters().add(parameters[i], parameters[i + 1]);
        }
        // On a busy machine, the UDP port having the number of the ephemeral TCP port may stay
        // taken through the connector's own attempts: try again with a new server.
        for (int attempt = 1; ; attempt++) {
            server =
                    new Server(context, Protocol.HTTPS, 0, NettyServerSniTestCase.SERVER_NAME_ECHO);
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

    /** The certificate and the answer that a client got. */
    record Exchange(String commonName, String body) {}

    /** Connects with QUIC, requesting a server name, and sends a GET request over HTTP/3. */
    private Exchange exchange(final String serverName) throws Exception {
        final int port = server.getActualPort();
        final QuicSslContext sslContext =
                QuicSslContextBuilder.forClient()
                        .trustManager(InsecureTrustManagerFactory.INSTANCE)
                        .applicationProtocols(Http3.supportedApplicationProtocols())
                        .build();
        ChannelHandler codec =
                Http3.newQuicClientCodecBuilder()
                        .sslEngineProvider(
                                connection ->
                                        (serverName != null)
                                                ? sslContext.newEngine(
                                                        connection.alloc(), serverName, port)
                                                : sslContext.newEngine(connection.alloc()))
                        .maxIdleTimeout(30_000, TimeUnit.MILLISECONDS)
                        .initialMaxData(1_000_000)
                        .initialMaxStreamDataBidirectionalLocal(1_000_000)
                        .build();
        if (datagramChannel != null) {
            datagramChannel.close().awaitUninterruptibly(5, TimeUnit.SECONDS);
        }
        datagramChannel =
                new Bootstrap()
                        .group(group)
                        .channel(NioDatagramChannel.class)
                        .handler(codec)
                        .bind(0)
                        .sync()
                        .channel();

        QuicChannel connection =
                QuicChannel.newBootstrap(datagramChannel)
                        .handler(new Http3ClientConnectionHandler())
                        .remoteAddress(new InetSocketAddress("127.0.0.1", port))
                        .connect()
                        .get(30, TimeUnit.SECONDS);
        try {
            X509Certificate certificate =
                    (X509Certificate) connection.sslEngine().getSession().getPeerCertificates()[0];
            String commonName =
                    certificate.getSubjectX500Principal().getName().replaceFirst("^CN=", "");

            final CompletableFuture<String> body = new CompletableFuture<>();
            final StringBuilder content = new StringBuilder();
            QuicStreamChannel stream =
                    Http3.newRequestStream(
                                    connection,
                                    new Http3RequestStreamInboundHandler() {
                                        @Override
                                        protected void channelRead(
                                                ChannelHandlerContext ctx,
                                                Http3HeadersFrame frame) {
                                            // Only the end of the stream matters.
                                        }

                                        @Override
                                        protected void channelRead(
                                                ChannelHandlerContext ctx, Http3DataFrame frame) {
                                            content.append(
                                                    frame.content().toString(CharsetUtil.UTF_8));
                                            frame.release();
                                        }

                                        @Override
                                        protected void channelInputClosed(
                                                ChannelHandlerContext ctx) {
                                            body.complete(content.toString());
                                            ctx.close();
                                        }
                                    })
                            .get(30, TimeUnit.SECONDS);
            DefaultHttp3HeadersFrame request = new DefaultHttp3HeadersFrame();
            request.headers()
                    .method("GET")
                    .path("/")
                    .scheme("https")
                    .authority((serverName != null) ? serverName : "127.0.0.1:" + port);
            stream.writeAndFlush(request).addListener(QuicStreamChannel.SHUTDOWN_OUTPUT).sync();
            return new Exchange(commonName, body.get(30, TimeUnit.SECONDS));
        } finally {
            connection.close().awaitUninterruptibly(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void aMappedNameGetsItsCertificate() throws Exception {
        startServer();

        assertEquals(new Exchange("a.example.test", "a.example.test"), exchange("a.example.test"));
        assertEquals(
                new Exchange("wild.b.example.test", "v1.b.example.test"),
                exchange("V1.B.example.test"));
    }

    @Test
    void anUnknownNameOrNoNameGetsTheDefaultCertificate() throws Exception {
        startServer();

        assertEquals(
                new Exchange("default.test", "other.example.test"), exchange("other.example.test"));
        assertEquals(new Exchange("default.test", "-"), exchange(null));
    }

    @Test
    void anUnknownNameIsRefusedWhenAsked() throws Exception {
        startServer("rejectUnknownServerNames", "true");

        // Refused by the handshake, well before the client gives up waiting for the connection.
        long start = System.nanoTime();
        ExecutionException refused =
                assertThrows(ExecutionException.class, () -> exchange("other.example.test"));
        assertTrue(
                refused.getCause() instanceof QuicClosedChannelException
                        || refused.getCause() instanceof SSLException,
                () -> "Unexpected failure: " + refused.getCause());
        assertTrue(
                System.nanoTime() - start < TimeUnit.SECONDS.toNanos(20),
                "The refusal should not wait for a timeout");
        assertEquals(new Exchange("a.example.test", "a.example.test"), exchange("a.example.test"));
        assertEquals(new Exchange("default.test", "-"), exchange(null));
    }

    @Test
    void aServerNameCantChangeTheClientAuthenticationOverHttp3() throws Exception {
        DefaultSslContextFactory needsClientCertificate =
                NettyServerSniTestCase.factory(keyStores, "a.example.test");
        needsClientCertificate.setNeedClientAuthentication(true);

        IllegalArgumentException refused =
                assertThrows(
                        IllegalArgumentException.class, () -> startServer(needsClientCertificate));
        assertTrue(refused.getMessage().contains("a.example.test"), refused::getMessage);
        server = null;
    }
}
