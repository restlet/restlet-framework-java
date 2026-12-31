/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.engine.connector;

import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.CertificateException;
import javax.net.ssl.SSLException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.restlet.Client;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.Server;
import org.restlet.data.Method;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import org.restlet.engine.Engine;

/** Checks that the HTTPS client reports why a TLS handshake failed (#1973). */
class SslHandshakeFailureTestCase {

    private static final String PASSWORD = "testtest";

    @TempDir Path tempDir;

    private Path keystore;

    private Server server;

    private Client client;

    @BeforeEach
    void setUp() throws Exception {
        Engine.clearThreadLocalVariables();
        Engine.register(false);
        Engine.getInstance().getRegisteredServers().add(new HttpsServerHelper(null));
        Engine.getInstance().getRegisteredClients().add(new HttpClientHelper(null));

        keystore = tempDir.resolve("dummy.p12");
        try (InputStream in = SslBaseConnectorsTestCase.class.getResourceAsStream("dummy.p12")) {
            Files.copy(in, keystore, REPLACE_EXISTING);
        }
    }

    @AfterEach
    void tearDown() throws Exception {
        if (client != null) {
            client.stop();
        }
        if (server != null) {
            server.stop();
        }
        Engine.clearThreadLocalVariables();
    }

    private void startServer() throws Exception {
        Context context = new Context();
        context.getParameters().add("keystorePath", keystore.toString());
        context.getParameters().add("keystorePassword", PASSWORD);
        context.getParameters().add("keyStoreType", "PKCS12");
        context.getParameters().add("keyPassword", PASSWORD);
        server = new Server(context, Protocol.HTTPS, 0, new Restlet() {});
        server.start();
    }

    /** Calls a server and returns the throwable of the connector error. */
    private Throwable failure(String host, int port, boolean trusting, String transportMode)
            throws Exception {
        Context context = new Context();
        if (trusting) {
            context.getParameters().add("truststorePath", keystore.toString());
            context.getParameters().add("truststorePassword", PASSWORD);
            context.getParameters().add("trustStoreType", "PKCS12");
        }
        context.getParameters().add("httpClientTransportMode", transportMode);
        context.getParameters().add("connectTimeout", "10000");
        client = new Client(context, Protocol.HTTPS);
        client.start();
        Response response =
                client.handle(new Request(Method.GET, "https://" + host + ":" + port + "/"));
        assertEquals(Status.CONNECTOR_ERROR_CONNECTION, response.getStatus());
        assertNotNull(response.getStatus().getThrowable());
        return response.getStatus().getThrowable();
    }

    private static <T extends Throwable> T causeOf(Throwable failure, Class<T> type) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (type.isInstance(t)) {
                return type.cast(t);
            }
        }
        return null;
    }

    @ParameterizedTest
    @ValueSource(strings = {"HTTP1_1", "HTTP2", "DYNAMIC"})
    void untrustedCertificateIsReported(String transportMode) throws Exception {
        startServer();
        Throwable failure = failure("localhost", server.getActualPort(), false, transportMode);
        assertNotNull(causeOf(failure, SSLException.class), failure.toString());
        assertNotNull(causeOf(failure, CertificateException.class), failure.toString());
    }

    @Test
    void hostNameMismatchIsReported() throws Exception {
        startServer();
        Throwable failure = failure("127.0.0.1", server.getActualPort(), true, "HTTP1_1");
        assertNotNull(causeOf(failure, SSLException.class), failure.toString());
        CertificateException cause = causeOf(failure, CertificateException.class);
        assertNotNull(cause, failure.toString());
        // Not an untrusted certificate, which has another message.
        assertTrue(cause.getMessage().contains("subject alternative names"), cause.getMessage());
    }

    @Test
    void answerThatIsNotTlsIsReported() throws Exception {
        Throwable failure = failureWithRawServer("HTTP/1.1 400 Bad Request\r\n\r\n");
        SSLException cause = causeOf(failure, SSLException.class);
        assertNotNull(cause, failure.toString());
        assertTrue(cause.getMessage().startsWith("Not a TLS record"), failure.toString());
        // Netty's own message is the bytes received, in hex.
        assertFalse(failure.toString().contains("485454502f"), failure.toString());
    }

    @Test
    void connectionClosedDuringTheHandshakeIsReportedAsClosed() throws Exception {
        Throwable failure = failureWithRawServer("");
        assertNull(causeOf(failure, SSLException.class), failure.toString());
        assertTrue(failure.getMessage().contains("Connection closed by peer"), failure.toString());
    }

    /** Calls a server that reads the first TLS record, sends an answer and closes. */
    private Throwable failureWithRawServer(String answer) throws Exception {
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread.ofVirtual().start(() -> answer(listener, answer));
            return failure(
                    listener.getInetAddress().getHostAddress(),
                    listener.getLocalPort(),
                    true,
                    "HTTP1_1");
        }
    }

    private static void answer(ServerSocket listener, String answer) {
        try (Socket socket = listener.accept()) {
            InputStream in = socket.getInputStream();
            byte[] header = in.readNBytes(5);
            in.readNBytes(((header[3] & 0xff) << 8) | (header[4] & 0xff));
            socket.getOutputStream().write(answer.getBytes(StandardCharsets.US_ASCII));
        } catch (IOException e) {
            // The test fails on the client's side.
        }
    }
}
