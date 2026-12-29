/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.engine.netty;

import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.quic.Quic;
import java.io.InputStream;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.restlet.Client;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.Server;
import org.restlet.data.ChallengeResponse;
import org.restlet.data.ChallengeScheme;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import org.restlet.engine.Engine;
import org.restlet.engine.connector.AddressFilters;
import org.restlet.engine.connector.HttpClientHelper;
import org.restlet.engine.connector.HttpsServerHelper;
import org.restlet.engine.header.HeaderConstants;
import org.restlet.engine.security.HttpBasicHelper;
import org.restlet.representation.StringRepresentation;

/**
 * Tests the experimental HTTP/3 client through a CONNECT-UDP proxy (RFC 9298, #1572), and its
 * fallback to HTTP/1.1 in a TCP tunnel. Skipped when the native QUIC library of Netty is not
 * available on the build platform.
 */
class Http3ConnectUdpTestCase {

    private static final String PASSWORD = "testtest";

    /** "user:pass" in Basic. */
    private static final String CREDENTIALS = "Basic dXNlcjpwYXNz";

    @TempDir Path tempDir;

    private Path keystore;

    private Server server;

    private Client client;

    /** The address filter of the client, or null. */
    private Predicate<InetSocketAddress> addressFilter;

    private ConnectUdpProxy proxy;

    /** The protocol versions seen by the origin server. */
    private final Set<String> versions = ConcurrentHashMap.newKeySet();

    /** The "Proxy-Authorization" headers seen by the origin server. */
    private final List<String> originProxyAuthorizations = new ArrayList<>();

    @BeforeAll
    static void requireQuic() {
        assumeTrue(Quic.isAvailable(), "The native QUIC library is not available");
    }

    @BeforeEach
    void setUp() throws Exception {
        Engine.clearThreadLocalVariables();
        Engine.register(false);
        Engine.getInstance().getRegisteredAuthenticators().add(new HttpBasicHelper());
        Engine.getInstance().getRegisteredServers().add(new HttpsServerHelper(null));
        Engine.getInstance().getRegisteredClients().add(new HttpClientHelper(null));

        keystore = tempDir.resolve("dummy.p12");
        try (InputStream in =
                Http3ConnectUdpTestCase.class.getResourceAsStream(
                        "/org/restlet/engine/connector/dummy.p12")) {
            Files.copy(in, keystore, REPLACE_EXISTING);
        }
        proxy = new ConnectUdpProxy();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (client != null) {
            client.stop();
        }
        if (server != null) {
            server.stop();
        }
        proxy.close();
        Engine.clearThreadLocalVariables();
    }

    private final Restlet echo =
            new Restlet() {
                @Override
                public void handle(Request request, Response response) {
                    versions.add(
                            String.valueOf(
                                    request.getAttributes()
                                            .get(HeaderConstants.ATTRIBUTE_VERSION)));
                    String authorization =
                            request.getHeaders()
                                    .getFirstValue(
                                            HeaderConstants.HEADER_PROXY_AUTHORIZATION, true);
                    synchronized (originProxyAuthorizations) {
                        originProxyAuthorizations.add((authorization == null) ? "" : authorization);
                    }
                    String body =
                            request.isEntityAvailable() ? " " + request.getEntityAsText() : "";
                    response.setEntity(
                            request.getMethod() + " " + request.getResourceRef().getPath() + body,
                            MediaType.TEXT_PLAIN);
                }
            };

