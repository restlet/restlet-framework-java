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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.sun.net.httpserver.HttpServer;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.quic.Quic;
import io.netty.resolver.AbstractAddressResolver;
import io.netty.resolver.AddressResolver;
import io.netty.resolver.AddressResolverGroup;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.Promise;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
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
import org.restlet.engine.connector.AddressFilters;
import org.restlet.engine.connector.AddressRefusedException;
import org.restlet.engine.connector.HttpClientHelper;

/**
 * Tests the address filter of the Netty client: on direct connections, redirects, proxies, routes
 * and HTTP/3.
 */
class NettyClientAddressFilterTestCase {

    /** A server counting its connections, standing for a proxy that must not be reached. */
    private ServerSocket proxy;

    private final AtomicInteger proxyConnections = new AtomicInteger();

    private HttpServer peer;

    /** The request targets the peer received. */
    private final List<String> targets = new CopyOnWriteArrayList<>();

    private Client client;

    @BeforeEach
    void start() throws Exception {
        Engine.clearThreadLocalVariables();
        Engine.register(false);
        Engine.getInstance().getRegisteredClients().add(new HttpClientHelper(null));
        peer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        peer.createContext(
                "/",
                exchange -> {
                    targets.add(exchange.getRequestURI().toString());
                    String location = exchange.getRequestURI().getQuery();
                    if (location != null && location.startsWith("to=")) {
                        exchange.getResponseHeaders().add("Location", location.substring(3));
                        exchange.sendResponseHeaders(302, -1);
                        exchange.close();
                        return;
                    }
                    byte[] body = "ok".getBytes(StandardCharsets.US_ASCII);
                    exchange.sendResponseHeaders(200, body.length);
                    try (OutputStream out = exchange.getResponseBody()) {
                        out.write(body);
                    }
                });
        peer.start();

        proxy = new ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"));
        Thread.startVirtualThread(
                () -> {
                    while (!proxy.isClosed()) {
                        try {
                            Socket accepted = proxy.accept();
                            proxyConnections.incrementAndGet();
                            accepted.close();
                        } catch (Exception _) {
                            // Closed.
                        }
                    }
                });
    }

    @AfterEach
    void stop() throws Exception {
        if (client != null) {
            client.stop();
        }
        peer.stop(0);
        proxy.close();
        Engine.clearThreadLocalVariables();
    }

    private int peerPort() {
        return peer.getAddress().getPort();
    }

    private void startClient(Context context) throws Exception {
        client = new Client(context, Protocol.HTTP);
        client.start();
    }

    private static Context globallyReachable() {
        Context context = new Context();
        context.getParameters().add("addressFilter", "globallyReachable");
        return context;
    }

    /** Checks that a call failed promptly with a refusal of the address filter. */
    private static AddressRefusedException assertRefused(Response response, long startNanos) {
        Status status = response.getStatus();
        assertEquals(
                Status.CONNECTOR_ERROR_CONNECTION.getCode(), status.getCode(), status.toString());
        assertInstanceOf(AddressRefusedException.class, status.getThrowable());
        assertTrue(status.getDescription().contains("refused by the address filter"));
        assertTrue(
                System.nanoTime() - startNanos < TimeUnit.SECONDS.toNanos(10),
                "The refusal is prompt");
        return (AddressRefusedException) status.getThrowable();
    }

    @Test
    void globallyReachable_refusesALoopbackAddress() throws Exception {
        startClient(globallyReachable());
        long start = System.nanoTime();

        Response response =
                client.handle(new Request(Method.GET, "http://127.0.0.1:" + peerPort() + "/a"));

        AddressRefusedException refused = assertRefused(response, start);
        assertEquals(peerPort(), refused.getAddress().getPort());
        assertTrue(targets.isEmpty(), "The peer was not connected to");
    }

    @Test
    void globallyReachable_refusesAHostNameResolvingToLoopback() throws Exception {
        startClient(globallyReachable());
        long start = System.nanoTime();

        Response response =
                client.handle(new Request(Method.GET, "http://localhost:" + peerPort() + "/a"));

        assertRefused(response, start);
        assertTrue(targets.isEmpty());
    }

