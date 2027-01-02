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

import com.sun.net.httpserver.HttpServer;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.restlet.Client;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.Server;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.data.Protocol;
import org.restlet.engine.Engine;
import org.restlet.engine.connector.HttpClientHelper;
import org.restlet.engine.connector.HttpServerHelper;

/**
 * The framework lets the user set every header through {@code getHeaders()}, but the Netty
 * connectors manage the connection-specific and length headers themselves: a value set by the user
 * is ignored (#1866).
 */
class NettyConnectionSpecificHeadersTestCase {
    private final AtomicReference<com.sun.net.httpserver.Headers> received =
            new AtomicReference<>();
    private HttpServer peer;
    private Server server;

    @BeforeEach
    void start() throws Exception {
        Engine.clearThreadLocalVariables();
        Engine.register(false);
        Engine.getInstance().getRegisteredClients().add(new HttpClientHelper(null));
        Engine.getInstance().getRegisteredServers().add(new HttpServerHelper(null));
        peer = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        peer.createContext(
                "/",
                exchange -> {
                    exchange.getRequestBody().readAllBytes();
                    received.set(exchange.getRequestHeaders());
                    exchange.sendResponseHeaders(204, -1);
                    exchange.close();
                });
        peer.start();
    }

    @AfterEach
    void stop() throws Exception {
        peer.stop(0);
        if (server != null) {
            server.stop();
        }
    }

    /** What the client sends when the user sets the header: the value of the connector, if any. */
    @ParameterizedTest(name = "client: {0}: {1} gives {2}")
    @CsvSource(
            nullValues = "NONE",
            value = {
                "Content-Length, 999, 2",
                "Transfer-Encoding, gzip, NONE",
                "Connection, close, keep-alive",
                "Keep-Alive, timeout=5, NONE",
                "Proxy-Connection, keep-alive, NONE",
                "Upgrade, websocket, NONE",
                "TE, trailers, NONE",
                "Trailer, X-Checksum, NONE"
            })
    void client_connectionSpecificHeader_isManagedByTheConnector(
            String name, String value, String expected) throws Exception {
        Client client = new Client(new Context(), Protocol.HTTP);
        client.start();
        try {
            Request request =
                    new Request(
                            Method.POST, "http://localhost:" + peer.getAddress().getPort() + "/");
            request.setEntity("{}", MediaType.APPLICATION_JSON);
            request.getHeaders().add(name, value);

            assertEquals(204, client.handle(request).getStatus().getCode());

            var values = received.get().get(name);
            assertEquals(expected == null ? null : List.of(expected), values);
        } finally {
            client.stop();
        }
    }

    /** What the server writes when the user sets the header: the value of the connector, if any. */
    @ParameterizedTest(name = "server: {0}: {1} gives {2}")
    @CsvSource(
            nullValues = "NONE",
            value = {
                "Content-Length, 999, 5",
                "Transfer-Encoding, gzip, NONE",
                "Connection, close, NONE",
                "Keep-Alive, timeout=5, NONE",
                "Proxy-Connection, keep-alive, NONE",
                "Upgrade, websocket, NONE",
                "TE, trailers, NONE",
                "Trailer, X-Checksum, NONE"
            })
    void server_connectionSpecificHeader_isManagedByTheConnector(
            String name, String value, String expected) throws Exception {
        startServer(name, value);

        Map<String, List<String>> headers = head("GET");

        assertEquals(expected == null ? null : List.of(expected), headers.get(name.toLowerCase()));
    }

    /** The length that the Restlet API derives from the entity stays on a HEAD response. */
    @Test
    void server_headResponse_keepsTheContentLengthOfTheEntity() throws Exception {
        startServer("X-Custom", "value");

        Map<String, List<String>> headers = head("HEAD");

        assertEquals(List.of("5"), headers.get("content-length"));
        assertEquals(List.of("value"), headers.get("x-custom"));
    }

    /** Not a connection-specific header: the user still overrides the type of the entity. */
    @Test
    void server_contentType_isStillReplacedByTheUser() throws Exception {
        startServer("Content-Type", "application/x-custom");

        Map<String, List<String>> headers = head("GET");

        assertEquals(List.of("application/x-custom"), headers.get("content-type"));
    }

    private void startServer(String name, String value) throws Exception {
        server =
                new Server(
                        new Context(),
                        Protocol.HTTP,
                        0,
                        new Restlet() {
                            @Override
                            public void handle(Request request, Response response) {
                                response.setEntity("hello", MediaType.TEXT_PLAIN);
                                response.getHeaders().add(name, value);
                            }
                        });
        server.start();
    }

    /** Sends a request and returns the headers of the response, names in lower case. */
    private Map<String, List<String>> head(String method) throws Exception {
        try (Socket socket = new Socket("localhost", server.getActualPort())) {
            socket.setSoTimeout(5000);
            socket.getOutputStream()
                    .write(
                            (method + " / HTTP/1.1\r\nHost: localhost\r\n\r\n")
                                    .getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            BufferedReader in =
                    new BufferedReader(
                            new InputStreamReader(
                                    socket.getInputStream(), StandardCharsets.ISO_8859_1));
            Map<String, List<String>> headers = new HashMap<>();
            in.readLine(); // The status line
            for (String line = in.readLine();
                    line != null && !line.isEmpty();
                    line = in.readLine()) {
                int colon = line.indexOf(':');
                headers.computeIfAbsent(
                                line.substring(0, colon).toLowerCase(Locale.ROOT),
                                k -> new ArrayList<>())
                        .add(line.substring(colon + 1).trim());
            }
            return headers;
        }
    }
}