    private void startServer() throws Exception {
        Context context = new Context();
        context.getParameters().add("http.transport.protocols", "HTTP1_1,HTTP3");
        context.getParameters().add("keystorePath", keystore.toString());
        context.getParameters().add("keystorePassword", PASSWORD);
        context.getParameters().add("keyStoreType", "PKCS12");
        context.getParameters().add("keyPassword", PASSWORD);
        // The UDP port having the number of the ephemeral TCP port may be taken: try again.
        for (int attempt = 1; ; attempt++) {
            server = new Server(context, Protocol.HTTPS, 0, echo);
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

    private void start(String... parameters) throws Exception {
        proxy.start(keystore, PASSWORD);
        startServer();
        Context context = new Context();
        context.getParameters().add("httpClientTransportMode", "HTTP3");
        context.getParameters().add("truststorePath", keystore.toString());
        context.getParameters().add("truststorePassword", PASSWORD);
        context.getParameters().add("trustStoreType", "PKCS12");
        context.getParameters().add("connectTimeout", "5000");
        context.getParameters().add("idleTimeout", "30000");
        context.getParameters().add("proxyHost", "localhost");
        context.getParameters().add("proxyPort", Integer.toString(proxy.port()));
        // The origin server is on the loopback interface, by default reached without proxy.
        context.getParameters().add("nonProxyHosts", "");
        for (int i = 0; i < parameters.length; i += 2) {
            context.getParameters().add(parameters[i], parameters[i + 1]);
        }
        if (addressFilter != null) {
            context.getAttributes().put(AddressFilters.ATTRIBUTE, addressFilter);
        }
        client = new Client(context, Protocol.HTTPS);
        client.start();
    }

    private String uri(String path) {
        return "https://localhost:" + server.getActualPort() + path;
    }

    private Response get(String path) {
        return client.handle(new Request(Method.GET, uri(path)));
    }

    /** Waits for the relays of the proxy to close, once the tunnels are closed. */
    private void awaitNoRelay() throws InterruptedException {
        // Well under the idle timeouts (30 s): the client closes the proxy connections on stop.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!proxy.relays.isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertTrue(proxy.relays.isEmpty(), "The tunnel should be closed");
    }

    @Test
    void exchangesOverHttp3ThroughTheProxy() throws Exception {
        try (LeakWatch leaks = new LeakWatch()) {
            start("proxyConnectUdp", "true");

            Response get = get("/a");
            assertEquals(Status.SUCCESS_OK, get.getStatus());
            assertEquals("GET /a", get.getEntityAsText());
            assertEquals("3.0", get.getProtocol().getVersion());

            // Larger than a QUIC packet, and than the flow control window of a stream.
            String large = "x".repeat(2 * 1024 * 1024);
            Response put =
                    client.handle(
                            new Request(Method.PUT, uri("/b"), new StringRepresentation(large)));
            assertEquals(Status.SUCCESS_OK, put.getStatus());
            assertEquals("PUT /b " + large, put.getEntityAsText());

            assertEquals(Set.of("HTTP/3.0"), versions);
            assertEquals(1, proxy.requests.get(), "The tunnel should be reused");
            assertEquals(1, proxy.tunnels.get());
            assertEquals(
                    List.of("/.well-known/masque/udp/localhost/" + server.getActualPort() + "/"),
                    proxy.paths);
            assertEquals(List.of(""), proxy.authorizations);
            assertTrue(proxy.quicDatagramsIn.get() > 0, "Datagrams should reach the proxy");
            assertTrue(proxy.quicDatagramsOut.get() > 0, "Datagrams should come from the proxy");
            assertEquals(0, proxy.capsulesIn.get(), "The datagrams should fit in QUIC frames");
            assertEquals(0, proxy.tcpTunnels.get());

            client.stop();
            client = null;
            awaitNoRelay();
            leaks.assertNone();
        }
    }

    @Test
    void opensTheTunnelToTheCheckedAddressWithAnAddressFilter() throws Exception {
        addressFilter = a -> !a.isUnresolved() && a.getAddress().isLoopbackAddress();
        start("proxyConnectUdp", "true");
        // "localhost" answers a refused address after the first lookup (DNS rebinding).
        AtomicInteger lookups = new AtomicInteger();
        ((NettyClientHelper) client.getHelper())
                .setProxiedTargetResolver(
                        host ->
                                "localhost".equals(host)
                                        ? new InetAddress[] {
                                            InetAddress.getByAddress(
                                                    host,
                                                    (lookups.getAndIncrement() == 0)
                                                            ? new byte[] {127, 0, 0, 1}
                                                            : new byte[] {
                                                                (byte) 169, (byte) 254, 1, 1
                                                            })
                                        }
                                        : InetAddress.getAllByName(host));

        Response get = get("/a");

        // The QUIC handshake checked the certificate, issued to "localhost" only, by host name.
        assertEquals(Status.SUCCESS_OK, get.getStatus(), get.getStatus().toString());
        assertEquals("GET /a", get.getEntityAsText());
        assertEquals("3.0", get.getProtocol().getVersion());
        assertEquals(
                List.of("/.well-known/masque/udp/127.0.0.1/" + server.getActualPort() + "/"),
                proxy.paths);
        assertEquals(1, lookups.get());
    }

    @Test
    void usesCapsulesWhenTheQuicDatagramsAreTooSmall() throws Exception {
        try (LeakWatch leaks = new LeakWatch()) {
            proxy.smallUdpPayload = true;
            // Preceded by a capsule of an unknown type, too large to be buffered.
            proxy.largeUnknownCapsule = true;
            start("proxyConnectUdp", "true");

            Response get = get("/a");
            assertEquals(Status.SUCCESS_OK, get.getStatus());
            assertEquals("3.0", get.getProtocol().getVersion());
            String large = "y".repeat(256 * 1024);
            Response put =
                    client.handle(
                            new Request(Method.PUT, uri("/b"), new StringRepresentation(large)));
            assertEquals("PUT /b " + large, put.getEntityAsText());

            assertTrue(proxy.capsulesIn.get() > 0, "Capsules should reach the proxy");
            assertTrue(proxy.capsulesOut.get() > 0, "Capsules should come from the proxy");

            client.stop();
            client = null;
            awaitNoRelay();
            leaks.assertNone();
        }
    }

    @Test
    void sendsTheProxyCredentialsWithConnectUdp() throws Exception {
        proxy.requiredAuthorization = CREDENTIALS;
        start("proxyConnectUdp", "true");

        // Without credentials, the challenge of the proxy is returned, as for a TCP tunnel.
        Response refused = get("/a");
        assertEquals(Status.CLIENT_ERROR_PROXY_AUTHENTIFICATION_REQUIRED, refused.getStatus());
        assertEquals(1, refused.getProxyChallengeRequests().size());
        assertEquals(0, proxy.tcpTunnels.get());

        Request request = new Request(Method.GET, uri("/b"));
        request.setProxyChallengeResponse(
                new ChallengeResponse(ChallengeScheme.HTTP_BASIC, "user", "pass"));
        Response response = client.handle(request);
        assertEquals(Status.SUCCESS_OK, response.getStatus(), proxy.authorizations::toString);
        assertEquals("3.0", response.getProtocol().getVersion());
        assertEquals(List.of("", CREDENTIALS), proxy.authorizations);
        // The proxy credentials don't reach the origin server.
        assertEquals(List.of(""), originProxyAuthorizations);
    }

    @Test
    void fallsBackToTcpWhenTheProxyDoesntAdvertiseConnectUdp() throws Exception {
        proxy.advertiseConnectUdp = false;
        start("proxyConnectUdp", "true");

        assertFallback("/a");
        assertFallback("/b");
        assertEquals(0, proxy.requests.get());
    }

    @Test
    void fallsBackToTcpWhenTheProxyLacksQuicDatagrams() throws Exception {
        // HTTP Datagrams advertised without the QUIC DATAGRAM extension (RFC 9297, 2.1.1).
        proxy.quicDatagrams = false;
        start("proxyConnectUdp", "true");

        assertFallback("/a");
        assertFallback("/b");
        assertEquals(0, proxy.requests.get());
    }

    @Test
    void fallsBackToTcpWhenTheProxyRefusesConnectUdp() throws Exception {
        proxy.refusal = 403;
        start("proxyConnectUdp", "true");

        assertFallback("/a");
        assertFallback("/b");
        // The refusal for this origin is remembered.
        assertEquals(1, proxy.requests.get());
    }

    @Test
    void remembersARefusalPerProxyCredentials() throws Exception {
        proxy.refusal = 403;
        start("proxyConnectUdp", "true");

        assertFallback(withProxyCredentials("/a", "user"));
        assertFallback(withProxyCredentials("/b", "user"));
        assertEquals(1, proxy.requests.get());
        // Other proxy credentials may be allowed to tunnel.
        assertFallback(withProxyCredentials("/c", "other"));
        assertEquals(2, proxy.requests.get());
    }

    @Test
    void keepsTheOpenTunnelsAfterAProxyWideRefusal() throws Exception {
        start("proxyConnectUdp", "true", "connectTimeout", "4000");

        Response before = client.handle(withProxyCredentials("/a", "user"));
        assertEquals("3.0", before.getProtocol().getVersion());
        // Other proxy credentials need another tunnel, which the proxy no longer answers.
        proxy.silent = true;
        assertFallback(withProxyCredentials("/b", "other"));
        Response after = client.handle(withProxyCredentials("/c", "user"));
        assertEquals(Status.SUCCESS_OK, after.getStatus());
        assertEquals("3.0", after.getProtocol().getVersion());
        assertEquals(1, proxy.tunnels.get());
    }

    @Test
    void fallsBackToTcpWhenTheProxyDoesntAnswerConnectUdp() throws Exception {
        proxy.silent = true;
        // Long enough for the handshake and the SETTINGS of the proxy on a slow machine.
        start("proxyConnectUdp", "true", "connectTimeout", "4000");

        assertFallback("/a");
        assertFallback("/b");
        assertEquals(1, proxy.requests.get());
    }

    @Test
    void fallsBackToTcpWhenTheProxyIsNotReachableOverUdp() throws Exception {
        proxy.udp = false;
        start("proxyConnectUdp", "true", "connectTimeout", "1500");

        assertFallback("/a");
        long start = System.nanoTime();
        assertFallback("/b");
        assertTrue(
                System.nanoTime() - start < TimeUnit.MILLISECONDS.toNanos(1500),
                "The unreachable proxy should be remembered");
    }

    @Test
    void staysOnTcpThroughTheProxyByDefault() throws Exception {
        start();

        assertFallback("/a");
        assertEquals(0, proxy.requests.get());
    }

    private Request withProxyCredentials(String path, String user) {
        Request request = new Request(Method.GET, uri(path));
        request.setProxyChallengeResponse(
                new ChallengeResponse(ChallengeScheme.HTTP_BASIC, user, "pass"));
        return request;
    }

    private void assertFallback(String path) {
        assertFallback(new Request(Method.GET, uri(path)));
    }

    private void assertFallback(Request request) {
        String path = request.getResourceRef().getPath();
        Response response = client.handle(request);
        assertEquals(Status.SUCCESS_OK, response.getStatus());
        assertEquals("GET " + path, response.getEntityAsText());
        assertEquals("1.1", response.getProtocol().getVersion());
        assertTrue(proxy.tcpTunnels.get() > 0, "The TCP tunnel should be used");
    }

    // ------------------------------------------------------------------ framing

    @Test
    void expandsTheUriTemplate() {
        assertEquals(
                "/.well-known/masque/udp/example.com/443/",
                Http3ConnectUdp.expand(Http3ConnectUdp.DEFAULT_PATH, "example.com", 443));
        assertEquals(
                "/.well-known/masque/udp/2001%3Adb8%3A%3A1/8443/",
                Http3ConnectUdp.expand(Http3ConnectUdp.DEFAULT_PATH, "[2001:db8::1]", 8443));
        assertEquals(
                "/masque?h=caf%C3%A9.test&p=80",
                Http3ConnectUdp.expand("/masque?h={target_host}&p={target_port}", "café.test", 80));
        // The example of RFC 9298, section 2, and a query continuation.
        assertEquals(
                "/masque?target_host=192.0.2.6&target_port=443",
                Http3ConnectUdp.expand("/masque{?target_host,target_port}", "192.0.2.6", 443));
        assertEquals(
                "/m?v=1&target_host=h&target_port=1",
                Http3ConnectUdp.expand("/m?v=1{&target_host,target_port}", "h", 1));
    }

    @Test
    void refusesAnInvalidUriTemplate() {
        for (String template :
                List.of(
                        "/masque/{target_host}/",
                        "/masque/{target_port}/",
                        "/masque/{target_host}/{target_port}/{other}/",
                        "/masque/{+target_host}/{target_port}/",
                        "/masque/{target_host,target_port}/",
                        "/masque/{target_host/{target_port}/",
                        "/masque/target_host}/{target_host}/{target_port}/",
                        "/masque/{target_host}/{target_port}/{",
                        "https://proxy.example:4443/masque?h={target_host}&p={target_port}",
                        "masque/{target_host}/{target_port}/")) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> Http3ConnectUdp.expand(template, "h", 1),
                    template);
        }
    }

