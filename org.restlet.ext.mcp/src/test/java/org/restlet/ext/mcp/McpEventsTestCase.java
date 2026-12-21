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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.McpSchema.MetaKeys;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.ext.mcp.internal.McpModernExchange;
import org.restlet.representation.EventStreamReader;
import org.restlet.representation.StringRepresentation;
import org.restlet.security.User;
import reactor.core.publisher.Mono;

/**
 * The MCP Events extension (SEP-3415) of {@link McpServerAdapter}: advertisement, {@code
 * events/list}, {@code events/poll}, {@code events/stream}, and the checks of {@code
 * events/subscribe} and {@code events/unsubscribe}, answered in process.
 */
class McpEventsTestCase {
    private static final McpJsonMapper MAPPER = McpJsonDefaults.getMapper();
    private static final String MODERN = McpProtocol.MODERN_VERSION;
    private static final String ORDERS = "order.created";
    private static final String SECRET = "whsec_MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw";
    private static final Map<String, Object> REGION =
            Map.of(
                    "type",
                    "object",
                    "properties",
                    Map.of("region", Map.of("type", "string")),
                    "required",
                    List.of("region"));

    private final List<McpServerAdapter> adapters = new ArrayList<>();

    @AfterEach
    void cleanup() throws Exception {
        for (McpServerAdapter adapter : adapters) {
            adapter.stop();
        }
    }

    /** The extension is advertised in server/discover once events are configured. */
    @Test
    void discoverAdvertisesTheExtension() throws Exception {
        McpServerAdapter adapter = adapter();
        adapter.getEvents().setListChanged(true);
        adapter.getEvents().put(McpEventType.of(ORDERS, "New orders"));
        adapter.start();

        Map<?, ?> extensions = extensions(adapter);
        assertEquals(Map.of("listChanged", true), extensions.get(McpEvents.EXTENSION_ID));
    }

    /** Without list_changed, the default, the extension settings are empty. */
    @Test
    void discoverOmitsListChangedWhenOff() throws Exception {
        McpServerAdapter adapter = adapter();
        adapter.getEvents().put(McpEventType.of(ORDERS, "New orders"));
        adapter.start();

        assertEquals(Map.of(), extensions(adapter).get(McpEvents.EXTENSION_ID));
    }

    /** An adapter that never asked for events doesn't advertise them. */
    @Test
    void noEventsNoAdvertisement() throws Exception {
        McpServerAdapter adapter = adapter();
        adapter.start();

        Map<String, Object> discover = result(call(adapter, "server/discover", Map.of(), null));
        Map<?, ?> capabilities = (Map<?, ?>) discover.get("capabilities");
        assertFalse(
                capabilities.get("extensions") instanceof Map<?, ?> extensions
                        && extensions.containsKey(McpEvents.EXTENSION_ID),
                discover.toString());
        assertEquals(-32601, code(call(adapter, "events/list", Map.of(), null)));
    }

    /** events/list describes each type, with webhook only for an authenticated principal. */
    @Test
    void listDescribesTypes() throws Exception {
        McpServerAdapter adapter = adapter();
        adapter.getEvents()
                .put(
                        McpEventType.of(
                                        ORDERS,
                                        "New orders",
                                        REGION,
                                        Map.of("type", "object"),
                                        Set.of(McpEventMode.POLL, McpEventMode.WEBHOOK))
                                .withMeta(Map.of("k", "v")));
        adapter.getEvents()
                .put(
                        McpEventType.of(
                                "webhook.only", null, null, null, Set.of(McpEventMode.WEBHOOK)));
        adapter.start();

        List<?> anonymous =
                (List<?>) result(call(adapter, "events/list", Map.of(), null)).get("events");
        assertEquals(1, anonymous.size(), anonymous.toString());
        Map<?, ?> descriptor = (Map<?, ?>) anonymous.get(0);
        assertEquals(ORDERS, descriptor.get("name"));
        assertEquals("New orders", descriptor.get("description"));
        assertEquals(List.of("poll"), descriptor.get("delivery"));
        assertEquals(REGION, descriptor.get("inputSchema"));
        assertEquals(Map.of("type", "object"), descriptor.get("payloadSchema"));
        assertEquals(Map.of("k", "v"), descriptor.get("_meta"));

        List<?> authenticated =
                (List<?>)
                        result(adapter.handle(as("alice", request("events/list", Map.of(), null))))
                                .get("events");
        assertEquals(2, authenticated.size(), authenticated.toString());
        assertEquals(
                List.of("poll", "webhook"), ((Map<?, ?>) authenticated.get(0)).get("delivery"));
    }

    /** events/list isn't paginated: a cursor is invalid. */
    @Test
    void listRejectsACursor() throws Exception {
        McpServerAdapter adapter = eventsAdapter();

        assertEquals(-32602, code(call(adapter, "events/list", Map.of("cursor", "x"), null)));
    }

    /** A first poll without cursor returns the head and no events; the next replays. */
    @Test
    void pollBootstrapsThenReplays() throws Exception {
        McpServerAdapter adapter = eventsAdapter();

        Map<String, Object> first = poll(adapter, null, Map.of());
        assertEquals(List.of(), first.get("events"));
        assertEquals(false, first.get("truncated"));
        assertEquals(false, first.get("hasMore"));
        assertEquals(30_000, ((Number) first.get("nextPollMs")).intValue());
        assertEquals("complete", first.get("resultType"));
        String cursor = (String) first.get("cursor");
        assertNotNull(cursor);

        for (int i = 0; i < 3; i++) {
            adapter.getEvents().emit(ORDERS, Map.of("n", i));
        }
        Map<String, Object> second = poll(adapter, cursor, Map.of());
        List<?> events = (List<?>) second.get("events");
        assertEquals(3, events.size(), second.toString());
        Map<?, ?> event = (Map<?, ?>) events.get(0);
        assertEquals(Set.of("eventId", "name", "timestamp", "data"), event.keySet());
        assertEquals(ORDERS, event.get("name"));
        assertEquals(Map.of("n", 0), event.get("data"));
        Instant.parse((String) event.get("timestamp"));
        assertEquals(false, second.get("truncated"));
        assertEquals(false, second.get("hasMore"));

        Map<String, Object> third = poll(adapter, (String) second.get("cursor"), Map.of());
        assertEquals(List.of(), third.get("events"));
        assertEquals(second.get("cursor"), third.get("cursor"));
    }

