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

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.restlet.Client;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.Server;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import org.restlet.engine.Engine;
import org.restlet.engine.connector.AddressFilters;
import org.restlet.engine.connector.HttpClientHelper;
import org.restlet.engine.connector.HttpServerHelper;
import org.restlet.engine.connector.HttpsServerHelper;

/**
 * Tests that the connections of the Netty client through a proxy are pinned to the IP address of
 * the origin server that the address filter checked (DNS rebinding), with a resolver whose answer
 * changes after the first call.
 */
class NettyClientProxiedTargetPinningTestCase {

    /** The address that the origin server's name resolves to after the first call. */
    private static final String REBOUND = "169.254.169.254";

    /** Accepts the loopback addresses only, so refuses the rebound address. */
    private static final Predicate<InetSocketAddress> LOOPBACK_ONLY =
            a -> !a.isUnresolved() && a.getAddress().isLoopbackAddress();

    @TempDir Path tempDir;

    private final RebindingResolver resolver = new RebindingResolver();

    private Server server;

    private Client client;

    private FakeProxy proxy;

    /** The "Host" headers seen by the origin server. */
    private final List<String> originHosts = new CopyOnWriteArrayList<>();

    private final Restlet hello =
            new Restlet() {
                @Override
                public void handle(Request request, Response response) {
                    originHosts.add(
                            request.getHostRef().getHostDomain()
                                    + ":"
                                    + request.getHostRef().getHostPort());
                    response.setEntity("hello", MediaType.TEXT_PLAIN);
                }
            };

    @BeforeEach
    void setUp() {
        Engine.clearThreadLocalVariables();
        Engine.register(false);
        Engine.getInstance().getRegisteredServers().add(new HttpServerHelper(null));
        Engine.getInstance().getRegisteredServers().add(new HttpsServerHelper(null));
        Engine.getInstance().getRegisteredClients().add(new HttpClientHelper(null));
    }

    @AfterEach
    void tearDown() throws Exception {
        if (client != null) {
            client.stop();
        }
        if (server != null) {
            server.stop();
        }
        if (proxy != null) {
            proxy.close();
        }
        Engine.clearThreadLocalVariables();
    }

    @Test
    void connectTunnel_isOpenedToTheCheckedAddress() throws Exception {
        startHttpsServer();
        proxy = new FakeProxy(Mode.HTTP);
        startClient(Protocol.HTTPS, httpProxy());

        Response response = client.handle(new Request(Method.GET, httpsUri("/a")));

        // The certificate, issued to "localhost" only, was checked against the host name.
        assertEquals(Status.SUCCESS_OK, response.getStatus(), response.getStatus().toString());
        assertEquals("hello", response.getEntityAsText());
        assertEquals(
                List.of("CONNECT 127.0.0.1:" + server.getActualPort() + " HTTP/1.1"),
                proxy.requestLines);
        assertEquals(List.of("localhost:" + server.getActualPort()), originHosts);
        assertEquals(1, resolver.nameLookups.get(), "The name was resolved once, by the client");
    }

    @Test
    void connectTunnel_withoutPinning_letsTheProxyResolveTheName() throws Exception {
        startHttpsServer();
        proxy = new FakeProxy(Mode.HTTP);
        Context context = httpProxy();
        context.getParameters().add("proxiedTargetPinning", "none");
        startClient(Protocol.HTTPS, context);

        Response response = client.handle(new Request(Method.GET, httpsUri("/a")));

        // The proxy resolved the name again and got the rebound address.
        assertTrue(response.getStatus().isError(), response.getStatus().toString());
        assertEquals(
                List.of("CONNECT localhost:" + server.getActualPort() + " HTTP/1.1"),
                proxy.requestLines);
        assertEquals(List.of(REBOUND), proxy.refusedAddresses);
        assertTrue(originHosts.isEmpty());
    }

    @Test
    void socksProxy_isGivenTheCheckedIpv4Address() throws Exception {
        startHttpServer();
        proxy = new FakeProxy(Mode.SOCKS5);
        Context context = filtered();
        context.getParameters().add("socksProxyHost", "127.0.0.1");
        context.getParameters().add("socksProxyPort", Integer.toString(proxy.port()));
        startClient(Protocol.HTTP, context);

        Response response = client.handle(new Request(Method.GET, httpUri("/a")));

        assertEquals(Status.SUCCESS_OK, response.getStatus(), response.getStatus().toString());
        // IPv4 address type (0x01) instead of a domain name (0x03).
        assertEquals(List.of("1 127.0.0.1:" + server.getActualPort()), proxy.requestLines);
        assertEquals(List.of("localhost:" + server.getActualPort()), originHosts);
        assertEquals(1, resolver.nameLookups.get());
    }