    @Test
    void anInvalidUriTemplateFailsTheStart() throws Exception {
        assertThrows(
                IllegalArgumentException.class,
                () -> start("proxyConnectUdp", "true", "proxyConnectUdpPath", "/masque/{h}/"));
        client = null;
    }

    @Test
    void fallsBackToTcpWhenTheAcceptanceIsMalformed() throws Exception {
        proxy.malformedAcceptance = true;
        start("proxyConnectUdp", "true");

        assertFallback("/a");
        assertFallback("/b");
        // A proxy that breaks the capsule protocol is not tried again.
        assertEquals(1, proxy.requests.get());
    }

    @Test
    void encodesVariableLengthIntegers() {
        long[] values = {0, 63, 64, 16_383, 16_384, 1_073_741_823, 1_073_741_824, (1L << 62) - 1};
        int[] sizes = {1, 1, 2, 2, 4, 4, 8, 8};
        for (int i = 0; i < values.length; i++) {
            ByteBuf buffer = Unpooled.buffer();
            try {
                Http3ConnectUdp.writeVarInt(buffer, values[i]);
                assertEquals(sizes[i], buffer.readableBytes());
                assertEquals(sizes[i], Http3ConnectUdp.varIntSize(values[i]));
                assertEquals(values[i], Http3ConnectUdp.readVarInt(buffer));
            } finally {
                buffer.release();
            }
        }
        assertThrows(IllegalArgumentException.class, () -> Http3ConnectUdp.varIntSize(1L << 62));

        ByteBuf truncated = Unpooled.wrappedBuffer(new byte[] {(byte) 0x80, 1});
        assertEquals(-1, Http3ConnectUdp.readVarInt(truncated));
        assertEquals(0, truncated.readerIndex());
    }