    /** maxEvents bounds a page, hasMore says more are waiting. */
    @Test
    void pollPagesWithMaxEvents() throws Exception {
        McpServerAdapter adapter = eventsAdapter();
        String cursor = (String) poll(adapter, null, Map.of()).get("cursor");
        for (int i = 0; i < 5; i++) {
            adapter.getEvents().emit(ORDERS, Map.of("n", i));
        }

        List<Object> seen = new ArrayList<>();
        Map<String, Object> page;
        do {
            page = poll(adapter, cursor, Map.of("maxEvents", 2));
            List<?> events = (List<?>) page.get("events");
            assertTrue(events.size() <= 2, page.toString());
            for (Object event : events) {
                seen.add(((Map<?, ?>) event).get("data"));
            }
            cursor = (String) page.get("cursor");
        } while (Boolean.TRUE.equals(page.get("hasMore")));
        assertEquals(
                List.of(
                        Map.of("n", 0),
                        Map.of("n", 1),
                        Map.of("n", 2),
                        Map.of("n", 3),
                        Map.of("n", 4)),
                seen);
    }

    /** A cursor the buffer doesn't know replays what is held, marked truncated. */
    @Test
    void pollFromAnUnknownCursorIsTruncated() throws Exception {
        McpServerAdapter adapter = eventsAdapter();
        adapter.getEvents().emit(ORDERS, Map.of("n", 1));

        Map<String, Object> page = poll(adapter, "e00000000.0", Map.of());
        assertEquals(true, page.get("truncated"));
        assertEquals(1, ((List<?>) page.get("events")).size(), page.toString());
    }

    /** Events evicted past the buffer's capacity are a gap. */
    @Test
    void pollAfterEvictionIsTruncated() throws Exception {
        McpServerAdapter adapter = adapter();
        McpEventBuffer buffer = new McpEventBuffer(Duration.ofMinutes(1), 2);
        adapter.getEvents().setSource(buffer);
        adapter.getEvents().put(McpEventType.of(ORDERS, "New orders"));
        adapter.start();
        String cursor = (String) poll(adapter, null, Map.of()).get("cursor");
        for (int i = 0; i < 5; i++) {
            buffer.append(ORDERS, Map.of("n", i));
        }

        Map<String, Object> page = poll(adapter, cursor, Map.of());
        assertEquals(true, page.get("truncated"));
        assertEquals(2, ((List<?>) page.get("events")).size(), page.toString());
    }

    /** maxAgeMs skips older events, marked truncated. */
    @Test
    void pollHonoursMaxAge() throws Exception {
        McpServerAdapter adapter = eventsAdapter();
        String cursor = (String) poll(adapter, null, Map.of()).get("cursor");
        adapter.getEvents()
                .emit(
                        ORDERS,
                        McpEvent.of(
                                "old", Instant.now().minus(Duration.ofHours(1)), Map.of("n", 0)));
        adapter.getEvents().emit(ORDERS, Map.of("n", 1));

        Map<String, Object> page = poll(adapter, cursor, Map.of("maxAgeMs", 60_000));
        List<?> events = (List<?>) page.get("events");
        assertEquals(1, events.size(), page.toString());
        assertEquals(Map.of("n", 1), ((Map<?, ?>) events.get(0)).get("data"));
        assertEquals(true, page.get("truncated"));
    }

    /** A type's filter shapes or drops events per subscriber. */
    @Test
    void pollAppliesTheFilter() throws Exception {
        McpServerAdapter adapter = adapter();
        adapter.getEvents()
                .put(
                        McpEventType.of(ORDERS, "New orders", REGION, null, null)
                                .withFilter(
                                        (event, args, ctx) ->
                                                args.get("region")
                                                                .equals(event.data().get("region"))
                                                        ? event
                                                        : null));
        adapter.start();
        Map<String, Object> eu = Map.of("arguments", Map.of("region", "eu"));
        String cursor = (String) poll(adapter, null, eu).get("cursor");
        adapter.getEvents().emit(ORDERS, Map.of("region", "us"));
        adapter.getEvents().emit(ORDERS, Map.of("region", "eu"));

        List<?> events = (List<?>) poll(adapter, cursor, eu).get("events");
        assertEquals(1, events.size(), events.toString());
        assertEquals(Map.of("region", "eu"), ((Map<?, ?>) events.get(0)).get("data"));
    }

    /** The request errors of events/poll. */
    @Test
    void pollErrors() throws Exception {
        McpServerAdapter adapter = adapter();
        adapter.getEvents()
                .put(
                        McpEventType.of(
                                ORDERS, "New orders", REGION, null, Set.of(McpEventMode.POLL)));
        adapter.getEvents()
                .put(McpEventType.of("pushed", null, null, null, Set.of(McpEventMode.PUSH)));
        adapter.start();

        Response unknown = call(adapter, "events/poll", Map.of("name", "nope"), "nope");
        assertEquals(McpEventErrors.NOT_FOUND, code(unknown));
        assertEquals(Map.of("kind", "event"), errorData(unknown));

        assertEquals(-32602, code(call(adapter, "events/poll", Map.of(), null)));
        assertEquals(
                -32602,
                code(
                        call(
                                adapter,
                                "events/poll",
                                Map.of("name", ORDERS, "arguments", Map.of("region", 3)),
                                ORDERS)));
        assertEquals(
                -32602,
                code(
                        call(
                                adapter,
                                "events/poll",
                                Map.of(
                                        "name",
                                        ORDERS,
                                        "arguments",
                                        Map.of("region", "eu"),
                                        "maxEvents",
                                        -1),
                                ORDERS)));

        Response push = call(adapter, "events/poll", Map.of("name", "pushed"), "pushed");
        assertEquals(McpEventErrors.UNSUPPORTED, code(push));
        assertEquals(Map.of("feature", "deliveryMode", "value", "poll"), errorData(push));
    }

    /** The Mcp-Name header must be present and match the event name. */
    @Test
    void theMcpNameHeaderIsChecked() throws Exception {
        McpServerAdapter adapter = eventsAdapter();

        Response missing = call(adapter, "events/poll", Map.of("name", ORDERS), null);
        assertEquals(400, missing.getStatus().getCode());
        assertEquals(-32020, code(missing));

        Response mismatched = call(adapter, "events/poll", Map.of("name", ORDERS), "other");
        assertEquals(400, mismatched.getStatus().getCode());
        assertEquals(-32020, code(mismatched));
    }