    @Test
    void socksProxy_withoutPinning_isGivenTheName() throws Exception {
        startHttpServer();
        proxy = new FakeProxy(Mode.SOCKS5);
        Context context = filtered();
        context.getParameters().add("socksProxyHost", "127.0.0.1");
        context.getParameters().add("socksProxyPort", Integer.toString(proxy.port()));
        context.getParameters().add("proxiedTargetPinning", "none");
        startClient(Protocol.HTTP, context);

        Response response = client.handle(new Request(Method.GET, httpUri("/a")));

        assertTrue(response.getStatus().isError(), response.getStatus().toString());
        assertEquals(List.of("3 localhost:" + server.getActualPort()), proxy.requestLines);
        assertEquals(List.of(REBOUND), proxy.refusedAddresses);
    }

    @Test
    void forwardProxy_keepsTheNameByDefault() throws Exception {
        proxy = new FakeProxy(Mode.HTTP);
        startClient(Protocol.HTTP, httpProxy());

        Response response = client.handle(new Request(Method.GET, "http://localhost:8080/a?b"));

        assertEquals(Status.SUCCESS_OK, response.getStatus(), response.getStatus().toString());
        assertEquals(List.of("GET http://localhost:8080/a?b HTTP/1.1"), proxy.requestLines);
        assertEquals(List.of("localhost:8080"), proxy.hosts);
    }

    @Test
    void forwardProxy_pinnedWithAll_sendsTheCheckedAddressAndKeepsTheHostHeader() throws Exception {
        proxy = new FakeProxy(Mode.HTTP);
        Context context = httpProxy();
        context.getParameters().add("proxiedTargetPinning", "all");
        startClient(Protocol.HTTP, context);

        Response first = client.handle(new Request(Method.GET, "http://localhost:8080/a?b"));
        assertEquals(Status.SUCCESS_OK, first.getStatus(), first.getStatus().toString());
        first.getEntity().exhaust();
        // Sent on the pooled connection, after the name answers another address.
        Response second = client.handle(new Request(Method.GET, "http://localhost:8080/c"));
        assertEquals(Status.SUCCESS_OK, second.getStatus(), second.getStatus().toString());

        assertEquals(
                List.of(
                        "GET http://127.0.0.1:8080/a?b HTTP/1.1",
                        "GET http://127.0.0.1:8080/c HTTP/1.1"),
                proxy.requestLines);
        assertEquals(List.of("localhost:8080", "localhost:8080"), proxy.hosts);
        assertEquals(1, proxy.connections.get(), "The connection was reused");
        assertEquals(1, resolver.nameLookups.get());
    }

    @Test
    void proxiedTargetPinning_unknownValue_failsTheStart() {
        Context context = filtered();
        context.getParameters().add("proxiedTargetPinning", "sometimes");
        Client helped = new Client(context, Protocol.HTTP);
        HttpClientHelper helper = new HttpClientHelper(helped);
        assertThrows(IllegalArgumentException.class, helper::start);
    }

    @Test
    void pinTarget_replacesTheHostOnly() throws Exception {
        InetAddress ipv4 = InetAddress.getByName("192.0.2.1");
        InetAddress ipv6 = InetAddress.getByName("2001:db8::1");
        assertEquals(
                "http://192.0.2.1:8080/a?b=c",
                NettyClientHelper.pinTarget("http://example.org:8080/a?b=c", ipv4));
        assertEquals("http://192.0.2.1/", NettyClientHelper.pinTarget("http://example.org/", ipv4));
        assertEquals(
                "http://192.0.2.1?q", NettyClientHelper.pinTarget("http://example.org?q", ipv4));
        assertEquals(
                "http://[2001:db8::1]:81/a",
                NettyClientHelper.pinTarget("http://[::1]:81/a", ipv6));
        assertEquals(
                "http://user@[2001:db8::1]/a",
                NettyClientHelper.pinTarget("http://user@example.org/a", ipv6));
        assertEquals("/a", NettyClientHelper.pinTarget("/a", ipv4));
    }

    @Test
    void withoutHostName_isFormattedAsALiteral() throws Exception {
        InetAddress named = InetAddress.getByAddress("example.org", new byte[] {127, 0, 0, 1});
        // A proxy handler would send the host name of such an address.
        assertEquals("example.org", new InetSocketAddress(named, 80).getHostString());
        InetAddress literal = NettyClientHelper.withoutHostName(named);
        assertEquals("127.0.0.1", new InetSocketAddress(literal, 80).getHostString());
        assertEquals(named, literal);
    }

