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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Client;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.Method;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import org.restlet.engine.Engine;
import org.restlet.engine.connector.HttpClientHelper;

/** Tests the "requestTimeout" parameter of the Netty client, bounding a whole call. */
class NettyClientRequestTimeoutTestCase {

    private HttpServer peer;

    private Client client;

    /** Released when the test ends, so that the slow handlers stop. */
    private final CompletableFuture<Void> done = new CompletableFuture<>();

    @BeforeEach
    void start() throws Exception {
        Engine.clearThreadLocalVariables();
        Engine.register(false);
        Engine.getInstance().getRegisteredClients().add(new HttpClientHelper(null));
        peer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        peer.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        peer.createContext(
                "/fast",
                exchange -> {
                    byte[] body = "ok".getBytes(StandardCharsets.US_ASCII);
                    exchange.sendResponseHeaders(200, body.length);
                    try (OutputStream out = exchange.getResponseBody()) {
                        out.write(body);
                    }
                });
        peer.createContext(
                "/trickle",
                exchange -> {
                    // The head at once, then a byte every 100 ms, never idle for long.
                    exchange.sendResponseHeaders(200, 0);
                    try (OutputStream out = exchange.getResponseBody()) {
                        while (!done.isDone()) {
                            out.write('x');
                            out.flush();
                            sleep(100);
                        }
                    } catch (IOException _) {
                        // The client closed the connection.
                    }
                });
        peer.createContext(
                "/silent",
                exchange -> {
                    // No answer until the test ends.
                    done.join();
                    exchange.close();
                });
        peer.createContext(
                "/redirect",
                exchange -> {
                    sleep(400);
                    exchange.getResponseHeaders().add("Location", "/silent");
                    exchange.sendResponseHeaders(302, -1);
                    exchange.close();
                });
        peer.start();
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    @AfterEach
    void stop() throws Exception {
        done.complete(null);
        if (client != null) {
            client.stop();
        }
        peer.stop(0);
        Engine.clearThreadLocalVariables();
    }

    private String uri(String path) {
        return "http://127.0.0.1:" + peer.getAddress().getPort() + path;
    }

    private void startClient(long requestTimeout) throws Exception {
        // A first call without timeout, so that the timed calls don't include the warm-up of the
        // connector classes.
        Client warmUp = new Client(new Context(), Protocol.HTTP);
        warmUp.start();
        try {
            Response response = warmUp.handle(new Request(Method.GET, uri("/fast")));
            assertEquals(Status.SUCCESS_OK, response.getStatus());
            response.getEntity().exhaust();
        } finally {
            warmUp.stop();
        }

        Context context = new Context();
        context.getParameters().add("requestTimeout", Long.toString(requestTimeout));
        context.getParameters().add("idleTimeout", "30000");
        client = new Client(context, Protocol.HTTP);
        client.start();
    }

    private static void assertTimedOut(Response response, long startNanos, long timeoutMs) {
        Status status = response.getStatus();
        assertEquals(
                Status.CONNECTOR_ERROR_COMMUNICATION.getCode(),
                status.getCode(),
                status.toString());
        assertInstanceOf(SocketTimeoutException.class, status.getThrowable());
        assertTrue(status.getThrowable().getMessage().contains(timeoutMs + " ms"));
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        assertTrue(elapsed >= timeoutMs - 50, "Not before the timeout: " + elapsed);
        assertTrue(elapsed < timeoutMs + 5000, "Promptly after the timeout: " + elapsed);
    }

    @Test
    void responseThatNeverComes_failsAtTheTimeout() throws Exception {
        startClient(500);
        long start = System.nanoTime();
        assertTimedOut(client.handle(new Request(Method.GET, uri("/silent"))), start, 500);
    }

    @Test
    void responseEntityTrickling_failsToBeReadAtTheTimeout() throws Exception {
        startClient(800);
        long start = System.nanoTime();
        Response response = client.handle(new Request(Method.GET, uri("/trickle")));
        assertEquals(Status.SUCCESS_OK, response.getStatus());

        IOException failure =
                assertThrows(
                        IOException.class, () -> response.getEntity().getStream().readAllBytes());
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue(elapsed >= 750, "Not before the timeout: " + elapsed);
        assertTrue(elapsed < 5800, "Promptly after the timeout: " + elapsed);
        Throwable cause = failure;
        while (cause != null && !(cause instanceof SocketTimeoutException)) {
            cause = cause.getCause();
        }
        assertInstanceOf(SocketTimeoutException.class, cause, String.valueOf(failure));
    }

    @Test
    void redirectsFollowed_shareTheTimeout() throws Exception {
        startClient(1000);
        long start = System.nanoTime();
        assertTimedOut(client.handle(new Request(Method.GET, uri("/redirect"))), start, 1000);
    }

    @Test
    void callsEndingInTime_areNotAffected() throws Exception {
        startClient(500);
        for (int i = 0; i < 3; i++) {
            Response response = client.handle(new Request(Method.GET, uri("/fast")));
            assertEquals(Status.SUCCESS_OK, response.getStatus());
            assertEquals("ok", response.getEntity().getText());
        }
        // The deadlines of the ended calls don't close the connection kept for the next ones.
        Thread.sleep(800);
        Response response = client.handle(new Request(Method.GET, uri("/fast")));
        assertEquals(Status.SUCCESS_OK, response.getStatus());
        assertEquals("ok", response.getEntity().getText());
    }
}