    /**
     * The Mcp-Param headers of the arguments a type annotates with x-mcp-header must be present and
     * match, on every events method naming the type.
     */
    @Test
    void theMcpParamHeadersAreChecked() throws Exception {
        McpServerAdapter adapter = adapter();
        adapter.getEvents()
                .put(
                        McpEventType.of(
                                ORDERS,
                                "New orders",
                                Map.of(
                                        "type",
                                        "object",
                                        "properties",
                                        Map.of(
                                                "region",
                                                Map.of("type", "string", "x-mcp-header", "Region"),
                                                "limit",
                                                Map.of(
                                                        "type",
                                                        "integer",
                                                        "x-mcp-header",
                                                        "Limit"))),
                                null,
                                null));
        adapter.start();
        Map<String, Object> eu = Map.of("name", ORDERS, "arguments", Map.of("region", "eu"));

        assertEquals(
                List.of(),
                result(call(adapter, "events/poll", eu, ORDERS, Map.of("Region", "eu")))
                        .get("events"));
        assertEquals(
                List.of(),
                result(
                                call(
                                        adapter,
                                        "events/poll",
                                        Map.of(
                                                "name",
                                                ORDERS,
                                                "arguments",
                                                Map.of("region", "eu", "limit", 5)),
                                        ORDERS,
                                        Map.of("Region", "eu", "Limit", "5.0")))
                        .get("events"));

        assertHeaderMismatch(call(adapter, "events/poll", eu, ORDERS, Map.of()));
        assertHeaderMismatch(call(adapter, "events/poll", eu, ORDERS, Map.of("Region", "us")));
        assertHeaderMismatch(
                call(adapter, "events/poll", eu, ORDERS, Map.of("Region", "eu", "Limit", "5")));
        assertHeaderMismatch(
                call(
                        adapter,
                        "events/poll",
                        Map.of("name", ORDERS, "arguments", Map.of("region", Map.of())),
                        ORDERS,
                        Map.of("Region", "eu")));
        assertHeaderMismatch(call(adapter, "events/stream", eu, ORDERS, Map.of("Region", "us")));
        Map<String, Object> subscribe = webhook("https://example.com/h");
        subscribe.put("arguments", Map.of("region", "eu"));
        assertHeaderMismatch(
                adapter.handle(as("alice", request("events/subscribe", subscribe, ORDERS))));
        Map<String, Object> unsubscribe = new LinkedHashMap<>(eu);
        unsubscribe.put("delivery", Map.of("url", "https://example.com/h"));
        assertHeaderMismatch(
                adapter.handle(as("alice", request("events/unsubscribe", unsubscribe, ORDERS))));
        Response unknown =
                adapter.handle(
                        as(
                                "alice",
                                request(
                                        "events/unsubscribe",
                                        unsubscribe,
                                        ORDERS,
                                        Map.of("Region", "eu"))));
        assertEquals(Map.of("kind", "subscription"), errorData(unknown));

        // Arguments that aren't an object are invalid params, whatever the headers.
        assertEquals(
                -32602,
                code(
                        call(
                                adapter,
                                "events/poll",
                                Map.of("name", ORDERS, "arguments", List.of()),
                                ORDERS,
                                Map.of("Region", "eu"))));

        // Over stdio, there are no headers to check.
        Request stdio = request("events/poll", eu, null);
        stdio.getAttributes().put(McpModernExchange.STDIO_ATTRIBUTE, true);
        assertEquals(List.of(), result(adapter.handle(stdio)).get("events"));
    }

    /** Annotations violating the transport's constraints are logged and not enforced. */
    @Test
    void invalidParamAnnotationsAreNotEnforced() throws Exception {
        McpServerAdapter adapter = adapter();
        adapter.getEvents()
                .put(
                        McpEventType.of(
                                ORDERS,
                                "New orders",
                                Map.of(
                                        "type",
                                        "object",
                                        "properties",
                                        Map.of(
                                                "score",
                                                Map.of("type", "number", "x-mcp-header", "Score"))),
                                null,
                                null));
        adapter.start();

        assertEquals(
                List.of(),
                result(
                                call(
                                        adapter,
                                        "events/poll",
                                        Map.of("name", ORDERS, "arguments", Map.of("score", 1.5)),
                                        ORDERS))
                        .get("events"));
    }

    private static void assertHeaderMismatch(Response response) throws Exception {
        assertEquals(400, response.getStatus().getCode(), () -> safeBody(response));
        assertEquals(McpEventErrors.HEADER_MISMATCH, code(response));
    }

    private static String safeBody(Response response) {
        try {
            return body(response);
        } catch (Exception e) {
            return e.toString();
        }
    }

    /** An authorizer refusing a subscription answers Forbidden. */
    @Test
    void anAuthorizerCanRefuse() throws Exception {
        McpServerAdapter adapter = adapter();
        adapter.getEvents().put(McpEventType.of(ORDERS, "New orders"));
        adapter.getEvents().setAuthorizer((type, args, ctx) -> Mono.just(ctx.principal() != null));
        adapter.start();

        assertEquals(
                McpEventErrors.FORBIDDEN,
                code(call(adapter, "events/poll", Map.of("name", ORDERS), ORDERS)));
        assertNotNull(
                result(
                                adapter.handle(
                                        as(
                                                "alice",
                                                request(
                                                        "events/poll",
                                                        Map.of("name", ORDERS),
                                                        ORDERS))))
                        .get("cursor"));
    }

    /**
     * A stream is confirmed by active, delivers events with their cursors, tagged with the request
     * id, and ends with terminated once its type is removed.
     */
    @Test
    void streamDeliversEventsUntilTheTypeIsRemoved() throws Exception {
        McpServerAdapter adapter = eventsAdapter();
        String cursor = (String) poll(adapter, null, Map.of()).get("cursor");
        adapter.getEvents().emit(ORDERS, Map.of("n", 0));

        EventStreamReader reader = stream(adapter, Map.of("cursor", cursor));
        Map<String, Object> active = McpListenNotificationsTestCase.next(reader);
        assertEquals("notifications/events/active", active.get("method"), active.toString());
        Map<?, ?> params = (Map<?, ?>) active.get("params");
        assertEquals(false, params.get("truncated"));
        // Confirmed at the cursor given, before the replayed event: resuming from it replays it.
        assertEquals(cursor, params.get("cursor"));
        assertEquals(30_000, ((Number) params.get("heartbeatMs")).intValue());
        assertEquals(
                1,
                ((Number) ((Map<?, ?>) params.get("_meta")).get(McpEvents.SUBSCRIPTION_ID_META))
                        .intValue());

        Map<?, ?> replayed = event(McpListenNotificationsTestCase.next(reader));
        assertEquals(Map.of("n", 0), replayed.get("data"));
        assertNotNull(replayed.get("cursor"));

        adapter.getEvents().emit(ORDERS, Map.of("n", 1));
        Map<?, ?> live = event(McpListenNotificationsTestCase.next(reader));
        assertEquals(Map.of("n", 1), live.get("data"));

        adapter.getEvents().remove(ORDERS);
        Map<String, Object> terminated = McpListenNotificationsTestCase.next(reader);
        assertEquals("notifications/events/terminated", terminated.get("method"));
        Map<?, ?> error = (Map<?, ?>) ((Map<?, ?>) terminated.get("params")).get("error");
        assertEquals(McpEventErrors.NOT_FOUND, ((Number) error.get("code")).intValue());

        Map<String, Object> end = McpListenNotificationsTestCase.next(reader);
        Map<?, ?> result = (Map<?, ?>) end.get("result");
        assertEquals("complete", result.get("resultType"), end.toString());
        assertEquals(
                1,
                ((Number) ((Map<?, ?>) result.get("_meta")).get(McpEvents.SUBSCRIPTION_ID_META))
                        .intValue());
    }

