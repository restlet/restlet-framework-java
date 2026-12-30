/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.engine.adapter;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.Server;
import org.restlet.data.MediaType;
import org.restlet.data.Protocol;
import org.restlet.engine.Engine;
import org.restlet.engine.connector.HttpServerHelper;

/** Reads the request headers through the Jetty server connector, which caches the common ones. */
class JettyServerHeaderCaseTestCase {

    private Server server;

    @BeforeEach
    void startServer() throws Exception {
        Engine.clearThreadLocalVariables();
        Engine.register(false);
        Engine.getInstance().getRegisteredServers().add(new HttpServerHelper(null));

        Restlet restlet =
                new Restlet() {
                    @Override
                    public void handle(Request request, Response response) {
                        response.setEntity(
                                request.getHeaders().getFirstValue("Content-Type", true),
                                MediaType.TEXT_PLAIN);
                    }
                };
        this.server = new Server(new Context(), Protocol.HTTP, 0, restlet);
        this.server.start();
    }

    @AfterEach
    void stopServer() throws Exception {
        if (this.server != null) {
            this.server.stop();
        }
        Engine.clearThreadLocalVariables();
        Engine.register(true);
    }

    @Test
    void keepsTheCaseOfTheContentTypeHeader() throws Exception {
        List<String> contentTypes =
                List.of(
                        "text/plain; charset=UTF-8",
                        "text/plain; charset=utf-8",
                        "text/plain;charset=UTF-8",
                        "text/plain;charset=utf-8",
                        "text/plain; charset=ISO-8859-1",
                        "application/json; charset=UTF-8",
                        "Text/HTML; Charset=Utf-8");

        for (String contentType : contentTypes) {
            assertEquals(contentType, getReceivedContentType(contentType));
        }
    }

    /** Sends a request through a socket, as an HTTP client may change the header. */
    private String getReceivedContentType(String contentType) throws Exception {
        try (Socket socket =
                new Socket(InetAddress.getLoopbackAddress(), this.server.getActualPort())) {
            socket.setSoTimeout(30_000);
            String request =
                    "PUT / HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\nContent-Type: "
                            + contentType
                            + "\r\nContent-Length: 2\r\n\r\nhi";
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));

            BufferedReader reader =
                    new BufferedReader(
                            new InputStreamReader(
                                    socket.getInputStream(), StandardCharsets.US_ASCII));
            String line = reader.readLine();
            assertEquals("HTTP/1.1 200 OK", line);
            while (!line.isEmpty()) {
                line = reader.readLine();
            }
            return reader.readLine();
        }
    }
}
