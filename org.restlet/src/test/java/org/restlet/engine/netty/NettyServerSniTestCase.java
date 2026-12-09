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

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.Server;
import org.restlet.data.MediaType;
import org.restlet.data.Protocol;
import org.restlet.engine.Engine;
import org.restlet.engine.connector.HttpsServerHelper;
import org.restlet.engine.header.HeaderConstants;
import org.restlet.engine.ssl.DefaultSslContextFactory;
import org.restlet.engine.ssl.SslContextFactory;
import org.restlet.engine.ssl.SslUtils;

/**
 * Checks that the Netty HTTPS server chooses its certificate by the server name that the client
 * requests (SNI), and passes that name to the application (#1816).
 */
class NettyServerSniTestCase {

    private static final String PASSWORD = "changeit";

    @TempDir static Path keyStores;

    private Server server;

    private final Logger logger = Logger.getLogger(getClass().getName());

    private final List<LogRecord> records = new CopyOnWriteArrayList<>();

    private final Handler capture =
            new Handler() {
                @Override
                public void publish(LogRecord logRecord) {
                    records.add(logRecord);
                }

                @Override
                public void flush() {
                    // Nothing is buffered.
                }

                @Override
                public void close() {
                    // Nothing to release.
                }
            };

    /** Creates a key store holding a self-signed certificate for a common name. */
    static Path keyStore(Path directory, String commonName) throws Exception {
        Path result = directory.resolve(commonName.replace('*', '_') + ".p12");
        if (result.toFile().exists()) {
            return result;
        }
        Process keytool =
                new ProcessBuilder(
                                Path.of(System.getProperty("java.home"), "bin", "keytool")
                                        .toString(),
                                "-genkeypair",
                                "-alias",
                                "restlet",
                                "-keyalg",
                                "EC",
                                "-groupname",
                                "secp256r1",
                                "-dname",
                                "CN=" + commonName,
                                "-validity",
                                "1",
                                "-storetype",
                                "PKCS12",
                                "-keystore",
                                result.toString(),
                                "-storepass",
                                PASSWORD)
                        .redirectErrorStream(true)
                        .start();
        keytool.getInputStream().readAllBytes();
        assertTrue(keytool.waitFor(30, TimeUnit.SECONDS) && keytool.exitValue() == 0);
        return result;
    }

    /** Creates an SSL context factory serving the certificate of a common name. */
    static DefaultSslContextFactory factory(Path directory, String commonName) throws Exception {
        DefaultSslContextFactory result = new DefaultSslContextFactory();
        result.setKeyStorePath(keyStore(directory, commonName).toString());
        result.setKeyStoreType("PKCS12");
        result.setKeyStorePassword(PASSWORD);
        result.setKeyStoreKeyPassword(PASSWORD);
        return result;
    }

    /** Answers with the server name that the client requested, or "-". */
    static final Restlet SERVER_NAME_ECHO =
            new Restlet() {
                @Override
                public void handle(Request request, Response response) {
                    Object name =
                            request.getAttributes()
                                    .get(HeaderConstants.ATTRIBUTE_HTTPS_SERVER_NAME);
                    response.setEntity(
                            (name != null) ? name.toString() : "-", MediaType.TEXT_PLAIN);
                }
            };

    @BeforeEach
    void registerConnector() {
        Engine.register(false);
        Engine.getInstance().getRegisteredServers().add(new HttpsServerHelper(null));
        logger.setLevel(Level.ALL);
        logger.addHandler(capture);
    }

    @AfterEach
    void stopServer() throws Exception {
        logger.removeHandler(capture);
        if (server != null) {
            server.stop();
        }
        Engine.clearThreadLocalVariables();
    }

