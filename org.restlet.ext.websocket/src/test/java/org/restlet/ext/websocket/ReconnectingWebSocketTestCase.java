/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.websocket;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.Server;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import org.restlet.engine.Engine;
import org.restlet.engine.connector.HttpClientHelper;
import org.restlet.engine.connector.HttpServerHelper;
import org.restlet.util.ReconnectListener;
import org.restlet.util.ReconnectPolicy;

class ReconnectingWebSocketTestCase {

    private static final ReconnectPolicy AT_ONCE =
            ReconnectPolicy.DEFAULT.withInitialDelay(Duration.ZERO).withJitter(0);

    private Server server;

    private WebSocketClient client;

    private final List<String> told = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() {
        Engine.clearThreadLocalVariables();
        Engine.register(false);
        Engine.getInstance().getRegisteredServers().add(new HttpServerHelper(null));
        Engine.getInstance().getRegisteredClients().add(new HttpClientHelper(null));
        client = new WebSocketClient();
        client.setConnectTimeout(Duration.ofSeconds(5));
    }

    @AfterEach
    void tearDown() throws Exception {
        client.close();
        if (server != null) {
            server.stop();
        }
        Engine.clearThreadLocalVariables();
        Engine.register();
    }

    private URI start(Restlet root) throws Exception {
        server = new Server(new Context(), Protocol.HTTP, 0, root);
        server.start();
        return URI.create("ws://localhost:" + server.getActualPort() + "/feed");
    }

    private static WebSocketUpgrader upgrader(WebSocketHandler handler) {
        return new WebSocketUpgrader() {
            @Override
            protected WebSocketHandler accept(Request request, Response response) {
                return handler;
            }
        };
    }

    @Test
    void reconnectsAfterADropAndRunsTheOpenerAgain() throws Exception {
        AtomicInteger sessions = new AtomicInteger();
        URI uri =
                start(
                        upgrader(
                                session -> {
                                    int n = sessions.incrementAndGet();
                                    WebSocketMessage subscribe = session.receive();
                                    session.sendText(subscribe.getText() + " " + n);
                                    if (n == 1) {
                                        session.close(WebSocketSession.INTERNAL_ERROR, "boom");
                                        return;
                                    }
                                    WebSocketMessage message;
                                    while ((message = session.receive()) != null) {
                                        session.send(message);
                                    }
                                }));
        List<Boolean> opened = new CopyOnWriteArrayList<>();
        AtomicInteger supplied = new AtomicInteger();

        try (ReconnectingWebSocket socket =
                ReconnectingWebSocket.connect(
                        client,
                        uri,
                        List.of(),
                        () -> Map.of("X-Attempt", Integer.toString(supplied.incrementAndGet())),
                        AT_ONCE,
                        recorder(),
                        (session, reconnected) -> {
                            opened.add(reconnected);
                            session.sendText("subscribe");
                        })) {
            assertEquals("subscribe 1", socket.receive().getText());
            assertEquals("subscribe 2", socket.receive().getText());
            socket.send("ping");
            assertEquals("ping", socket.receive().getText());
            assertEquals(List.of(false, true), opened);
            assertEquals(2, supplied.get(), "headers supplied on each attempt");
            assertEquals(List.of("connect 0", "disconnect IOException", "connect 1"), told);
        }
    }

    @Test
    void retriesAFirstHandshakeRefusedForNow() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        WebSocketUpgrader upgrader =
                upgrader(
                        session -> {
                            session.sendText("hello");
                            session.receive();
                        });
        URI uri =
                start(
                        new Restlet() {
                            @Override
                            public void handle(Request request, Response response) {
                                if (requests.incrementAndGet() == 1) {
                                    response.setStatus(Status.SERVER_ERROR_SERVICE_UNAVAILABLE);
                                } else {
                                    upgrader.handle(request, response);
                                }
                            }
                        });
        List<Boolean> opened = new CopyOnWriteArrayList<>();

        try (ReconnectingWebSocket socket =
                ReconnectingWebSocket.connect(
                        client,
                        uri,
                        List.of(),
                        Map::of,
                        AT_ONCE,
                        recorder(),
                        (session, reconnected) -> opened.add(reconnected))) {
            assertEquals("hello", socket.receive().getText());
            assertEquals(List.of(false), opened);
            assertEquals(List.of("connect 1"), told);
        }
    }

    @Test
    void doesNotRetryARefusedHandshake() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        URI uri =
                start(
                        new Restlet() {
                            @Override
                            public void handle(Request request, Response response) {
                                requests.incrementAndGet();
                                response.setStatus(Status.CLIENT_ERROR_UNAUTHORIZED);
                            }
                        });

        IOException refused =
                assertThrows(
                        IOException.class,
                        () ->
                                ReconnectingWebSocket.connect(
                                        client,
                                        uri,
                                        List.of(),
                                        Map::of,
                                        AT_ONCE,
                                        recorder(),
                                        null));
        assertFalse(ReconnectPolicy.isRetryable(refused), refused.toString());
        assertEquals(1, requests.get());
        assertEquals(1, told.size(), told.toString());
        assertEquals("give up", told.get(0).substring(0, 7));
    }

    @Test
    void givesUpAfterTheMaximumAttempts() throws Exception {
        AtomicInteger sessions = new AtomicInteger();
        URI uri =
                start(
                        upgrader(
                                session -> {
                                    if (sessions.incrementAndGet() == 1) {
                                        session.sendText("hello");
                                    }
                                    // Closed normally: opened again, as the policy says.
                                }));

        ReconnectingWebSocket socket =
                ReconnectingWebSocket.connect(
                        client,
                        uri,
                        List.of(),
                        Map::of,
                        AT_ONCE.withMaxAttempts(2),
                        recorder(),
                        null);
        assertEquals("hello", socket.receive().getText());
        assertNull(socket.receive());
        assertNull(socket.getSession());
        assertEquals(3, sessions.get());
        assertEquals(
                List.of(
                        "connect 0",
                        "disconnect null",
                        "connect 1",
                        "disconnect null",
                        "connect 2",
                        "disconnect null",
                        "give up null"),
                told);
        socket.close();
        assertThrows(IOException.class, () -> socket.send("late"));
    }

    private ReconnectListener recorder() {
        return new ReconnectListener() {
            @Override
            public void onConnect(int attempt) {
                told.add("connect " + attempt);
            }

            @Override
            public void onDisconnect(Throwable cause) {
                told.add("disconnect " + name(cause));
            }

            @Override
            public void onGiveUp(Throwable cause) {
                told.add("give up " + name(cause));
            }
        };
    }

    private static String name(Throwable cause) {
        return cause == null ? "null" : cause.getClass().getSimpleName();
    }
}
