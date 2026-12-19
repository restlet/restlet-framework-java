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
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
 * The headers that the Netty connectors hand to the application through {@code getHeaders()} are
 * searched ignoring the case of their names, whatever the case on the wire (#1261).
 */
class NettyHeaderNamesCaseTestCase {
    private HttpServer peer;
    private Server server;

    @BeforeEach
    void start() {
        Engine.clearThreadLocalVariables();
        Engine.register(false);
        Engine.getInstance().getRegisteredClients().add(new HttpClientHelper(null));
        Engine.getInstance().getRegisteredServers().add(new HttpServerHelper(null));
    }

    @AfterEach
    void stop() throws Exception {
        if (peer != null) {
            peer.stop(0);
        }
        if (server != null) {
            server.stop();
        }
    }

    /** The request headers of a server call: sent in lower case, as HTTP/2 does. */
    @Test
    void server_requestHeaders_areSearchedIgnoringTheCase() throws Exception {
        server =
                new Server(
                        new Context(),
                        Protocol.HTTP,
                        0,
                        new Restlet() {
                            @Override
                            public void handle(Request request, Response response) {
                                response.setEntity(
                                        request.getHeaders().getFirstValue("X-Custom-Header"),
                                        MediaType.TEXT_PLAIN);
                            }
                        });
        server.start();

        try (Socket socket = new Socket("localhost", server.getActualPort())) {
            socket.setSoTimeout(5000);
            socket.getOutputStream()
                    .write(
                            """
                            GET / HTTP/1.1\r
                            Host: localhost\r
                            x-custom-header: value\r
                            Connection: close\r
                            \r
                            """
                                    .getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            String received =
                    new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);

            assertEquals("value", received.substring(received.indexOf("\r\n\r\n") + 4));
        }
    }

    /** The response headers of a client call: the peer sends the name in its own case. */
    @Test
    void client_responseHeaders_areSearchedIgnoringTheCase() throws Exception {
        peer = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        peer.createContext(
                "/",
                exchange -> {
                    exchange.getRequestBody().readAllBytes();
                    exchange.getResponseHeaders().add("x-request-id", "42");
                    exchange.sendResponseHeaders(204, -1);
                    exchange.close();
                });
        peer.start();
        Client client = new Client(new Context(), Protocol.HTTP);
        client.start();
        try {
            Response response =
                    client.handle(
                            new Request(
                                    Method.GET,
                                    "http://localhost:" + peer.getAddress().getPort() + "/"));

            assertEquals(204, response.getStatus().getCode());
            assertEquals("42", response.getHeaders().getFirstValue("X-REQUEST-ID"));
        } finally {
            client.stop();
        }
    }
}
