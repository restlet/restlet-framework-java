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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Client;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Server;
import org.restlet.data.Protocol;
import org.restlet.engine.Engine;
import org.restlet.engine.connector.AddressFilters;
import org.restlet.engine.connector.AddressRefusedException;
import org.restlet.engine.connector.HttpClientHelper;
import org.restlet.engine.connector.HttpServerHelper;

/** Tests the address filter of the WebSocket client, set on it or inherited from its client. */
class WebSocketAddressFilterTestCase {

    /** A server counting its connections, standing for an internal service. */
    private ServerSocket internal;

    private final AtomicInteger internalConnections = new AtomicInteger();

    private Server server;

    private Client http;

    @BeforeEach
    void setUp() throws Exception {
        Engine.clearThreadLocalVariables();
        Engine.register(false);
        Engine.getInstance().getRegisteredServers().add(new HttpServerHelper(null));
        Engine.getInstance().getRegisteredClients().add(new HttpClientHelper(null));
        internal = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        Thread.startVirtualThread(
                () -> {
                    while (!internal.isClosed()) {
                        try (Socket _ = internal.accept()) {
                            internalConnections.incrementAndGet();
                        } catch (Exception _) {
                            // Closed.
                        }
                    }
                });
        server =
                new Server(
                        new Context(),
                        Protocol.HTTP,
                        0,
                        new WebSocketUpgrader() {
                            @Override
                            protected WebSocketHandler accept(Request request, Response response) {
                                return session -> {
                                    WebSocketMessage message;
                                    while ((message = session.receive()) != null) {
                                        session.send(message);
                                    }
                                };
                            }
                        });
        server.start();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (http != null) {
            http.stop();
        }
        server.stop();
        internal.close();
        Engine.clearThreadLocalVariables();
        Engine.register();
    }

    private String internalUri() {
        return "ws://127.0.0.1:" + internal.getLocalPort() + "/";
    }

    private String serverUri(String host) {
        return "ws://" + host + ":" + server.getActualPort() + "/";
    }

    /** Starts an HTTP client whose address filter is the globally reachable one. */
    private Client filteredHttpClient() throws Exception {
        Context context = new Context();
        context.getParameters()
                .add(AddressFilters.PARAMETER, AddressFilters.GLOBALLY_REACHABLE_NAME);
        http = new Client(context, Protocol.HTTP);
        http.start();
        return http;
    }

    @Test
    void refusesALoopbackAddressWithoutConnecting() throws Exception {
        try (WebSocketClient client = new WebSocketClient()) {
            client.setAddressFilter(AddressFilters.GLOBALLY_REACHABLE);
            assertSame(AddressFilters.GLOBALLY_REACHABLE, client.getAddressFilter());

            AddressRefusedException refused =
                    assertThrows(
                            AddressRefusedException.class, () -> client.connect(internalUri()));
            assertEquals("127.0.0.1", refused.getAddress().getHostString());
            assertEquals(internal.getLocalPort(), refused.getAddress().getPort());
        }
        assertEquals(0, internalConnections.get());
    }

    @Test
    void checksTheResolvedAddressOfAHostName() throws Exception {
        List<InetSocketAddress> checked = new CopyOnWriteArrayList<>();
        try (WebSocketClient client = new WebSocketClient()) {
            client.setAddressFilter(
                    address -> {
                        checked.add(address);
                        return true;
                    });
            WebSocketSession session = client.connect(serverUri("localhost"));
            session.sendText("checked");
            assertEquals("checked", session.receive().getText());
        }
        assertEquals(1, checked.size());
        InetSocketAddress address = checked.getFirst();
        assertTrue(!address.isUnresolved() && address.getAddress().isLoopbackAddress());
        assertEquals(server.getActualPort(), address.getPort());
    }

    @Test
    void aFailingFilterRefusesTheAddress() throws Exception {
        try (WebSocketClient client = new WebSocketClient()) {
            client.setAddressFilter(
                    _ -> {
                        throw new IllegalStateException("broken filter");
                    });
            assertThrows(AddressRefusedException.class, () -> client.connect(internalUri()));
        }
        assertEquals(0, internalConnections.get());
    }

    @Test
    void appliesTheAddressFilterOfTheBorrowedClient() throws Exception {
        Client borrowed = filteredHttpClient();
        try (WebSocketClient client = new WebSocketClient()) {
            client.setClient(borrowed);
            assertNull(client.getAddressFilter());
            assertThrows(AddressRefusedException.class, () -> client.connect(internalUri()));
        }
        assertEquals(0, internalConnections.get());
    }

    @Test
    void itsOwnAddressFilterTakesPrecedence() throws Exception {
        Client borrowed = filteredHttpClient();
        Predicate<InetSocketAddress> any = _ -> true;
        try (WebSocketClient client = new WebSocketClient()) {
            client.setClient(borrowed);
            client.setAddressFilter(any);
            WebSocketSession session = client.connect(serverUri("127.0.0.1"));
            session.sendText("allowed");
            assertEquals("allowed", session.receive().getText());
        }
    }

    @Test
    void connectsWithoutAddressFilter() throws Exception {
        http = new Client(new Context(), Protocol.HTTP);
        http.start();
        try (WebSocketClient client = new WebSocketClient()) {
            client.setClient(http);
            WebSocketSession session = client.connect(serverUri("127.0.0.1"));
            session.sendText("open");
            assertEquals("open", session.receive().getText());
        }
    }

    @Test
    void theAddressFilterCantChangeOnceStarted() throws Exception {
        try (WebSocketClient client = new WebSocketClient()) {
            client.start();
            assertThrows(
                    IllegalStateException.class,
                    () -> client.setAddressFilter(AddressFilters.GLOBALLY_REACHABLE));
        }
    }
}