    private Context filtered() {
        Context context = new Context();
        context.getAttributes().put(AddressFilters.ATTRIBUTE, LOOPBACK_ONLY);
        context.getParameters().add("nonProxyHosts", "");
        context.getParameters().add("connectTimeout", "5000");
        return context;
    }

    private Context httpProxy() {
        Context context = filtered();
        context.getParameters().add("proxyHost", "127.0.0.1");
        context.getParameters().add("proxyPort", Integer.toString(proxy.port()));
        return context;
    }

    private void startClient(Protocol protocol, Context context) throws Exception {
        Path keystore = keystore();
        context.getParameters().add("truststorePath", keystore.toString());
        context.getParameters().add("truststorePassword", "testtest");
        context.getParameters().add("trustStoreType", "PKCS12");
        client = new Client(context, protocol);
        client.start();
        ((NettyClientHelper) client.getHelper()).setProxiedTargetResolver(resolver);
    }

    private void startHttpServer() throws Exception {
        server = new Server(new Context(), Protocol.HTTP, 0, hello);
        server.start();
    }

    private void startHttpsServer() throws Exception {
        Path keystore = keystore();
        Context context = new Context();
        context.getParameters().add("keystorePath", keystore.toString());
        context.getParameters().add("keystorePassword", "testtest");
        context.getParameters().add("keyStoreType", "PKCS12");
        context.getParameters().add("keyPassword", "testtest");
        server = new Server(context, Protocol.HTTPS, 0, hello);
        server.start();
    }

    private String httpUri(String path) {
        return "http://localhost:" + server.getActualPort() + path;
    }

    private String httpsUri(String path) {
        return "https://localhost:" + server.getActualPort() + path;
    }

    private Path keystore() throws IOException {
        Path keystore = tempDir.resolve("dummy.p12");
        if (!Files.exists(keystore)) {
            try (InputStream in =
                    NettyClientProxiedTargetPinningTestCase.class.getResourceAsStream(
                            "/org/restlet/engine/connector/dummy.p12")) {
                Files.copy(in, keystore, REPLACE_EXISTING);
            }
        }
        return keystore;
    }

    /**
     * Resolves "localhost" to 127.0.0.1 the first time, then to {@value #REBOUND} (DNS rebinding).
     * The IP literals resolve to themselves.
     */
    private static final class RebindingResolver implements NettyClientHelper.HostResolver {

        final AtomicInteger nameLookups = new AtomicInteger();

        @Override
        public InetAddress[] resolveAll(String host) throws UnknownHostException {
            if (!"localhost".equals(host)) {
                return InetAddress.getAllByName(host);
            }
            String answer = (nameLookups.getAndIncrement() == 0) ? "127.0.0.1" : REBOUND;
            return new InetAddress[] {InetAddress.getByAddress(host, literal(answer))};
        }

        private static byte[] literal(String address) throws UnknownHostException {
            return InetAddress.getByName(address).getAddress();
        }
    }

    /** The protocol of a fake proxy. */
    private enum Mode {
        /** CONNECT tunnels and forward requests (answered by the proxy itself). */
        HTTP,

        /** SOCKS5 CONNECT, without authentication. */
        SOCKS5
    }

    /**
     * A fake proxy resolving the names it is given with the rebinding resolver, and refusing to
     * connect to the rebound address, as a proxy with egress rules would not: it records the
     * address it would have reached.
     */
    private final class FakeProxy implements AutoCloseable {

        /** The request lines, or "type host:port" of the SOCKS5 requests. */
        final List<String> requestLines = new CopyOnWriteArrayList<>();

        /** The "Host" headers of the forward requests. */
        final List<String> hosts = new CopyOnWriteArrayList<>();

        /** The non-loopback addresses that a name resolved to, not connected to. */
        final List<String> refusedAddresses = new CopyOnWriteArrayList<>();

        final AtomicInteger connections = new AtomicInteger();

        private final Mode mode;

        private final ServerSocket serverSocket;

        private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

        FakeProxy(Mode mode) throws IOException {
            this.mode = mode;
            this.serverSocket = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
            executor.execute(this::acceptLoop);
        }

        int port() {
            return serverSocket.getLocalPort();
        }

        private void acceptLoop() {
            try {
                while (!serverSocket.isClosed()) {
                    Socket socket = serverSocket.accept();
                    connections.incrementAndGet();
                    executor.execute(() -> handle(socket));
                }
            } catch (IOException _) {
                // Closed.
            }
        }

        private void handle(Socket socket) {
            try (socket) {
                if (mode == Mode.SOCKS5) {
                    handleSocks(socket);
                } else {
                    handleHttp(socket);
                }
            } catch (IOException _) {
                // Connection closed.
            }
        }

