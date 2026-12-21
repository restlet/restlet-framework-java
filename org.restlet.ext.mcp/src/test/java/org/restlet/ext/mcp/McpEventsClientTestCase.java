/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.modelcontextprotocol.modern.McpException;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.restlet.Client;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Server;
import org.restlet.data.Protocol;
import org.restlet.routing.Filter;
import org.restlet.util.ReconnectListener;
import org.restlet.util.ReconnectPolicy;
import reactor.core.Disposable;

/** The client of the MCP Events extension, against the server adapter over HTTP. */
class McpEventsClientTestCase {
    private static final String ORDERS = "order.created";
    private static final String SECRET = "whsec_MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw";
    private static final Duration WAIT = Duration.ofSeconds(30);
    private static final ReconnectPolicy AT_ONCE =
            ReconnectPolicy.DEFAULT
                    .withInitialDelay(Duration.ofMillis(50))
                    .withMaxDelay(Duration.ofMillis(200))
                    .withJitter(0);

    private final List<Server> servers = new ArrayList<>();
    private McpServerAdapter adapter;
    private Client connector;
    private McpClientAdapter client;
    private Disposable subscription;
    private final List<String> regions = new CopyOnWriteArrayList<>();
    private final AtomicInteger lists = new AtomicInteger();
    private volatile boolean stripParams;

    @AfterEach
    void cleanup() throws Exception {
        if (subscription != null) {
            subscription.dispose();
        }
        if (client != null) {
            client.stop();
        }
        if (connector != null) {
            connector.stop();
        }
        for (Server server : servers) {
            server.stop();
        }
        if (adapter != null) {
            adapter.stop();
        }
    }

    /** discover tells the extension, list its types, and poll pages through events. */
    @Test
    void listsAndPolls() throws Exception {
        McpEventsClient events = start();
        Map<String, Object> extension = events.getExtension().block(WAIT);
        assertNotNull(extension);

        List<McpEventType> types = events.list().block(WAIT);
        assertEquals(1, types.size());
        assertEquals(ORDERS, types.get(0).name());
        assertEquals("New orders", types.get(0).description());
        assertTrue(types.get(0).offers(McpEventMode.POLL));

        McpEventPage now = events.poll(ORDERS, null, null, null).block(WAIT);
        assertTrue(now.events().isEmpty());
        adapter.getEvents().emit(ORDERS, Map.of("n", 1));
        adapter.getEvents().emit(ORDERS, Map.of("n", 2));
        McpEventPage first = events.poll(ORDERS, Map.of(), now.cursor(), 1).block(WAIT);
        assertEquals(List.of(Map.of("n", 1)), first.events().stream().map(McpEvent::data).toList());
        assertTrue(first.hasMore());
        assertFalse(first.truncated());
        assertNotNull(first.nextPollMs());
        McpEventPage second = events.poll(ORDERS, null, first.cursor(), null).block(WAIT);
        assertEquals(
                List.of(Map.of("n", 2)), second.events().stream().map(McpEvent::data).toList());
        assertFalse(second.hasMore());

        McpException unknown =
                assertThrows(
                        McpException.class,
                        () -> events.poll("unknown", null, null, null).block(WAIT));
        assertEquals(McpEventErrors.NOT_FOUND, unknown.error().code());
    }

    /** A stream that drops is opened again from its last cursor, losing nothing. */
    @Test
    void aStreamResumesAfterADrop() throws Exception {
        McpEventsClient events = start();
        String cursor = events.poll(ORDERS, null, null, null).block(WAIT).cursor();
        List<String> told = new CopyOnWriteArrayList<>();
        BlockingQueue<McpEventNotice> notices = new LinkedBlockingQueue<>();
        subscription =
                events.stream(ORDERS, null, cursor, AT_ONCE, recorder(told))
                        .subscribe(notices::add, error -> told.add("error " + error));
        assertInstanceOf(McpEventNotice.Active.class, next(notices));
        adapter.getEvents().emit(ORDERS, Map.of("n", 1));
        assertEquals(Map.of("n", 1), event(notices).data());

        // The server goes away, then comes back on the same port.
        int port = servers.get(0).getActualPort();
        servers.get(0).stop();
        adapter.getEvents().emit(ORDERS, Map.of("n", 2));
        serve(port);

        McpEventNotice notice = next(notices);
        while (notice instanceof McpEventNotice.Active
                || notice instanceof McpEventNotice.Heartbeat) {
            notice = next(notices);
        }
        assertEquals(
                Map.of("n", 2),
                assertInstanceOf(McpEventNotice.Event.class, notice).event().data());
        assertEquals("connect 0", told.get(0));
        assertTrue(told.get(1).startsWith("disconnect"), told.toString());
        assertTrue(told.get(2).startsWith("connect "), told.toString());
    }