    /** A stream opened without a cursor starts from now. */
    @Test
    void streamWithoutCursorStartsFromNow() throws Exception {
        McpServerAdapter adapter = eventsAdapter();
        adapter.getEvents().emit(ORDERS, Map.of("n", "past"));

        EventStreamReader reader = stream(adapter, Map.of());
        Map<?, ?> active = (Map<?, ?>) McpListenNotificationsTestCase.next(reader).get("params");
        assertNotNull(active.get("cursor"));
        assertEquals(false, active.get("truncated"));
        adapter.getEvents().emit(ORDERS, Map.of("n", "now"));
        assertEquals(
                Map.of("n", "now"), event(McpListenNotificationsTestCase.next(reader)).get("data"));
    }

    /** A quiet stream sends heartbeats with its cursor, at the interval granted. */
    @Test
    void streamSendsHeartbeats() throws Exception {
        McpServerAdapter adapter = adapter();
        adapter.getEvents().setHeartbeat(Duration.ofSeconds(30), Duration.ofSeconds(1));
        adapter.getEvents().put(McpEventType.of(ORDERS, "New orders"));
        adapter.start();

        EventStreamReader reader = stream(adapter, Map.of("heartbeatMs", 10));
        Map<?, ?> active = (Map<?, ?>) McpListenNotificationsTestCase.next(reader).get("params");
        assertEquals(1000, ((Number) active.get("heartbeatMs")).intValue());
        Map<String, Object> heartbeat = McpListenNotificationsTestCase.next(reader);
        assertEquals("notifications/events/heartbeat", heartbeat.get("method"));
        assertEquals(active.get("cursor"), ((Map<?, ?>) heartbeat.get("params")).get("cursor"));
    }

    /** Thousands of events reach a stream in order, none dropped. */
    @Test
    void streamDropsNothing() throws Exception {
        McpServerAdapter adapter = adapter();
        McpEventBuffer buffer = new McpEventBuffer(Duration.ofMinutes(10), 10_000);
        adapter.getEvents().setSource(buffer);
        adapter.getEvents().put(McpEventType.of(ORDERS, "New orders"));
        adapter.start();
        String cursor = (String) poll(adapter, null, Map.of()).get("cursor");
        int count = 3_000;
        for (int i = 0; i < count; i++) {
            buffer.append(ORDERS, Map.of("n", i));
        }

        EventStreamReader reader = stream(adapter, Map.of("cursor", cursor));
        assertEquals(
                "notifications/events/active",
                McpListenNotificationsTestCase.next(reader).get("method"));
        for (int i = 0; i < count; i++) {
            Map<?, ?> data =
                    (Map<?, ?>) event(McpListenNotificationsTestCase.next(reader)).get("data");
            assertEquals(i, ((Number) data.get("n")).intValue());
        }
    }

    /** A stream resumed past the buffer is confirmed as truncated. */
    @Test
    void streamResumedPastTheBufferIsTruncated() throws Exception {
        McpServerAdapter adapter = adapter();
        McpEventBuffer buffer = new McpEventBuffer(Duration.ofMinutes(1), 2);
        adapter.getEvents().setSource(buffer);
        adapter.getEvents().put(McpEventType.of(ORDERS, "New orders"));
        adapter.start();
        String cursor = (String) poll(adapter, null, Map.of()).get("cursor");
        for (int i = 0; i < 5; i++) {
            buffer.append(ORDERS, Map.of("n", i));
        }

        EventStreamReader reader = stream(adapter, Map.of("cursor", cursor));
        Map<?, ?> active = (Map<?, ?>) McpListenNotificationsTestCase.next(reader).get("params");
        assertEquals(true, active.get("truncated"));
        assertEquals(
                Map.of("n", 3), event(McpListenNotificationsTestCase.next(reader)).get("data"));
        // The fresh cursor of the gap resumes at the first event after it.
        List<?> resumed =
                (List<?>) poll(adapter, (String) active.get("cursor"), Map.of()).get("events");
        assertEquals(Map.of("n", 3), ((Map<?, ?>) resumed.get(0)).get("data"));
    }

    /** A gap while streaming is told by a fresh active, with the cursor the next events follow. */
    @Test
    void aGapWhileStreamingIsAFreshActive() throws Exception {
        McpServerAdapter adapter = adapter();
        McpEventBuffer buffer = new McpEventBuffer(Duration.ofMinutes(1), 2);
        adapter.getEvents().setSource(buffer);
        adapter.getEvents().setCheckInterval(Duration.ofHours(1));
        adapter.getEvents().put(McpEventType.of(ORDERS, "New orders"));
        adapter.start();
        EventStreamReader reader = stream(adapter, Map.of());
        McpListenNotificationsTestCase.next(reader);

        for (int i = 0; i < 5; i++) {
            buffer.append(ORDERS, Map.of("n", i));
        }
        adapter.getEvents().signal(ORDERS);
        Map<String, Object> gap = McpListenNotificationsTestCase.next(reader);
        assertEquals("notifications/events/active", gap.get("method"), gap.toString());
        Map<?, ?> params = (Map<?, ?>) gap.get("params");
        assertEquals(true, params.get("truncated"));
        assertEquals(30_000, ((Number) params.get("heartbeatMs")).intValue());
        assertEquals(
                Map.of("n", 3), event(McpListenNotificationsTestCase.next(reader)).get("data"));
        List<?> resumed =
                (List<?>) poll(adapter, (String) params.get("cursor"), Map.of()).get("events");
        assertEquals(Map.of("n", 3), ((Map<?, ?>) resumed.get(0)).get("data"));
    }

    /** A source failing with any exception is reported on the stream, which carries on. */
    @Test
    void anUnexpectedSourceFailureIsReportedOnTheStream() throws Exception {
        McpServerAdapter adapter = adapter();
        AtomicBoolean failing = new AtomicBoolean();
        McpEventBuffer buffer = new McpEventBuffer();
        adapter.getEvents()
                .setSource(
                        (type, args, cursor, limit, ctx) -> {
                            if (failing.get()) {
                                throw new IllegalStateException("broken");
                            }
                            return buffer.check(type, args, cursor, limit, ctx);
                        });
        adapter.getEvents().put(McpEventType.of(ORDERS, "New orders"));
        adapter.start();

        EventStreamReader reader = stream(adapter, Map.of());
        McpListenNotificationsTestCase.next(reader);
        failing.set(true);
        adapter.getEvents().signal(ORDERS);
        Map<String, Object> error = McpListenNotificationsTestCase.next(reader);
        assertEquals("notifications/events/error", error.get("method"), error.toString());
        Map<?, ?> detail = (Map<?, ?>) ((Map<?, ?>) error.get("params")).get("error");
        assertEquals(-32603, ((Number) detail.get("code")).intValue());
        assertFalse(detail.toString().contains("broken"), detail.toString());

        failing.set(false);
        buffer.append(ORDERS, Map.of("n", 1));
        adapter.getEvents().signal(ORDERS);
        assertEquals(
                Map.of("n", 1), event(McpListenNotificationsTestCase.next(reader)).get("data"));
    }