        /** Resolves a target as a proxy would, or returns null if it resolves to a refused one. */
        private InetAddress resolve(String host) throws UnknownHostException {
            InetAddress address = resolver.resolveAll(host)[0];
            if (!address.isLoopbackAddress()) {
                refusedAddresses.add(address.getHostAddress());
                return null;
            }
            return address;
        }

        private void handleHttp(Socket socket) throws IOException {
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            String head;
            while (!(head = readHead(in)).isEmpty()) {
                String requestLine = head.substring(0, head.indexOf("\r\n"));
                requestLines.add(requestLine);
                String[] parts = requestLine.split(" ");
                if (!"CONNECT".equals(parts[0])) {
                    hosts.add(headerValue(head, "Host"));
                    out.write(
                            ("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\n"
                                            + "Content-Length: 7\r\n\r\nproxied")
                                    .getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    continue;
                }

                int colon = parts[1].lastIndexOf(':');
                String host = parts[1].substring(0, colon);
                int port = Integer.parseInt(parts[1].substring(colon + 1));
                InetAddress address = resolve(host);
                if (address == null) {
                    out.write(
                            "HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n"
                                    .getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    return;
                }
                try (Socket origin = new Socket(address, port)) {
                    out.write(
                            "HTTP/1.1 200 Connection established\r\n\r\n"
                                    .getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    relay(in, out, origin);
                }
                return;
            }
        }

        private void handleSocks(Socket socket) throws IOException {
            DataInputStream in = new DataInputStream(socket.getInputStream());
            OutputStream out = socket.getOutputStream();
            // Greeting: version, methods.
            in.readUnsignedByte();
            in.readFully(new byte[in.readUnsignedByte()]);
            out.write(new byte[] {5, 0});
            out.flush();

            // Request: version, command, reserved, address type, address, port.
            in.readUnsignedByte();
            in.readUnsignedByte();
            in.readUnsignedByte();
            int type = in.readUnsignedByte();
            String host;
            if (type == 1) {
                byte[] bytes = new byte[4];
                in.readFully(bytes);
                host = InetAddress.getByAddress(bytes).getHostAddress();
            } else if (type == 4) {
                byte[] bytes = new byte[16];
                in.readFully(bytes);
                host = InetAddress.getByAddress(bytes).getHostAddress();
            } else {
                byte[] bytes = new byte[in.readUnsignedByte()];
                in.readFully(bytes);
                host = new String(bytes, StandardCharsets.US_ASCII);
            }
            int port = in.readUnsignedShort();
            requestLines.add(type + " " + host + ":" + port);

            InetAddress address = resolve(host);
            if (address == null) {
                // Connection not allowed by ruleset.
                out.write(new byte[] {5, 2, 0, 1, 0, 0, 0, 0, 0, 0});
                out.flush();
                return;
            }
            try (Socket origin = new Socket(address, port)) {
                out.write(new byte[] {5, 0, 0, 1, 0, 0, 0, 0, 0, 0});
                out.flush();
                relay(in, out, origin);
            }
        }

        /** Relays bytes both ways until one side closes. */
        private void relay(InputStream clientIn, OutputStream clientOut, Socket origin)
                throws IOException {
            Thread upstream =
                    Thread.ofVirtual()
                            .start(
                                    () -> {
                                        try {
                                            clientIn.transferTo(origin.getOutputStream());
                                        } catch (IOException _) {
                                            // Closed.
                                        } finally {
                                            try {
                                                origin.shutdownOutput();
                                            } catch (IOException _) {
                                                // Ignored.
                                            }
                                        }
                                    });
            try {
                origin.getInputStream().transferTo(clientOut);
            } finally {
                try {
                    upstream.join(5000);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        @Override
        public void close() throws IOException {
            serverSocket.close();
            executor.shutdownNow();
        }
    }

    /** Returns the value of a header in a request head, ignoring case, or null. */
    private static String headerValue(String head, String name) {
        for (String line : head.split("\r\n")) {
            int colon = line.indexOf(':');
            if ((colon > 0) && line.substring(0, colon).trim().equalsIgnoreCase(name)) {
                return line.substring(colon + 1).trim();
            }
        }
        return null;
    }

    /** Reads a request head, up to and including the empty line, or "" at the end of stream. */
    private static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int matched = 0;
        int c;
        while (matched < 4 && (c = in.read()) != -1) {
            head.write(c);
            matched =
                    (c == '\r' && (matched == 0 || matched == 2))
                                    || (c == '\n' && (matched == 1 || matched == 3))
                            ? matched + 1
                            : (c == '\r' ? 1 : 0);
        }
        return (matched < 4) ? "" : head.toString(StandardCharsets.ISO_8859_1);
    }
}
