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
import org.restlet.data.Tag;
import org.restlet.engine.Engine;
import org.restlet.representation.Representation;
import org.restlet.representation.StringRepresentation;
import org.restlet.resource.Finder;
import org.restlet.resource.Get;
import org.restlet.resource.Put;
import org.restlet.resource.ServerResource;

/**
 * Tests, on the wire, that a tag created with {@code new Tag(String)} is written as a strong entity
 * tag, so that the concurrency control of "If-Match" works (RFC 9110 sections 8.8.3 and 13.1.1,
 * #1694).
 */
class StrongTagWireTestCase {

    private static final int TIMEOUT_MS = 10_000;

    /** Resource whose representation has a tag made with the default constructor. */
    public static class VersionedResource extends ServerResource {

        @Get
        public Representation read() {
            StringRepresentation result = new StringRepresentation("body");
            result.setTag(new Tag("v1"));
            return result;
        }

        @Put
        public void replace(Representation entity) {
            // Accepted.
        }
    }

    private Server server;

    @BeforeEach
    void setUp() throws Exception {
        Engine.clearThreadLocalVariables();
        Engine.register();
        Engine.getInstance().getRegisteredServers().add(new HttpServerHelper(null));

        Context context = new Context();
        server =
                new Server(context, Protocol.HTTP, 0, new Finder(context, VersionedResource.class));
        server.start();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (server != null) {
            server.stop();
        }
        Engine.clearThreadLocalVariables();
    }

    private String send(String method, String extraHeaders) throws IOException {
        try (Socket socket = new Socket("localhost", server.getActualPort())) {
            socket.setSoTimeout(TIMEOUT_MS);
            OutputStream out = socket.getOutputStream();
            out.write(
                    (method
                                    + " / HTTP/1.1\r\nHost: localhost\r\nContent-Length: 4\r\n"
                                    + "Content-Type: text/plain\r\n"
                                    + extraHeaders
                                    + "Connection: close\r\n\r\nbody")
                            .getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
        }
    }

    @Test
    void theEtagHeader_ofADefaultTag_isStrong() throws Exception {
        String response = send("GET", "");

        String lower = response.toLowerCase(Locale.ROOT);
        assertTrue(lower.contains("\r\netag: \"v1\"\r\n"), response);
    }

    @Test
    void ifMatch_withTheTagOfADefaultTag_letsTheWriteThrough() throws Exception {
        String response = send("PUT", "If-Match: \"v1\"\r\n");

        assertTrue(response.startsWith("HTTP/1.1 2"), response);
    }
}