    /** A source refusing a stream from the start answers a JSON-RPC error, and opens no stream. */
    @Test
    void aStreamRefusedAtOnceIsAnError() throws Exception {
        McpServerAdapter adapter = adapter();
        adapter.getEvents()
                .setSource(
                        (type, args, cursor, limit, ctx) ->
                                Mono.error(McpEventErrors.forbidden("No access")));
        adapter.getEvents().put(McpEventType.of(ORDERS, "New orders"));
        adapter.start();

        Response response = call(adapter, "events/stream", Map.of("name", ORDERS), ORDERS);
        assertEquals(MediaType.APPLICATION_JSON, response.getEntity().getMediaType());
        assertEquals(McpEventErrors.FORBIDDEN, code(response));
    }

    /** Replacing a type's schema ends its streams with schema_changed. */
    @Test
    void replacingATypeTerminatesItsStreams() throws Exception {
        McpServerAdapter adapter = eventsAdapter();
        EventStreamReader reader = stream(adapter, Map.of());
        McpListenNotificationsTestCase.next(reader);

        adapter.getEvents().replace(McpEventType.of(ORDERS, "New orders", REGION, null, null));
        Map<String, Object> terminated = McpListenNotificationsTestCase.next(reader);
        assertEquals("notifications/events/terminated", terminated.get("method"));
        Map<?, ?> error = (Map<?, ?>) ((Map<?, ?>) terminated.get("params")).get("error");
        assertEquals(McpEventErrors.UNSUPPORTED, ((Number) error.get("code")).intValue());
        assertEquals("schema_changed", ((Map<?, ?>) error.get("data")).get("reason"));
    }

    /** A source failure is reported on the stream, which carries on. */
    @Test
    void aSourceFailureIsReportedOnTheStream() throws Exception {
        McpServerAdapter adapter = adapter();
        AtomicBoolean failing = new AtomicBoolean();
        McpEventBuffer buffer = new McpEventBuffer();
        adapter.getEvents()
                .setSource(
                        (type, args, cursor, limit, ctx) ->
                                failing.get()
                                        ? Mono.error(new McpException(-32603, "down"))
                                        : buffer.check(type, args, cursor, limit, ctx));
        adapter.getEvents().put(McpEventType.of(ORDERS, "New orders"));
        adapter.start();

        EventStreamReader reader = stream(adapter, Map.of());
        McpListenNotificationsTestCase.next(reader);
        failing.set(true);
        adapter.getEvents().signal(ORDERS);
        Map<String, Object> error = McpListenNotificationsTestCase.next(reader);
        assertEquals("notifications/events/error", error.get("method"), error.toString());

        failing.set(false);
        buffer.append(ORDERS, Map.of("n", 1));
        adapter.getEvents().signal(ORDERS);
        assertEquals(
                Map.of("n", 1), event(McpListenNotificationsTestCase.next(reader)).get("data"));
    }

    /** Streams beyond the limit are refused with ResourceExhausted. */
    @Test
    void streamsAreLimited() throws Exception {
        McpServerAdapter adapter = adapter();
        adapter.getEvents().setMaxStreams(1);
        adapter.getEvents().put(McpEventType.of(ORDERS, "New orders"));
        adapter.start();

        EventStreamReader reader = stream(adapter, Map.of());
        McpListenNotificationsTestCase.next(reader);
        Response refused = call(adapter, "events/stream", Map.of("name", ORDERS), ORDERS);
        assertEquals(McpEventErrors.RESOURCE_EXHAUSTED, code(refused));
        assertEquals("streams", errorData(refused).get("limit"));
    }