    private void startServer(Map<String, ?> serverNames, String... parameters) throws Exception {
        Context context = new Context();
        context.setLogger(logger);
        context.getAttributes().put("sslContextFactory", factory(keyStores, "default.test"));
        if (serverNames != null) {
            context.getAttributes().put(SslUtils.SERVER_NAME_SSL_CONTEXT_FACTORIES, serverNames);
        }
        for (int i = 0; i < parameters.length; i += 2) {
            context.getParameters().add(parameters[i], parameters[i + 1]);
        }
        server = new Server(context, Protocol.HTTPS, 0, SERVER_NAME_ECHO);
        server.start();
    }

    private void startServerWithNames(String... parameters) throws Exception {
        Map<String, SslContextFactory> names = new LinkedHashMap<>();
        names.put("a.example.test", factory(keyStores, "a.example.test"));
        names.put("*.b.example.test", factory(keyStores, "wild.b.example.test"));
        startServer(names, parameters);
    }

    /** The certificate and the answer that a client got. */
    record Exchange(String commonName, String applicationProtocol, String body) {}

    /**
     * Connects with TLS, requesting a server name, and sends a GET request over HTTP/1.1, unless
     * HTTP/2 is negotiated.
     */
    private Exchange exchange(String serverName, String... applicationProtocols) throws Exception {
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[] {TRUST_ALL}, new SecureRandom());
        try (SSLSocket socket =
                (SSLSocket)
                        context.getSocketFactory()
                                .createSocket("127.0.0.1", server.getActualPort())) {
            socket.setSoTimeout(10_000);
            SSLParameters parameters = socket.getSSLParameters();
            parameters.setServerNames(
                    (serverName != null) ? List.of(new SNIHostName(serverName)) : List.of());
            if (applicationProtocols.length > 0) {
                parameters.setApplicationProtocols(applicationProtocols);
            }
            socket.setSSLParameters(parameters);
            socket.startHandshake();

            X509Certificate certificate =
                    (X509Certificate) socket.getSession().getPeerCertificates()[0];
            String commonName =
                    certificate.getSubjectX500Principal().getName().replaceFirst("^CN=", "");
            String protocol = socket.getApplicationProtocol();
            if ("h2".equals(protocol)) {
                return new Exchange(commonName, protocol, null);
            }

            OutputStream out = socket.getOutputStream();
            out.write(
                    ("GET / HTTP/1.1\r\nHost: "
                                    + ((serverName != null) ? serverName : "127.0.0.1")
                                    + "\r\nConnection: close\r\n\r\n")
                            .getBytes(StandardCharsets.US_ASCII));
            out.flush();
            String response = readAll(socket.getInputStream());
            String body = response.substring(response.indexOf("\r\n\r\n") + 4);
            return new Exchange(commonName, protocol, body);
        }
    }

    private static String readAll(InputStream in) throws IOException {
        return new String(in.readAllBytes(), StandardCharsets.US_ASCII);
    }

    private static final X509TrustManager TRUST_ALL =
            new X509TrustManager() {
                @Override
                public void checkClientTrusted(X509Certificate[] chain, String authType) {
                    // The test client trusts any server certificate.
                }

                @Override
                public void checkServerTrusted(X509Certificate[] chain, String authType) {
                    // The test client trusts any server certificate.
                }

                @Override
                public X509Certificate[] getAcceptedIssuers() {
                    return new X509Certificate[0];
                }
            };

    @Test
    void aMappedNameGetsItsCertificate() throws Exception {
        startServerWithNames();

        Exchange exchange = exchange("a.example.test");
        assertEquals("a.example.test", exchange.commonName());
        assertEquals("a.example.test", exchange.body());
    }

    @Test
    void namesAreComparedWithoutRegardToCase() throws Exception {
        startServerWithNames();

        Exchange exchange = exchange("A.Example.TEST");
        assertEquals("a.example.test", exchange.commonName());
        assertEquals("a.example.test", exchange.body());
    }

    @Test
    void aWildcardMatchesOneMoreLabel() throws Exception {
        startServerWithNames();

        assertEquals("wild.b.example.test", exchange("v1.b.example.test").commonName());
        assertEquals("default.test", exchange("b.example.test").commonName());
        assertEquals("default.test", exchange("x.v1.b.example.test").commonName());
    }

    @Test
    void anUnknownNameOrNoNameGetsTheDefaultCertificate() throws Exception {
        startServerWithNames();

        Exchange unknown = exchange("other.example.test");
        assertEquals("default.test", unknown.commonName());
        assertEquals("other.example.test", unknown.body());

        Exchange none = exchange(null);
        assertEquals("default.test", none.commonName());
        assertEquals("-", none.body());
    }

    @Test
    void anUnknownNameIsRefusedWhenAsked() throws Exception {
        startServerWithNames("rejectUnknownServerNames", "true");

        SSLHandshakeException refused =
                assertThrows(SSLHandshakeException.class, () -> exchange("other.example.test"));
        assertTrue(
                refused.getMessage().contains("unrecognized_name"),
                () -> "Unexpected failure: " + refused.getMessage());

        assertEquals("a.example.test", exchange("a.example.test").commonName());
        assertEquals("wild.b.example.test", exchange("v1.b.example.test").commonName());
        assertEquals("default.test", exchange(null).commonName());
    }

    @Test
    void http2IsStillNegotiatedForAMappedName() throws Exception {
        startServerWithNames("http.transport.protocols", "HTTP2,HTTP1_1");

        Exchange h2 = exchange("a.example.test", "h2", "http/1.1");
        assertEquals("a.example.test", h2.commonName());
        assertEquals("h2", h2.applicationProtocol());

        Exchange http11 = exchange("v1.b.example.test", "http/1.1");
        assertEquals("wild.b.example.test", http11.commonName());
        assertEquals("http/1.1", http11.applicationProtocol());
        assertEquals("v1.b.example.test", http11.body());
    }

    @Test
    void theRequestedNameIsKnownWithoutServerNames() throws Exception {
        startServer(null);

        Exchange exchange = exchange("any.example.test");
        assertEquals("default.test", exchange.commonName());
        assertEquals("any.example.test", exchange.body());
    }

    @Test
    void anInvalidMappingFailsTheStart() throws Exception {
        Map<String, Object> notAFactory = Map.of("a.example.test", "not a factory");
        assertThrows(IllegalArgumentException.class, () -> startServer(notAFactory));
        server = null;

        Map<String, Object> ipAddress = Map.of("127.0.0.1", factory(keyStores, "default.test"));
        assertThrows(IllegalArgumentException.class, () -> startServer(ipAddress));
        server = null;
    }

    @Test
    void anUnknownNameAfterAnAlertIsRefused() throws Exception {
        startServerWithNames("rejectUnknownServerNames", "true");

        try (Socket socket = new Socket("127.0.0.1", server.getActualPort())) {
            socket.setSoTimeout(10_000);
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            // A warning alert record (user_canceled) makes Netty pick the default SSL context
            // without looking at the requested name, so that context must refuse it too.
            data.write(new byte[] {0x15, 0x03, 0x03, 0x00, 0x02, 0x01, 0x5a});
            data.write(clientHello("other.example.test"));
            socket.getOutputStream().write(data.toByteArray());
            socket.getOutputStream().flush();

            DataInputStream in = new DataInputStream(socket.getInputStream());
            assertEquals(0x15, in.read(), "The server should answer with an alert");
            in.readShort();
            byte[] alert = new byte[in.readUnsignedShort()];
            in.readFully(alert);
            assertEquals(112, alert[1], "The alert should be unrecognized_name");
        }
    }

    /** Returns the first TLS records of a JDK client handshake that requests a server name. */
    private static byte[] clientHello(String serverName) throws Exception {
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[] {TRUST_ALL}, new SecureRandom());
        SSLEngine engine = context.createSSLEngine();
        engine.setUseClientMode(true);
        SSLParameters parameters = engine.getSSLParameters();
        parameters.setServerNames(List.of(new SNIHostName(serverName)));
        engine.setSSLParameters(parameters);
        ByteBuffer out = ByteBuffer.allocate(engine.getSession().getPacketBufferSize());
        engine.beginHandshake();
        engine.wrap(ByteBuffer.allocate(0), out);
        out.flip();
        byte[] result = new byte[out.remaining()];
        out.get(result);
        return result;
    }

    @ParameterizedTest
    @ValueSource(strings = {"HTTP1_1", "HTTP2,HTTP1_1"})
    void anOversizedClientHelloIsAClientError(String protocols) throws Exception {
        startServerWithNames("http.transport.protocols", protocols);
        records.clear();

        try (Socket socket = new Socket("127.0.0.1", server.getActualPort())) {
            socket.setSoTimeout(10_000);
            // A handshake record announcing a ClientHello of 16 MiB, more than the server reads.
            socket.getOutputStream()
                    .write(new byte[] {0x16, 0x03, 0x01, 0x00, 0x04, 0x01, -1, -1, -1});
            socket.getOutputStream().flush();
            // Refused at once, well before the 10 s handshake timeout would close the connection.
            long start = System.nanoTime();
            assertEquals(-1, socket.getInputStream().read(), "The server should close");
            assertTrue(
                    System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5),
                    "The ClientHello should be refused, not timed out");
        }

        assertLoggedAsClientError("TLS handshake with");
    }

    @ParameterizedTest
    @ValueSource(strings = {"HTTP1_1", "HTTP2,HTTP1_1"})
    void aRefusedNameIsAClientError(String protocols) throws Exception {
        startServerWithNames(
                "http.transport.protocols", protocols, "rejectUnknownServerNames", "true");
        records.clear();

        assertThrows(SSLHandshakeException.class, () -> exchange("other.example.test"));

        assertLoggedAsClientError("TLS handshake with");
    }

    @Test
    void plainHttpOnAnHttp2PortIsAClientError() throws Exception {
        startServerWithNames("http.transport.protocols", "HTTP2,HTTP1_1");
        records.clear();

        try (Socket socket = new Socket("127.0.0.1", server.getActualPort())) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream()
                    .write(
                            ("GET / HTTP/1.1\r\nHost: a.example.test\r\nAuthorization: Bearer"
                                            + " s3cr3t\r\n\r\n")
                                    .getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            socket.getInputStream().readAllBytes();
        }

        assertLoggedAsClientError("Not a TLS record");
        assertTrue(
                records.stream()
                        .noneMatch(
                                r ->
                                        String.valueOf(r.getMessage()).contains("s3cr3t")
                                                || String.valueOf(r.getThrown())
                                                        .contains("s3cr3t")),
                () -> "The request bytes were logged: " + records);
    }

    @Test
    void aSingleLabelNameIsWarnedAbout() throws Exception {
        startServer(Map.of("intranet", factory(keyStores, "a.example.test")));

        assertTrue(
                records.stream()
                        .anyMatch(
                                r ->
                                        r.getLevel() == Level.WARNING
                                                && r.getParameters() != null
                                                && "intranet".equals(r.getParameters()[0])),
                () -> "No warning about the single-label name: " + records);
    }

    /**
     * Waits for the connector to log a client error, logged on the event loop once the connection
     * is closed, and checks that nothing was logged above FINE.
     */
    private void assertLoggedAsClientError(String messageStart) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (records.stream().noneMatch(r -> r.getMessage().startsWith(messageStart))
                && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertTrue(
                records.stream().anyMatch(r -> r.getMessage().startsWith(messageStart)),
                () -> "The failure should be logged as a client error: " + records);
        assertTrue(
                records.stream().noneMatch(r -> r.getLevel().intValue() > Level.FINE.intValue()),
                () -> "Unexpected record: " + records);
    }
}