    @Test
    void readsTheDatagramCapsulesAcrossFrames() {
        ByteBuf stream = Unpooled.buffer();
        ByteBuf first = Unpooled.copiedBuffer("first", StandardCharsets.US_ASCII);
        ByteBuf second = Unpooled.copiedBuffer("second", StandardCharsets.US_ASCII);
        ByteBuf third = Unpooled.copiedBuffer("third", StandardCharsets.US_ASCII);
        Http3ConnectUdp.writeDatagramCapsule(stream, first);
        // An unknown capsule, skipped.
        Http3ConnectUdp.writeVarInt(stream, 0x2A);
        Http3ConnectUdp.writeVarInt(stream, 3);
        stream.writeBytes(new byte[3]);
        // A datagram of another context, skipped.
        Http3ConnectUdp.writeVarInt(stream, Http3ConnectUdp.DATAGRAM_CAPSULE);
        Http3ConnectUdp.writeVarInt(stream, 2);
        Http3ConnectUdp.writeVarInt(stream, 2);
        stream.writeByte(9);
        Http3ConnectUdp.writeDatagramCapsule(stream, second);
        // Datagram and unknown capsules too large to be buffered, skipped.
        Http3ConnectUdp.writeVarInt(stream, Http3ConnectUdp.DATAGRAM_CAPSULE);
        Http3ConnectUdp.writeVarInt(stream, Http3ConnectUdp.MAX_CAPSULE + 1L);
        stream.writeZero(Http3ConnectUdp.MAX_CAPSULE + 1);
        Http3ConnectUdp.writeVarInt(stream, 0x2A);
        Http3ConnectUdp.writeVarInt(stream, 2L * Http3ConnectUdp.MAX_CAPSULE);
        stream.writeZero(2 * Http3ConnectUdp.MAX_CAPSULE);
        Http3ConnectUdp.writeDatagramCapsule(stream, third);
        first.release();
        second.release();
        third.release();

        List<String> payloads = new ArrayList<>();
        Http3ConnectUdp.CapsuleSink sink =
                payload -> {
                    payloads.add(payload.toString(StandardCharsets.US_ASCII));
                    payload.release();
                };
        Http3ConnectUdp.CapsuleReader reader = new Http3ConnectUdp.CapsuleReader();
        ByteBuf pending = Unpooled.buffer();
        try {
            // Fed in small pieces, as if each came in its own DATA frame.
            int largest = 0;
            while (stream.isReadable()) {
                pending.writeBytes(stream, Math.min(7, stream.readableBytes()));
                reader.read(pending, sink);
                pending.discardReadBytes();
                largest = Math.max(largest, pending.readableBytes());
            }
            assertEquals(List.of("first", "second", "third"), payloads);
            assertEquals(0, pending.readableBytes());
            assertTrue(largest < 16, "The skipped capsules should not be buffered");
        } finally {
            stream.release();
            pending.release();
        }
    }
}
