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

import java.net.Socket;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.Server;
import org.restlet.data.MediaType;
import org.restlet.data.Protocol;
import org.restlet.engine.Engine;
import org.restlet.engine.connector.HttpServerHelper;

/**
 * Header names are case-insensitive, and HTTP/2 sends them in lower case: the original reference
 * must honour the forwarding headers whatever their case (#1261).
 */
class NettyForwardedHeadersCaseTestCase {
    private Server server;

    @BeforeEach
    void start() throws Exception {
        Engine.clearThreadLocalVariables();
        Engine.register(false);
        Engine.getInstance().getRegisteredServers().add(new HttpServerHelper(null));
        server =
                new Server(
                        new Context(),
                        Protocol.HTTP,
                        0,
                        new Restlet() {
                            @Override
                            public void handle(Request request, Response response) {
                                response.setEntity(
                                        request.getOriginalRef().toString(), MediaType.TEXT_PLAIN);
                            }
                        });
        server.start();
    }

    @AfterEach
    void stop() throws Exception {
        server.stop();
    }

    @ParameterizedTest(name = "{0} / {1}")
    @CsvSource({
        "X-Forwarded-Proto, X-Forwarded-Port",
        "x-forwarded-proto, x-forwarded-port",
        "X-forwarded-Proto, X-forwarded-Port"
    })
    void originalRef_honoursTheForwardingHeadersWhateverTheirCase(String proto, String port)
            throws Exception {
        try (Socket socket = new Socket("localhost", server.getActualPort())) {
            socket.setSoTimeout(5000);
            socket.getOutputStream()
                    .write(
                            ("GET /path HTTP/1.1\r\nHost: example.com\r\n"
                                            + proto
                                            + ": https\r\n"
                                            + port
                                            + ": 8443\r\nConnection: close\r\n\r\n")
                                    .getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            String received =
                    new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
            String body = received.substring(received.indexOf("\r\n\r\n") + 4);

            assertEquals("https://example.com:8443/path", body);
        }
    }
}