    @Test
    void helper_exposesItsFilter() throws Exception {
        Client helped = new Client(globallyReachable(), Protocol.HTTP);
        HttpClientHelper helper = new HttpClientHelper(helped);
        helper.start();
        try {
            assertSame(AddressFilters.GLOBALLY_REACHABLE, helper.getAddressFilter());
        } finally {
            helper.stop();
        }
    }

    @Test
    void filterAttribute_isAppliedOnEachRedirect() throws Exception {
        HttpServer other = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger otherRequests = new AtomicInteger();
        other.createContext(
                "/",
                exchange -> {
                    otherRequests.incrementAndGet();
                    exchange.sendResponseHeaders(204, -1);
                    exchange.close();
                });
        other.start();
        try {
            int allowed = peerPort();
            Context context = new Context();
            context.getParameters().add("addressFilter", "globallyReachable");
            // The attribute wins over the parameter.
            context.getAttributes()
                    .put(
                            AddressFilters.ATTRIBUTE,
                            (Predicate<InetSocketAddress>) a -> a.getPort() == allowed);
            startClient(context);

            Response direct =
                    client.handle(new Request(Method.GET, "http://127.0.0.1:" + allowed + "/a"));
            assertEquals(Status.SUCCESS_OK, direct.getStatus());
            assertEquals("ok", direct.getEntity().getText());

            long start = System.nanoTime();
            String elsewhere = "http://127.0.0.1:" + other.getAddress().getPort() + "/b";
            Response redirected =
                    client.handle(
                            new Request(
                                    Method.GET,
                                    "http://127.0.0.1:" + allowed + "/r?to=" + elsewhere));
            assertRefused(redirected, start);
            assertEquals(0, otherRequests.get(), "The redirect target was not connected to");
            assertEquals(List.of("/a", "/r?to=" + elsewhere), targets);
        } finally {
            other.stop(0);
        }
    }

    @Test
    void forwardProxy_refusesTheOriginServerBeforeReachingTheProxy() throws Exception {
        Context context = globallyReachable();
        context.getParameters().add("proxyHost", "127.0.0.1");
        context.getParameters().add("proxyPort", Integer.toString(proxy.getLocalPort()));
        context.getParameters().add("nonProxyHosts", "");
        startClient(context);
        long start = System.nanoTime();

        assertRefused(client.handle(new Request(Method.GET, "http://127.0.0.1:1/a")), start);
        assertRefused(client.handle(new Request(Method.GET, "https://localhost:1/a")), start);
        assertEquals(0, proxyConnections.get(), "The proxy was not connected to");
    }

    @Test
    void forwardProxy_isNotChecked() throws Exception {
        // The peer stands for the forward proxy, on a loopback address that the filter refuses.
        int refusedPort = proxy.getLocalPort();
        Context context = new Context();
        context.getAttributes()
                .put(
                        AddressFilters.ATTRIBUTE,
                        (Predicate<InetSocketAddress>) a -> a.getPort() != refusedPort);
        context.getParameters().add("proxyHost", "127.0.0.1");
        context.getParameters().add("proxyPort", Integer.toString(refusedPort));
        context.getParameters().add("nonProxyHosts", "");
        startClient(context);

        Response response =
                client.handle(new Request(Method.GET, "http://127.0.0.1:" + peerPort() + "/a"));

        // The origin passed and the proxy, not checked, was connected to (and closed at once).
        assertTrue(response.getStatus().isConnectorError(), String.valueOf(response.getStatus()));
        assertFalse(response.getStatus().getThrowable() instanceof AddressRefusedException);
        assertTrue(proxyConnections.get() >= 1);
    }

    @Test
    void forwardProxy_unresolvableOriginServer_isRefused() throws Exception {
        Context context = globallyReachable();
        context.getParameters().add("proxyHost", "127.0.0.1");
        context.getParameters().add("proxyPort", Integer.toString(proxy.getLocalPort()));
        startClient(context);

        Response response = client.handle(new Request(Method.GET, "http://unknown.invalid/a"));

        assertEquals(
                Status.CONNECTOR_ERROR_CONNECTION.getCode(),
                response.getStatus().getCode(),
                String.valueOf(response.getStatus()));
        assertInstanceOf(ConnectException.class, response.getStatus().getThrowable());
        assertEquals(0, proxyConnections.get());
    }