    /** A burst of streams, slow to open, gets no more than the limit. */
    @Test
    void aBurstOfStreamsIsLimited() throws Exception {
        McpServerAdapter adapter = adapter();
        McpEventBuffer buffer = new McpEventBuffer();
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        adapter.getEvents()
                .setSource(
                        (type, args, cursor, limit, ctx) ->
                                Mono.fromCallable(
                                                () ->
                                                        release.await(
                                                                10,
                                                                java.util.concurrent.TimeUnit
                                                                        .SECONDS))
                                        .then(buffer.check(type, args, cursor, limit, ctx)));
        adapter.getEvents().setMaxStreams(2);
        adapter.getEvents().put(McpEventType.of(ORDERS, "New orders"));
        adapter.start();

        List<java.util.concurrent.CompletableFuture<Response>> calls = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            calls.add(
                    java.util.concurrent.CompletableFuture.supplyAsync(
                            () -> call(adapter, "events/stream", Map.of("name", ORDERS), ORDERS),
                            task -> Thread.ofVirtual().start(task)));
        }
        Thread.sleep(300);
        release.countDown();
        int refused = 0;
        int opened = 0;
        for (var call : calls) {
            Response response = call.get(10, java.util.concurrent.TimeUnit.SECONDS);
            if (MediaType.TEXT_EVENT_STREAM.equals(response.getEntity().getMediaType())) {
                opened++;
            } else {
                assertEquals(McpEventErrors.RESOURCE_EXHAUSTED, code(response));
                refused++;
            }
        }
        assertEquals(2, opened);
        assertEquals(3, refused);
    }

    /** A replace while a stream is opening ends that stream too. */
    @Test
    void aReplaceWhileOpeningEndsTheStream() throws Exception {
        McpServerAdapter adapter = adapter();
        McpEventBuffer buffer = new McpEventBuffer();
        java.util.concurrent.CountDownLatch reading = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        AtomicBoolean first = new AtomicBoolean(true);
        adapter.getEvents()
                .setSource(
                        (type, args, cursor, limit, ctx) ->
                                Mono.fromCallable(
                                                () -> {
                                                    if (first.getAndSet(false)) {
                                                        reading.countDown();
                                                        release.await(
                                                                10,
                                                                java.util.concurrent.TimeUnit
                                                                        .SECONDS);
                                                    }
                                                    return true;
                                                })
                                        .then(buffer.check(type, args, cursor, limit, ctx)));
        adapter.getEvents().put(McpEventType.of(ORDERS, "New orders"));
        adapter.start();

        var opening =
                java.util.concurrent.CompletableFuture.supplyAsync(
                        () -> call(adapter, "events/stream", Map.of("name", ORDERS), ORDERS),
                        task -> Thread.ofVirtual().start(task));
        assertTrue(reading.await(10, java.util.concurrent.TimeUnit.SECONDS));
        adapter.getEvents().replace(McpEventType.of(ORDERS, "New orders", REGION, null, null));
        release.countDown();

        EventStreamReader reader =
                McpListenNotificationsTestCase.reader(
                        opening.get(10, java.util.concurrent.TimeUnit.SECONDS));
        assertEquals(
                "notifications/events/active",
                McpListenNotificationsTestCase.next(reader).get("method"));
        Map<String, Object> terminated = McpListenNotificationsTestCase.next(reader);
        assertEquals("notifications/events/terminated", terminated.get("method"));
        Map<?, ?> error = (Map<?, ?>) ((Map<?, ?>) terminated.get("params")).get("error");
        assertEquals("schema_changed", ((Map<?, ?>) error.get("data")).get("reason"));
    }

    /** A remove and put back while a stream is opening ends that stream too. */
    @Test
    void aRemoveWhileOpeningEndsTheStream() throws Exception {
        McpServerAdapter adapter = adapter();
        McpEventBuffer buffer = new McpEventBuffer();
        java.util.concurrent.CountDownLatch reading = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        AtomicBoolean first = new AtomicBoolean(true);
        adapter.getEvents()
                .setSource(
                        (type, args, cursor, limit, ctx) ->
                                Mono.fromCallable(
                                                () -> {
                                                    if (first.getAndSet(false)) {
                                                        reading.countDown();
                                                        release.await(
                                                                10,
                                                                java.util.concurrent.TimeUnit
                                                                        .SECONDS);
                                                    }
                                                    return true;
                                                })
                                        .then(buffer.check(type, args, cursor, limit, ctx)));
        adapter.getEvents().put(McpEventType.of(ORDERS, "New orders"));
        adapter.start();

        var opening =
                java.util.concurrent.CompletableFuture.supplyAsync(
                        () -> call(adapter, "events/stream", Map.of("name", ORDERS), ORDERS),
                        task -> Thread.ofVirtual().start(task));
        assertTrue(reading.await(10, java.util.concurrent.TimeUnit.SECONDS));
        adapter.getEvents().remove(ORDERS);
        adapter.getEvents().put(McpEventType.of(ORDERS, "New orders", REGION, null, null));
        release.countDown();

        EventStreamReader reader =
                McpListenNotificationsTestCase.reader(
                        opening.get(10, java.util.concurrent.TimeUnit.SECONDS));
        assertEquals(
                "notifications/events/active",
                McpListenNotificationsTestCase.next(reader).get("method"));
        Map<String, Object> terminated = McpListenNotificationsTestCase.next(reader);
        assertEquals("notifications/events/terminated", terminated.get("method"));
        Map<?, ?> error = (Map<?, ?>) ((Map<?, ?>) terminated.get("params")).get("error");
        assertEquals(McpEventErrors.NOT_FOUND, ((Number) error.get("code")).intValue());
    }

    /** An event too large for a message is skipped as a gap, and doesn't block the others. */
    @Test
    void anOversizeEventIsSkippedOnPoll() throws Exception {
        McpServerAdapter adapter = adapter();
        adapter.setMaxMessageBytes(16 * 1024);
        adapter.getEvents().put(McpEventType.of(ORDERS, "New orders"));
        adapter.start();
        String cursor = (String) poll(adapter, null, Map.of()).get("cursor");
        adapter.getEvents().emit(ORDERS, Map.of("n", 1));
        adapter.getEvents().emit(ORDERS, Map.of("n", "x".repeat(20_000)));
        for (int i = 2; i < 6; i++) {
            adapter.getEvents().emit(ORDERS, Map.of("n", i, "pad", "y".repeat(3_000)));
        }

        List<Object> seen = new ArrayList<>();
        boolean truncated = false;
        Map<String, Object> page;
        int polls = 0;
        do {
            page = poll(adapter, cursor, Map.of());
            truncated |= Boolean.TRUE.equals(page.get("truncated"));
            for (Object event : (List<?>) page.get("events")) {
                seen.add(((Map<?, ?>) ((Map<?, ?>) event).get("data")).get("n"));
            }
            cursor = (String) page.get("cursor");
            polls++;
        } while (Boolean.TRUE.equals(page.get("hasMore")));
        assertEquals(List.of(1, 2, 3, 4, 5), seen);
        assertTrue(truncated);
        assertTrue(polls > 1, "the page was not cut to fit a message");
    }

    /** A value whose JSON writing fails. */
    public static final class Unwritable {
        /**
         * Fails.
         *
         * @return Nothing.
         */
        public String getValue() {
            throw new IllegalStateException("Unwritable");
        }
    }

    /** An event that can't be written as JSON is skipped as a gap. */
    @Test
    void anUnwritableEventIsSkippedOnPoll() throws Exception {
        McpServerAdapter adapter = eventsAdapter();
        String cursor = (String) poll(adapter, null, Map.of()).get("cursor");
        adapter.getEvents().emit(ORDERS, Map.of("n", new Unwritable()));
        adapter.getEvents().emit(ORDERS, Map.of("n", 2));

        Map<String, Object> page = poll(adapter, cursor, Map.of());
        List<?> events = (List<?>) page.get("events");
        assertEquals(1, events.size(), page.toString());
        assertEquals(Map.of("n", 2), ((Map<?, ?>) events.get(0)).get("data"));
        assertEquals(true, page.get("truncated"));
    }

    /** A page that can't be cut where the source says is read again, as many as fit. */
    @Test
    void aPageWithoutEventCursorsIsReadAgainToFit() throws Exception {
        McpServerAdapter adapter = adapter();
        adapter.setMaxMessageBytes(16 * 1024);
        int count = 10;
        List<Integer> limits = new ArrayList<>();
        adapter.getEvents()
                .setSource(
                        (type, arguments, cursor, limit, context) -> {
                            limits.add(limit);
                            int from = cursor == null ? count : Integer.parseInt(cursor);
                            List<McpEvent> events = new ArrayList<>();
                            for (int i = from; i < Math.min(count, from + limit); i++) {
                                events.add(
                                        McpEvent.of(
                                                "e" + i,
                                                Instant.now(),
                                                Map.of("n", i, "pad", "y".repeat(3_000))));
                            }
                            int next = from + events.size();
                            McpEventPage page = McpEventPage.of(events, Integer.toString(next));
                            return Mono.just(next < count ? page.withMore() : page);
                        });
        adapter.getEvents().put(McpEventType.of(ORDERS, "New orders"));
        adapter.start();

        List<Object> seen = new ArrayList<>();
        String cursor = "0";
        Map<String, Object> page;
        do {
            page = poll(adapter, cursor, Map.of());
            assertEquals(false, page.get("truncated"), page.toString());
            for (Object event : (List<?>) page.get("events")) {
                seen.add(((Map<?, ?>) ((Map<?, ?>) event).get("data")).get("n"));
            }
            cursor = (String) page.get("cursor");
        } while (Boolean.TRUE.equals(page.get("hasMore")));
        assertEquals(List.of(0, 1, 2, 3, 4, 5, 6, 7, 8, 9), seen);
        assertTrue(limits.stream().anyMatch(limit -> limit < 10), limits.toString());
    }

    /**
     * Events the age floor skips at the head of a stream move its fresh cursor past them only, not
     * past the events kept.
     */
    @Test
    void theAgeFloorKeepsTheFreshCursorBehindTheEventsKept() throws Exception {
        McpServerAdapter adapter = adapter();
        Instant old = Instant.now().minus(Duration.ofHours(1));
        adapter.getEvents()
                .setSource(
                        (type, arguments, cursor, limit, context) ->
                                Mono.just(
                                        "c2".equals(cursor) || cursor == null
                                                ? McpEventPage.at("c2")
                                                : McpEventPage.of(
                                                        List.of(
                                                                McpEvent.of(
                                                                                "old",
                                                                                old,
                                                                                Map.of("n", 0))
                                                                        .withCursor("c1"),
                                                                McpEvent.of(
                                                                                "new",
                                                                                Instant.now(),
                                                                                Map.of("n", 1))
                                                                        .withCursor("c2")),
                                                        "c2")));
        adapter.getEvents().put(McpEventType.of(ORDERS, "New orders"));
        adapter.start();

        EventStreamReader reader = stream(adapter, Map.of("cursor", "c0", "maxAgeMs", 60_000));
        Map<String, Object> active = McpListenNotificationsTestCase.next(reader);
        assertEquals("notifications/events/active", active.get("method"), active.toString());
        Map<?, ?> params = (Map<?, ?>) active.get("params");
        assertEquals("c1", params.get("cursor"), active.toString());
        assertEquals(true, params.get("truncated"));
        assertEquals(
                Map.of("n", 1), event(McpListenNotificationsTestCase.next(reader)).get("data"));
    }

    /** An event too large for a message is reported on the stream, which goes on. */
    @Test
    void anOversizeEventIsSkippedOnAStream() throws Exception {
        McpServerAdapter adapter = adapter();
        adapter.setMaxMessageBytes(16 * 1024);
        adapter.getEvents().put(McpEventType.of(ORDERS, "New orders"));
        adapter.start();
        EventStreamReader reader = stream(adapter, Map.of());
        McpListenNotificationsTestCase.next(reader);

        adapter.getEvents().emit(ORDERS, Map.of("n", "x".repeat(20_000)));
        adapter.getEvents().emit(ORDERS, Map.of("n", 2));
        Map<String, Object> error = McpListenNotificationsTestCase.next(reader);
        assertEquals("notifications/events/error", error.get("method"), error.toString());
        assertEquals(
                Map.of("n", 2), event(McpListenNotificationsTestCase.next(reader)).get("data"));
    }

    /** Types added at run time are announced on subscriptions/listen. */
    @Test
    void listChangedIsAnnouncedOnListen() throws Exception {
        McpServerAdapter adapter = adapter();
        adapter.getEvents().setListChanged(true);
        adapter.getEvents().put(McpEventType.of(ORDERS, "New orders"));
        adapter.start();
        EventStreamReader reader =
                McpListenNotificationsTestCase.listen(
                        adapter, Map.of(McpEvents.LIST_CHANGED_FIELD, true), null);
        Map<String, Object> honoured =
                McpListenNotificationsTestCase.honoured(
                        McpListenNotificationsTestCase.next(reader));
        assertEquals(true, honoured.get(McpEvents.LIST_CHANGED_FIELD), honoured.toString());

        adapter.getEvents().put(McpEventType.of("order.shipped", "Shipped orders"));
        assertEquals(
                "notifications/events/list_changed",
                McpListenNotificationsTestCase.next(reader).get("method"));
    }

    /** Webhook subscriptions need a principal and a valid delivery. */
    @Test
    void subscribeChecksItsRequest() throws Exception {
        McpServerAdapter adapter = eventsAdapter();

        assertEquals(
                McpEventErrors.FORBIDDEN,
                code(call(adapter, "events/subscribe", webhook("https://example.com/h"), ORDERS)));
        assertEquals(-32602, code(subscribe(adapter, webhook("http://example.com/h"))));
        assertEquals(-32602, code(subscribe(adapter, webhook("https://10.0.0.1/h"))));
        assertEquals(-32602, code(subscribe(adapter, webhook("https://[::1]/h"))));
        assertEquals(-32602, code(subscribe(adapter, webhook("https://u@example.com/h"))));
        assertEquals(-32602, code(subscribe(adapter, webhook("relative/h"))));
        assertEquals(
                -32602,
                code(subscribe(adapter, webhook("https://example.com/" + "x".repeat(2100)))));

        Map<String, Object> badSecret = webhook("https://example.com/h");
        badSecret.put("delivery", Map.of("url", "https://example.com/h", "secret", "nope"));
        assertEquals(-32602, code(subscribe(adapter, badSecret)));

        Map<String, Object> badMode = webhook("https://example.com/h");
        badMode.put(
                "delivery",
                Map.of("mode", "push", "url", "https://example.com/h", "secret", SECRET));
        assertEquals(-32602, code(subscribe(adapter, badMode)));

        Map<String, Object> noDelivery = webhook("https://example.com/h");
        noDelivery.remove("delivery");
        assertEquals(-32602, code(subscribe(adapter, noDelivery)));

        Map<String, Object> unknown = webhook("https://example.com/h");
        unknown.put("name", "nope");
        assertEquals(
                McpEventErrors.NOT_FOUND,
                code(adapter.handle(as("alice", request("events/subscribe", unknown, "nope")))));
    }

    /** Unsubscribing an unknown subscription is NotFound of kind subscription. */
    @Test
    void unsubscribeUnknownIsNotFound() throws Exception {
        McpServerAdapter adapter = eventsAdapter();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("name", ORDERS);
        params.put("delivery", Map.of("mode", "webhook", "url", "https://example.com/h"));

        Response response =
                adapter.handle(as("alice", request("events/unsubscribe", params, ORDERS)));
        assertEquals(McpEventErrors.NOT_FOUND, code(response));
        assertEquals(Map.of("kind", "subscription"), errorData(response));
    }

    /** Configuration is fixed once the adapter runs, and checked. */
    @Test
    void configurationIsCheckedAndFixed() throws Exception {
        McpServerAdapter adapter = adapter();
        McpEvents events = adapter.getEvents();
        assertThrows(IllegalArgumentException.class, () -> events.setMaxStreams(0));
        assertThrows(
                IllegalArgumentException.class,
                () -> events.setHeartbeat(Duration.ofSeconds(1), Duration.ofSeconds(2)));
        assertThrows(IllegalArgumentException.class, () -> events.setPollEvents(10, 5));
        events.put(McpEventType.of(ORDERS, "New orders"));
        adapter.start();

        assertThrows(IllegalStateException.class, () -> events.setMaxStreams(5));
        assertThrows(
                UnsupportedOperationException.class,
                () -> events.getTypes().add(McpEventType.of("direct", null)));
        assertThrows(IllegalStateException.class, () -> events.setListChanged(true));
        // Types may still change.
        events.put(McpEventType.of("later", null));
        assertTrue(events.getType("later").isPresent());
        assertTrue(events.remove("later"));
        assertFalse(events.remove("later"));
    }

    /** emit needs the default buffer as the source. */
    @Test
    void emitNeedsTheBuffer() {
        McpEvents events = adapter().getEvents();
        events.put(McpEventType.of(ORDERS, null));
        events.setSource((type, args, cursor, limit, ctx) -> Mono.just(McpEventPage.at("c")));

        assertNotNull(events.getBuffer());
        assertThrows(IllegalStateException.class, () -> events.emit(ORDERS, Map.of()));
    }

    /** A source counting its checks, to see a signal wake a stream. */
    @Test
    void aSignalWakesStreams() throws Exception {
        McpServerAdapter adapter = adapter();
        AtomicInteger checks = new AtomicInteger();
        McpEventBuffer buffer = new McpEventBuffer();
        adapter.getEvents()
                .setSource(
                        (type, args, cursor, limit, ctx) -> {
                            checks.incrementAndGet();
                            return buffer.check(type, args, cursor, limit, ctx);
                        });
        adapter.getEvents().setCheckInterval(Duration.ofHours(1));
        adapter.getEvents().put(McpEventType.of(ORDERS, "New orders"));
        adapter.start();

        EventStreamReader reader = stream(adapter, Map.of());
        McpListenNotificationsTestCase.next(reader);
        buffer.append(ORDERS, Map.of("n", 1));
        adapter.getEvents().signal(ORDERS);
        assertEquals(
                Map.of("n", 1), event(McpListenNotificationsTestCase.next(reader)).get("data"));
        assertTrue(checks.get() >= 2, Integer.toString(checks.get()));
    }

    // ---------------------------------------------------------------- helpers

    private McpServerAdapter adapter() {
        McpServerAdapter adapter = new McpServerAdapter();
        adapters.add(adapter);
        return adapter;
    }

    private McpServerAdapter eventsAdapter() throws Exception {
        McpServerAdapter adapter = adapter();
        adapter.getEvents().put(McpEventType.of(ORDERS, "New orders"));
        adapter.start();
        return adapter;
    }

    private static Map<?, ?> extensions(McpServerAdapter adapter) throws Exception {
        Map<String, Object> discover = result(call(adapter, "server/discover", Map.of(), null));
        return (Map<?, ?>) ((Map<?, ?>) discover.get("capabilities")).get("extensions");
    }

    private static Map<String, Object> poll(
            McpServerAdapter adapter, String cursor, Map<String, Object> extra) throws Exception {
        Map<String, Object> params = new LinkedHashMap<>(extra);
        params.put("name", ORDERS);
        params.put("cursor", cursor);
        return result(call(adapter, "events/poll", params, ORDERS));
    }

    private static EventStreamReader stream(McpServerAdapter adapter, Map<String, Object> extra)
            throws Exception {
        Map<String, Object> params = new LinkedHashMap<>(extra);
        params.put("name", ORDERS);
        Response response = call(adapter, "events/stream", params, ORDERS);
        assertEquals(
                MediaType.TEXT_EVENT_STREAM,
                response.getEntity().getMediaType(),
                () -> {
                    try {
                        return body(response);
                    } catch (Exception e) {
                        return e.toString();
                    }
                });
        return McpListenNotificationsTestCase.reader(response);
    }

    private static Map<?, ?> event(Map<String, Object> notification) {
        assertEquals(
                "notifications/events/event", notification.get("method"), notification.toString());
        return (Map<?, ?>) notification.get("params");
    }

    private static Map<String, Object> webhook(String url) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("name", ORDERS);
        params.put("delivery", Map.of("mode", "webhook", "url", url, "secret", SECRET));
        return params;
    }

    private static Response subscribe(McpServerAdapter adapter, Map<String, Object> params) {
        return adapter.handle(as("alice", request("events/subscribe", params, ORDERS)));
    }

    private static Request as(String user, Request request) {
        request.getClientInfo().setUser(new User(user));
        return request;
    }

    private static Response call(
            McpServerAdapter adapter, String method, Map<String, Object> params, String name) {
        return adapter.handle(request(method, params, name));
    }

    private static Response call(
            McpServerAdapter adapter,
            String method,
            Map<String, Object> params,
            String name,
            Map<String, String> paramHeaders) {
        return adapter.handle(request(method, params, name, paramHeaders));
    }

    /** A 2026-07-28 request with its _meta and headers. */
    static Request request(String method, Map<String, Object> params, String name) {
        return request(method, params, name, Map.of());
    }

    /** A 2026-07-28 request with its _meta and headers, Mcp-Param-* ones included. */
    static Request request(
            String method,
            Map<String, Object> params,
            String name,
            Map<String, String> paramHeaders) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put(MetaKeys.PROTOCOL_VERSION, MODERN);
        meta.put(MetaKeys.CLIENT_CAPABILITIES, Map.of());
        Map<String, Object> withMeta = new LinkedHashMap<>(params);
        withMeta.put("_meta", meta);
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("jsonrpc", "2.0");
        envelope.put("id", 1);
        envelope.put("method", method);
        envelope.put("params", withMeta);
        String body;
        try {
            body = MAPPER.writeValueAsString(envelope);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
        Request request =
                new Request(
                        Method.POST,
                        "http://localhost/mcp",
                        new StringRepresentation(body, MediaType.APPLICATION_JSON));
        request.getHeaders().set(McpProtocol.VERSION_HEADER, MODERN);
        request.getHeaders().set("Accept", "application/json, text/event-stream");
        request.getHeaders().set("Mcp-Method", method);
        if (name != null) {
            request.getHeaders().set("Mcp-Name", name);
        }
        paramHeaders.forEach((key, value) -> request.getHeaders().set("Mcp-Param-" + key, value));
        return request;
    }

    static String body(Response response) throws Exception {
        if (response.getEntity() == null) {
            return "";
        }
        var bytes = new ByteArrayOutputStream();
        response.getEntity().write(bytes);
        String text = bytes.toString(StandardCharsets.UTF_8);
        // Kept, to be read again.
        response.setEntity(new StringRepresentation(text, response.getEntity().getMediaType()));
        return text;
    }

    private static Map<String, Object> envelope(Response response) throws Exception {
        return MAPPER.readValue(body(response), new TypeRef<Map<String, Object>>() {});
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> result(Response response) throws Exception {
        Map<String, Object> envelope = envelope(response);
        assertTrue(envelope.containsKey("result"), envelope.toString());
        return (Map<String, Object>) envelope.get("result");
    }

    private static Map<?, ?> error(Response response) throws Exception {
        Map<String, Object> envelope = envelope(response);
        assertTrue(envelope.containsKey("error"), envelope.toString());
        return (Map<?, ?>) envelope.get("error");
    }

    static int code(Response response) throws Exception {
        return ((Number) error(response).get("code")).intValue();
    }

    private static Map<?, ?> errorData(Response response) throws Exception {
        return (Map<?, ?>) error(response).get("data");
    }
}