    /** Arguments annotated x-mcp-header are mirrored into Mcp-Param headers, as SEP-3415 says. */
    @Test
    void mirrorsAnnotatedArgumentsIntoHeaders() throws Exception {
        McpEventsClient events = start();
        adapter.getEvents()
                .put(
                        McpEventType.of(
                                "order.shipped",
                                "Shipped orders",
                                Map.of(
                                        "type",
                                        "object",
                                        "properties",
                                        Map.of(
                                                "region",
                                                Map.of(
                                                        "type",
                                                        "string",
                                                        "x-mcp-header",
                                                        "Region"))),
                                null,
                                null));
        adapter.getEvents()
                .put(
                        McpEventType.of(
                                "order.invalid",
                                "Invalid annotation",
                                Map.of(
                                        "type",
                                        "object",
                                        "properties",
                                        Map.of(
                                                "region",
                                                Map.of(
                                                        "type",
                                                        "string",
                                                        "x-mcp-header",
                                                        "Bad Name"))),
                                null,
                                null));

        // Listed first on demand: the annotations are known for the poll.
        events.poll("order.shipped", Map.of("region", "eu-west"), null, null).block(WAIT);
        assertEquals(List.of("eu-west"), regions);
        List<String> names = events.list().block(WAIT).stream().map(McpEventType::name).toList();
        assertTrue(names.contains("order.shipped"), names.toString());
        assertFalse(names.contains("order.invalid"), names.toString());
    }

    /** The Mcp-Param headers the client mirrors pass the server's checks on every events method. */
    @Test
    void mirroredHeadersPassTheServersChecks() throws Exception {
        BlockingQueue<McpWebhookReceiver.Received> received = new LinkedBlockingQueue<>();
        McpWebhookReceiver receiver = new McpWebhookReceiver(null, received::add);
        receiver.register(SECRET);
        Server hook = new Server(new Context(), Protocol.HTTP, 0, receiver);
        servers.add(hook);
        hook.start();
        URI url = URI.create("http://127.0.0.1:" + hook.getActualPort() + "/hook");
        McpEventsClient events = start(url);
        adapter.getEvents()
                .put(
                        McpEventType.of(
                                "order.shipped",
                                "Shipped orders",
                                Map.of(
                                        "type",
                                        "object",
                                        "properties",
                                        Map.of(
                                                "region",
                                                Map.of("type", "string", "x-mcp-header", "Region"),
                                                "priority",
                                                Map.of(
                                                        "type",
                                                        "integer",
                                                        "x-mcp-header",
                                                        "Priority"))),
                                null,
                                null));
        Map<String, Object> arguments = Map.of("region", "eu-west", "priority", 2);

        String cursor = events.poll("order.shipped", arguments, null, null).block(WAIT).cursor();
        BlockingQueue<McpEventNotice> notices = new LinkedBlockingQueue<>();
        subscription =
                events.stream(
                                "order.shipped",
                                arguments,
                                cursor,
                                AT_ONCE,
                                recorder(new CopyOnWriteArrayList<>()))
                        .subscribe(notices::add);
        assertInstanceOf(McpEventNotice.Active.class, next(notices));
        McpWebhookRegistration registration =
                events.subscribe("order.shipped", arguments, url, SECRET, null, Duration.ofHours(1))
                        .block(WAIT);
        assertNotNull(registration.id());
        events.unsubscribe("order.shipped", arguments, url).block(WAIT);
        assertTrue(
                regions.size() >= 4 && regions.stream().allMatch("eu-west"::equals),
                regions.toString());
    }

