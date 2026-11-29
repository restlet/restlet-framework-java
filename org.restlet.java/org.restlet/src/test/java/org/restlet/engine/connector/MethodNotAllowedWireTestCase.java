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
import org.restlet.Component;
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
import org.restlet.routing.Router;

/**
 * Tests, on the wire, that a conditional write to a method that the resource does not support is
 * answered 405 with an "Allow" header, and not 412 (RFC 9110 section 13.2.1, #1752).
 */
class MethodNotAllowedWireTestCase {

    private static final int TIMEOUT_MS = 10_000;

    /** Annotated resource that only reads. */
    public static class ReadOnlyResource extends ServerResource {

        @Get
        public Representation read() {
            StringRepresentation result = new StringRepresentation("body");
            result.setTag(new Tag("current", false));
            return result;
        }
    }

    /** Annotated resource that reads and replaces. */
    public static class ReadWriteResource extends ReadOnlyResource {

        @Put
        public void replace(Representation entity) {
            // Accepted.
        }
    }

    /** Annotated resource that only writes (#1753). */
    public static class WriteOnlyResource extends ServerResource {

        @Put
        public void replace(Representation entity) {
            // Accepted.
        }
    }

    private Component component;

    private Server server;

    @BeforeEach
    void setUp() throws Exception {
        Engine.clearThreadLocalVariables();
        Engine.register();

        component = new Component();
        server = component.getServers().add(Protocol.HTTP, 0);
        Context context = component.getContext().createChildContext();
        Router router = new Router(context);
        router.attach("/readonly", new Finder(context, ReadOnlyResource.class));
        router.attach("/readwrite", new Finder(context, ReadWriteResource.class));
        router.attach("/writeonly", new Finder(context, WriteOnlyResource.class));
        component.getDefaultHost().attachDefault(router);
        component.start();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (component != null) {
            component.stop();
        }
        Engine.clearThreadLocalVariables();
    }

    private String put(String path, String conditionalHeader) throws IOException {
        try (Socket socket = new Socket("localhost", server.getEphemeralPort())) {
            socket.setSoTimeout(TIMEOUT_MS);
            OutputStream out = socket.getOutputStream();
            out.write(
                    ("PUT "
                                    + path
                                    + " HTTP/1.1\r\nHost: localhost\r\nContent-Length: 4\r\n"
                                    + "Content-Type: text/plain\r\n"
                                    + conditionalHeader
                                    + "Connection: close\r\n\r\nbody")
                            .getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
        }
    }

    @Test
    void conditionalPut_toAReadOnlyResource_answers405WithAllow() throws Exception {
        String response = put("/readonly", "If-Match: \"other\"\r\n");

        assertTrue(response.startsWith("HTTP/1.1 405"), response);
        String lower = response.toLowerCase(Locale.ROOT);
        assertTrue(lower.contains("\r\nallow: "), response);
        assertTrue(lower.contains("get"), response);
    }

    @Test
    void unconditionalPut_toAReadOnlyResource_answers405() throws Exception {
        assertTrue(put("/readonly", "").startsWith("HTTP/1.1 405"));
    }

    @Test
    void conditionalPut_withAFailingIfMatch_toAResourceThatSupportsIt_stillAnswers412()
            throws Exception {
        String response = put("/readwrite", "If-Match: \"other\"\r\n");

        assertTrue(response.startsWith("HTTP/1.1 412"), response);
    }

    /** The 405 of the missing GET (used to get the validators) must not hide the PUT (#1753). */
    @Test
    void conditionalPut_withAFailingIfMatch_toAWriteOnlyResource_answers412() throws Exception {
        String response = put("/writeonly", "If-Match: \"other\"\r\n");

        assertTrue(response.startsWith("HTTP/1.1 412"), response);
    }

    @Test
    void conditionalPut_withIfNoneMatchAll_toAWriteOnlyResource_succeeds() throws Exception {
        String response = put("/writeonly", "If-None-Match: *\r\n");

        assertTrue(response.startsWith("HTTP/1.1 2"), response);
    }

    @Test
    void unconditionalPut_toAWriteOnlyResource_succeeds() throws Exception {
        assertTrue(put("/writeonly", "").startsWith("HTTP/1.1 2"));
    }
}
