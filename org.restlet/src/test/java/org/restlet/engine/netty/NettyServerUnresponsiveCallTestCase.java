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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.text.MessageFormat;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.Server;
import org.restlet.data.MediaType;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import org.restlet.engine.Engine;
import org.restlet.engine.connector.HttpServerHelper;
import org.restlet.representation.StringRepresentation;

/**
 * Checks that an HTTP/1.1 request whose call gives no response within the connector idle timeout is
 * answered with a 500 status and a warning, instead of having its connection closed without a word,
 * unless the client itself stalled (#1782).
 */
class NettyServerUnresponsiveCallTestCase {

    private final Logger logger = Logger.getLogger(getClass().getName());

    private final List<String> warnings = new CopyOnWriteArrayList<>();

    private final Handler capture =
            new Handler() {
                @Override
                public void publish(LogRecord record) {
                    if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
                        warnings.add(
                                record.getParameters() == null
                                        ? record.getMessage()
                                        : MessageFormat.format(
                                                record.getMessage(), record.getParameters()));
                    }
                }

                @Override
                public void flush() {}

                @Override
                public void close() {}
            };

    private Server server;

    @AfterEach
    void tearDown() throws Exception {
        logger.removeHandler(capture);
        if (server != null) {
            server.stop();
        }
    }

    @Test
    void answersACallWithoutResponseWithinTheIdleTimeout() throws Exception {
        CountDownLatch proceed = new CountDownLatch(1);
        CountDownLatch sent = new CountDownLatch(1);
        AtomicReference<Status> sentStatus = new AtomicReference<>();

        server =
                start(
                        new Restlet() {
                            @Override
                            public void handle(Request request, Response response) {
                                try {
                                    // A call stuck past the idle timeout.
                                    proceed.await(10, TimeUnit.SECONDS);
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                                response.setEntity(
                                        new StringRepresentation("late", MediaType.TEXT_PLAIN));
                                response.setOnSent(
                                        (req, resp) -> {
                                            sentStatus.set(resp.getStatus());
                                            sent.countDown();
                                        });
                            }
                        });

        String received;
        try (Socket socket = new Socket("localhost", server.getActualPort())) {
            socket.setSoTimeout(10_000);
            OutputStream out = socket.getOutputStream();
            out.write(
                    ("POST /stuck HTTP/1.1\r\nHost: localhost\r\nContent-Type: text/plain\r\n"
                                    + "Content-Length: 2\r\n\r\nhi")
                            .getBytes(StandardCharsets.US_ASCII));
            out.flush();
            // The connection is closed once answered.
            received =
                    new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
        } finally {
            proceed.countDown();
        }

        assertTrue(
                received.startsWith("HTTP/1.1 500 "), "Expected a 500 response, got: " + received);
        assertTrue(received.contains("connection: close"), "Expected a closed connection");
        assertEquals(1, received.split("HTTP/1.1 ", -1).length - 1, "One response only");
        assertTrue(
                warnings.stream().anyMatch(w -> w.contains("\"POST /stuck\"")),
                "Expected a warning naming the request, got: " + warnings);

        // The response of the call, once it ends, is dropped and reported as not delivered.
        assertTrue(sent.await(10, TimeUnit.SECONDS));
        assertEquals(Status.CONNECTOR_ERROR_COMMUNICATION.getCode(), sentStatus.get().getCode());
    }

    @Test
    void answersACallWithoutResponseOrEntityWithinTheIdleTimeout() throws Exception {
        CountDownLatch proceed = new CountDownLatch(1);
        CountDownLatch ended = new CountDownLatch(1);

        server =
                start(
                        new Restlet() {
                            @Override
                            public void handle(Request request, Response response) {
                                try {
                                    proceed.await(10, TimeUnit.SECONDS);
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                                response.setStatus(Status.SUCCESS_NO_CONTENT);
                                ended.countDown();
                            }
                        });

        String received;
        try (Socket socket = new Socket("localhost", server.getActualPort())) {
            socket.setSoTimeout(10_000);
            OutputStream out = socket.getOutputStream();
            out.write(
                    "GET /idle HTTP/1.1\r\nHost: localhost\r\n\r\n"
                            .getBytes(StandardCharsets.US_ASCII));
            out.flush();
            received =
                    new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
        } finally {
            proceed.countDown();
        }

        assertTrue(
                received.startsWith("HTTP/1.1 500 "), "Expected a 500 response, got: " + received);
        assertTrue(ended.await(10, TimeUnit.SECONDS));
    }

    @Test
    void closesAStalledUploadWithoutAnswering() throws Exception {
        CountDownLatch proceed = new CountDownLatch(1);
        CountDownLatch ended = new CountDownLatch(1);

        server =
                start(
                        new Restlet() {
                            @Override
                            public void handle(Request request, Response response) {
                                try {
                                    // The client sends 2 of the 10 announced bytes, then stalls.
                                    proceed.await(10, TimeUnit.SECONDS);
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                                response.setStatus(Status.SUCCESS_NO_CONTENT);
                                ended.countDown();
                            }
                        });

        String received;
        try (Socket socket = new Socket("localhost", server.getActualPort())) {
            socket.setSoTimeout(10_000);
            OutputStream out = socket.getOutputStream();
            out.write(
                    ("POST /upload HTTP/1.1\r\nHost: localhost\r\nContent-Type: text/plain\r\n"
                                    + "Content-Length: 10\r\n\r\nhi")
                            .getBytes(StandardCharsets.US_ASCII));
            out.flush();
            received =
                    new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
        } finally {
            proceed.countDown();
        }

        // The client stalled: the connection is closed as before, without blaming the call.
        assertEquals("", received);
        assertTrue(ended.await(10, TimeUnit.SECONDS));
        assertTrue(
                warnings.stream().noneMatch(w -> w.contains("/upload")),
                "Expected no warning, got: " + warnings);
    }

    @Test
    void dropsALateConnectionUpgrade() throws Exception {
        CountDownLatch proceed = new CountDownLatch(1);
        CountDownLatch sent = new CountDownLatch(1);
        AtomicReference<Status> sentStatus = new AtomicReference<>();
        AtomicBoolean upgraded = new AtomicBoolean();

        server =
                start(
                        new Restlet() {
                            @Override
                            public void handle(Request request, Response response) {
                                try {
                                    proceed.await(10, TimeUnit.SECONDS);
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                                response.getAttributes()
                                        .put(
                                                NettyConnectionUpgrade.ATTRIBUTE,
                                                (NettyConnectionUpgrade)
                                                        context -> upgraded.set(true));
                                response.setStatus(Status.INFO_SWITCHING_PROTOCOL);
                                response.setOnSent(
                                        (req, resp) -> {
                                            sentStatus.set(resp.getStatus());
                                            sent.countDown();
                                        });
                            }
                        });

        String received;
        try (Socket socket = new Socket("localhost", server.getActualPort())) {
            socket.setSoTimeout(10_000);
            OutputStream out = socket.getOutputStream();
            out.write(
                    ("GET /up HTTP/1.1\r\nHost: localhost\r\nConnection: Upgrade\r\n"
                                    + "Upgrade: test\r\n\r\n")
                            .getBytes(StandardCharsets.US_ASCII));
            out.flush();
            received =
                    new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
        } finally {
            proceed.countDown();
        }

        assertTrue(
                received.startsWith("HTTP/1.1 500 "), "Expected a 500 response, got: " + received);
        assertEquals(1, received.split("HTTP/1.1 ", -1).length - 1, "One response only");
        assertTrue(sent.await(10, TimeUnit.SECONDS));
        assertEquals(Status.CONNECTOR_ERROR_COMMUNICATION.getCode(), sentStatus.get().getCode());
        assertFalse(upgraded.get(), "The answered connection must not be handed over");
    }

    private Server start(Restlet restlet) throws Exception {
        Engine.register(false);
        Engine.getInstance().getRegisteredServers().add(new HttpServerHelper(null));
        logger.addHandler(capture);
        Context context = new Context();
        context.setLogger(logger);
        context.getParameters().add("connector.idleTimeout", "300");
        Server result = new Server(context, Protocol.HTTP, 0, restlet);
        result.start();
        return result;
    }
}
