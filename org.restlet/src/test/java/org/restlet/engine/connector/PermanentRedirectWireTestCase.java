/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.engine.connector;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Context;
import org.restlet.Server;
import org.restlet.data.Protocol;
import org.restlet.engine.Engine;
import org.restlet.routing.Router;

/**
 * Tests, on the wire, the permanent redirections of a router: 301 may change the method of the
 * request, 308 must keep it (RFC 9110 sections 15.4.2 and 15.4.9, #1746).
 */
class PermanentRedirectWireTestCase {

    private static final int TIMEOUT_MS = 10_000;

    private Server server;

    @BeforeEach
    void setUp() throws Exception {
        Engine.clearThreadLocalVariables();
        Engine.register(false);
        Engine.getInstance().getRegisteredServers().add(new HttpServerHelper(null));

        Context context = new Context();
        Router router = new Router(context);
        router.redirectPermanent("/moved", "http://example.com/new");
        router.redirectPermanentStrict("/strict", "http://example.com/new");
        server = new Server(context, Protocol.HTTP, 0, router);
        server.start();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (server != null) {
            server.stop();
        }
        Engine.clearThreadLocalVariables();
    }

    private String post(String path) throws IOException {
        try (Socket socket = new Socket("localhost", server.getActualPort())) {
            socket.setSoTimeout(TIMEOUT_MS);
            OutputStream out = socket.getOutputStream();
            out.write(
                    ("POST "
                                    + path
                                    + " HTTP/1.1\r\nHost: localhost\r\nContent-Length: 4\r\n"
                                    + "Content-Type: text/plain\r\nConnection: close\r\n\r\nbody")
                            .getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
        }
    }

    @Test
    void post_toAStrictPermanentRedirection_answers308WithTheLocation() throws Exception {
        String response = post("/strict");

        assertTrue(response.startsWith("HTTP/1.1 308"), response);
        assertTrue(
                response.toLowerCase(Locale.ROOT).contains("\r\nlocation: http://example.com/new"),
                response);
    }

    @Test
    void post_toAPermanentRedirection_stillAnswers301() throws Exception {
        String response = post("/moved");

        assertTrue(response.startsWith("HTTP/1.1 301"), response);
    }
}