    /**
     * A HeaderMismatch on a type whose annotations changed since they were listed makes the client
     * list the types again and retry once, on requests and on streams; a second mismatch fails.
     */
    @Test
    void aHeaderMismatchListsAgainAndRetriesOnce() throws Exception {
        McpEventsClient events = start();
        events.list().block(WAIT);

        // The type gains an annotation the client hasn't listed: its first headers don't match.
        adapter.getEvents().put(annotated(Map.of("region", "Region")));
        int listed = lists.get();
        assertTrue(
                events.poll(ORDERS, Map.of("region", "eu"), null, null)
                        .block(WAIT)
                        .events()
                        .isEmpty());
        assertEquals(listed + 1, lists.get());
        assertEquals(List.of("eu"), regions);

        adapter.getEvents().put(annotated(Map.of("region", "Region", "zone", "Zone")));
        listed = lists.get();
        BlockingQueue<McpEventNotice> notices = new LinkedBlockingQueue<>();
        subscription =
                events.stream(
                                ORDERS,
                                Map.of("region", "eu", "zone", "z1"),
                                null,
                                AT_ONCE,
                                recorder(new CopyOnWriteArrayList<>()))
                        .subscribe(notices::add);
        assertInstanceOf(McpEventNotice.Active.class, next(notices));
        assertEquals(listed + 1, lists.get());

        // Headers that never match: listed again once, then the mismatch reaches the caller.
        subscription.dispose();
        subscription = null;
        stripParams = true;
        listed = lists.get();
        McpException mismatch =
                assertThrows(
                        McpException.class,
                        () -> events.poll(ORDERS, Map.of("region", "eu"), null, null).block(WAIT));
        assertEquals(McpEventErrors.HEADER_MISMATCH, mismatch.error().code());
        assertEquals(listed + 1, lists.get());
    }

    /** The orders type, its string arguments annotated with the given header names. */
    private static McpEventType annotated(Map<String, String> headers) {
        Map<String, Object> properties = new LinkedHashMap<>();
        headers.forEach(
                (argument, header) ->
                        properties.put(argument, Map.of("type", "string", "x-mcp-header", header)));
        return McpEventType.of(
                ORDERS,
                "New orders",
                Map.of("type", "object", "properties", properties),
                null,
                null);
    }

    /** Stopping the client adapter ends its streams, which no attempt can reopen. */
    @Test
    void aStreamEndsWhenTheClientStops() throws Exception {
        McpEventsClient events = start();
        List<String> told = new CopyOnWriteArrayList<>();
        BlockingQueue<McpEventNotice> notices = new LinkedBlockingQueue<>();
        BlockingQueue<Throwable> errors = new LinkedBlockingQueue<>();
        subscription =
                events.stream(ORDERS, null, null, ReconnectPolicy.DEFAULT, recorder(told))
                        .subscribe(notices::add, errors::add);
        assertInstanceOf(McpEventNotice.Active.class, next(notices));

        client.stop();
        Throwable error = errors.poll(WAIT.toMillis(), TimeUnit.MILLISECONDS);
        assertNotNull(error, "the stream did not end");
        assertEquals("The MCP client is stopped", error.getMessage());
        assertEquals("give up IOException", told.get(told.size() - 1));
    }

    /** A refused stream isn't retried. */
    @Test
    void aRefusedStreamFails() throws Exception {
        McpEventsClient events = start();
        List<String> told = new CopyOnWriteArrayList<>();
        McpException refused =
                assertThrows(
                        McpException.class,
                        () ->
                                events.stream("unknown", null, null, AT_ONCE, recorder(told))
                                        .blockLast(WAIT));
        assertEquals(McpEventErrors.NOT_FOUND, refused.error().code());
        assertEquals(List.of("give up McpException"), told);
    }