    @Test
    void socksProxy_refusesTheOriginServerBeforeReachingTheProxy() throws Exception {
        Context context = globallyReachable();
        context.getParameters().add("socksProxyHost", "127.0.0.1");
        context.getParameters().add("socksProxyPort", Integer.toString(proxy.getLocalPort()));
        context.getParameters().add("nonProxyHosts", "");
        startClient(context);
        long start = System.nanoTime();

        assertRefused(client.handle(new Request(Method.GET, "http://127.0.0.1:1/a")), start);
        assertEquals(0, proxyConnections.get());
    }

    @Test
    void route_resolvedAddressesAreChecked() throws Exception {
        AtomicInteger channels = new AtomicInteger();
        AddressResolverGroup<InetSocketAddress> resolver =
                new AddressResolverGroup<>() {
                    @Override
                    protected AddressResolver<InetSocketAddress> newResolver(
                            EventExecutor executor) {
                        return new AbstractAddressResolver<>(executor) {
                            @Override
                            protected boolean doIsResolved(InetSocketAddress address) {
                                return !address.isUnresolved();
                            }

                            @Override
                            protected void doResolve(
                                    InetSocketAddress address, Promise<InetSocketAddress> promise) {
                                promise.setSuccess(new InetSocketAddress("127.0.0.1", peerPort()));
                            }

                            @Override
                            protected void doResolveAll(
                                    InetSocketAddress address,
                                    Promise<List<InetSocketAddress>> promise) {
                                promise.setSuccess(
                                        List.of(new InetSocketAddress("127.0.0.1", peerPort())));
                            }
                        };
                    }
                };
        NettyClientTransport.Route route =
                new NettyClientTransport.Route(
                        () -> {
                            channels.incrementAndGet();
                            return new NioSocketChannel();
                        },
                        resolver);
        Context context = globallyReachable();
        context.getAttributes()
                .put(NettyClientTransport.ATTRIBUTE, (NettyClientTransport) (h, p) -> route);
        startClient(context);
        long start = System.nanoTime();

        assertRefused(client.handle(new Request(Method.GET, "http://overlay.invalid/a")), start);
        assertTrue(targets.isEmpty());
    }

    @Test
    void http3_refusesALoopbackAddress() throws Exception {
        assumeTrue(Quic.isAvailable(), "The native QUIC library is not available");
        Context context = globallyReachable();
        context.getParameters().add("httpClientTransportMode", "HTTP3");
        startClient(context);
        long start = System.nanoTime();

        assertRefused(client.handle(new Request(Method.GET, "https://127.0.0.1:1/a")), start);
    }

    @Test
    void http3ThroughConnectUdp_refusesTheOriginServerBeforeReachingTheProxy() throws Exception {
        assumeTrue(Quic.isAvailable(), "The native QUIC library is not available");
        Context context = globallyReachable();
        context.getParameters().add("httpClientTransportMode", "HTTP3");
        context.getParameters().add("proxyConnectUdp", "true");
        context.getParameters().add("proxyHost", "127.0.0.1");
        context.getParameters().add("proxyPort", Integer.toString(proxy.getLocalPort()));
        context.getParameters().add("nonProxyHosts", "");
        startClient(context);
        long start = System.nanoTime();

        assertRefused(client.handle(new Request(Method.GET, "https://127.0.0.1:1/a")), start);
        assertEquals(0, proxyConnections.get());
    }

    @Test
    void invalidConfiguration_failsTheStart() {
        Client bogus = new Client(new Context(), Protocol.HTTP);
        bogus.getContext().getParameters().add("addressFilter", "private");
        HttpClientHelper bogusHelper = new HttpClientHelper(bogus);
        assertThrows(IllegalArgumentException.class, bogusHelper::start);

        Client notAPredicate = new Client(new Context(), Protocol.HTTP);
        notAPredicate
                .getContext()
                .getAttributes()
                .put(AddressFilters.ATTRIBUTE, "globallyReachable");
        HttpClientHelper notAPredicateHelper = new HttpClientHelper(notAPredicate);
        assertThrows(IllegalArgumentException.class, notAPredicateHelper::start);
    }

    @Test
    void noFilter_byDefault() throws Exception {
        startClient(new Context());
        Response response =
                client.handle(new Request(Method.GET, "http://127.0.0.1:" + peerPort() + "/a"));
        assertEquals(Status.SUCCESS_OK, response.getStatus());
        assertNotNull(response.getEntity());
    }
}
