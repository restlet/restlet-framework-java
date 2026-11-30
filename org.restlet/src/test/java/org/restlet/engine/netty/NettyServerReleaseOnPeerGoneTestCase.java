/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.engine.netty;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.Server;
import org.restlet.data.MediaType;
import org.restlet.data.Protocol;
import org.restlet.engine.Engine;
import org.restlet.engine.connector.HttpServerHelper;
import org.restlet.representation.InputRepresentation;

/**
 * Checks that the response entity is released when the client is gone before the server starts
 * writing the response.
 */
class NettyServerReleaseOnPeerGoneTestCase {

    @Test
    void releasesTheEntityWhenThePeerIsGoneBeforeTheWrite() throws Exception {
        Engine.register(false);
        Engine.getInstance().getRegisteredServers().add(new HttpServerHelper(null));

        CountDownLatch handling = new CountDownLatch(1);
        CountDownLatch proceed = new CountDownLatch(1);
        CountDownLatch released = new CountDownLatch(1);

        Server server =
                new Server(
                        Protocol.HTTP,
                        0,
                        new Restlet() {
                            @Override
                            public void handle(Request request, Response response) {
                                handling.countDown();
                                try {
                                    // Simulates waiting for an upstream answer.
                                    proceed.await(10, TimeUnit.SECONDS);
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                                response.setEntity(
                                        new InputRepresentation(
                                                new ByteArrayInputStream(new byte[] {1, 2, 3}),
                                                MediaType.APPLICATION_OCTET_STREAM) {
                                            @Override
                                            public void release() {
                                                released.countDown();
                                                super.release();
                                            }
                                        });
                            }
                        });
        server.start();
        try {
            try (Socket socket = new Socket("localhost", server.getActualPort())) {
                OutputStream out = socket.getOutputStream();
                out.write(
                        "GET / HTTP/1.1\r\nHost: localhost\r\n\r\n"
                                .getBytes(StandardCharsets.US_ASCII));
                out.flush();
                assertTrue(handling.await(10, TimeUnit.SECONDS));
            }
            // The client left while the application was still working.
            Thread.sleep(500);
            proceed.countDown();
            assertTrue(
                    released.await(10, TimeUnit.SECONDS),
                    "The response entity must be released when the peer is gone");
        } finally {
            proceed.countDown();
            server.stop();
        }
    }
}