    /** A webhook subscription is verified and delivered to a receiver, then ended. */
    @Test
    void subscribesAWebhookReceiver() throws Exception {
        BlockingQueue<McpWebhookReceiver.Received> received = new LinkedBlockingQueue<>();
        McpWebhookReceiver receiver = new McpWebhookReceiver(null, received::add);
        receiver.register(SECRET);
        Server hook = new Server(new Context(), Protocol.HTTP, 0, receiver);
        servers.add(hook);
        hook.start();
        URI url = URI.create("http://127.0.0.1:" + hook.getActualPort() + "/hook");
        McpEventsClient events = start(url);

        McpWebhookRegistration registration =
                events.subscribe(ORDERS, null, url, SECRET, null, Duration.ofHours(1)).block(WAIT);
        assertNotNull(registration.id());
        assertNotNull(registration.refreshBefore());
        assertFalse(registration.truncated());

        adapter.getEvents().emit(ORDERS, Map.of("n", 1));
        McpWebhookReceiver.Received got = received.poll(WAIT.toMillis(), TimeUnit.MILLISECONDS);
        assertNotNull(got, "no delivery");
        assertNull(got.type());
        assertEquals(registration.id(), got.subscriptionId());
        assertEquals(Map.of("n", 1), got.body().get("data"));

        McpWebhookRegistration refreshed =
                events.subscribe(ORDERS, null, url, SECRET, null, null).block(WAIT);
        assertEquals(registration.id(), refreshed.id());
        assertNotNull(refreshed.deliveryStatus());

        events.unsubscribe(ORDERS, null, url).block(WAIT);
        receiver.forget(registration.id());
        McpException gone =
                assertThrows(
                        McpException.class,
                        () -> events.unsubscribe(ORDERS, null, url).block(WAIT));
        assertEquals(McpEventErrors.NOT_FOUND, gone.error().code());
    }

    /** There is no events client before the adapter starts. */
    @Test
    void theClientNeedsTheModernRevision() {
        McpClientAdapter idle =
                new McpClientAdapter(new Client(Protocol.HTTP), "http://localhost/");
        assertThrows(IllegalStateException.class, idle::getEventsClient);
    }

    // ---------------------------------------------------------------- helpers

    private McpEventsClient start() throws Exception {
        return start(null);
    }

    private McpEventsClient start(URI callback) throws Exception {
        adapter = new McpServerAdapter();
        if (callback != null) {
            adapter.getEvents().getAllowedCallbackOrigins().add(McpWebhookSender.origin(callback));
        }
        adapter.getEvents().put(McpEventType.of(ORDERS, "New orders", null, null, null));
        adapter.getEvents().setPrincipalResolver(context -> "alice");
        adapter.getEvents().setCheckInterval(Duration.ofMillis(100));
        // The sender's client starts on the first verification: slow on a loaded machine.
        adapter.getEvents().setWebhookTimeout(Duration.ofSeconds(30));
        adapter.start();
        Server server = serve(0);
        Context cc = new Context();
        cc.getParameters().set("followRedirects", "false");
        connector = new Client(cc, Protocol.HTTP);
        connector.start();
        client =
                new McpClientAdapter(
                        connector, "http://localhost:" + server.getActualPort() + "/mcp");
        client.setProtocolVersion(McpProtocol.MODERN_VERSION);
        client.start();
        return client.getEventsClient();
    }

    private Server serve(int port) throws Exception {
        Filter recorder =
                new Filter() {
                    @Override
                    protected int beforeHandle(Request request, Response response) {
                        if ("events/list"
                                .equals(request.getHeaders().getFirstValue("Mcp-Method", true))) {
                            lists.incrementAndGet();
                        }
                        if (stripParams) {
                            request.getHeaders().removeAll("Mcp-Param-Region", true);
                        }
                        String region =
                                request.getHeaders().getFirstValue("Mcp-Param-Region", true);
                        if (region != null) {
                            regions.add(region);
                        }
                        return CONTINUE;
                    }
                };
        recorder.setNext(adapter);
        Server server = new Server(new Context(), Protocol.HTTP, port, recorder);
        servers.add(server);
        server.start();
        return server;
    }

    private static McpEventNotice next(BlockingQueue<McpEventNotice> notices) throws Exception {
        McpEventNotice notice = notices.poll(WAIT.toMillis(), TimeUnit.MILLISECONDS);
        assertNotNull(notice, "no notice arrived");
        return notice;
    }

    private static McpEvent event(BlockingQueue<McpEventNotice> notices) throws Exception {
        McpEventNotice notice = next(notices);
        return assertInstanceOf(McpEventNotice.Event.class, notice, notice.toString()).event();
    }

    private static ReconnectListener recorder(List<String> told) {
        return new ReconnectListener() {
            @Override
            public void onConnect(int attempt) {
                told.add("connect " + attempt);
            }

            @Override
            public void onDisconnect(Throwable cause) {
                told.add(
                        "disconnect "
                                + (cause == null ? "null" : cause.getClass().getSimpleName()));
            }

            @Override
            public void onGiveUp(Throwable cause) {
                told.add("give up " + (cause == null ? "null" : cause.getClass().getSimpleName()));
            }
        };
    }
}
