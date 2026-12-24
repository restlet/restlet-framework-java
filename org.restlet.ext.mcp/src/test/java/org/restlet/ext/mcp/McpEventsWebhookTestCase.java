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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.TypeRef;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.restlet.Client;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.Server;
import org.restlet.data.MediaType;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import org.restlet.ext.crypto.StandardWebhooks;
import org.restlet.ext.crypto.WebhookVerificationException;
import org.restlet.representation.EventStreamReader;
import org.restlet.representation.StringRepresentation;
import org.restlet.security.User;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Webhook delivery of the MCP Events extension (SEP-3415) end to end: a real HTTP receiver verified
 * with a challenge, then sent Standard Webhooks signed deliveries, retried or not by their answer;
 * and {@code events/stream} over Streamable HTTP.
 */
class McpEventsWebhookTestCase {
    private static final McpJsonMapper MAPPER = McpJsonDefaults.getMapper();
    private static final String ORDERS = "order.created";
    private static final String SECRET = "whsec_MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw";
    private static final String ROTATED =
            "whsec_" + Base64.getEncoder().encodeToString(new byte[32]);
    private static final Duration WAIT = Duration.ofSeconds(10);

    /** A request the receiver got. */
    record Received(Map<String, String> headers, String body) {
        Map<String, Object> json() throws Exception {
            return MAPPER.readValue(body, new TypeRef<Map<String, Object>>() {});
        }

        String header(String name) {
            return headers.get(name.toLowerCase(java.util.Locale.ROOT));
        }
    }

    private final BlockingQueue<Received> received = new LinkedBlockingQueue<>();
    private final ConcurrentLinkedQueue<Integer> statuses = new ConcurrentLinkedQueue<>();
    private volatile boolean echo = true;
    private final List<McpServerAdapter> adapters = new ArrayList<>();
    private Server receiver;
    private Server server;
    private Client client;

    @AfterEach
    void cleanup() throws Exception {
        for (McpServerAdapter adapter : adapters) {
            adapter.stop();
        }
        for (var connector : new org.restlet.Connector[] {receiver, server, client}) {
            if (connector != null) {
                connector.stop();
            }
        }
    }

    /**
     * A new endpoint is verified with a signed challenge, then gets signed event deliveries
     * carrying the subscription's id.
     */
    @Test
    void verifiesThenDeliversSignedEvents() throws Exception {
        String url = startReceiver();
        McpServerAdapter adapter = adapter(url);

        Map<String, Object> result = McpEventsTestCase.result(subscribe(adapter, url, SECRET));
        String id = (String) result.get("id");
        assertTrue(id.matches("sub_[A-Za-z0-9_-]{22}"), id);
        assertNotNull(result.get("cursor"));
        assertEquals(false, result.get("truncated"));
        Instant refresh = Instant.parse((String) result.get("refreshBefore"));
        assertTrue(refresh.isAfter(Instant.now().plus(Duration.ofMinutes(59))), refresh.toString());

        Received verification = next();
        assertTrue(verification.header("webhook-id").startsWith("msg_verification_"));
        assertEquals("verification", verification.json().get("type"));
        assertNotNull(verification.json().get("challenge"));
        assertEquals(id, verification.header(McpEvents.SUBSCRIPTION_ID_HEADER));
        assertSigned(verification, SECRET);

        adapter.getEvents().emit(ORDERS, Map.of("n", 1));
        Received delivery = next();
        assertSigned(delivery, SECRET);
        assertEquals(id, delivery.header(McpEvents.SUBSCRIPTION_ID_HEADER));
        Map<String, Object> envelope = delivery.json();
        assertEquals(ORDERS, envelope.get("name"));
        assertEquals(Map.of("n", 1), envelope.get("data"));
        assertNotNull(envelope.get("eventId"));
        assertNotNull(envelope.get("timestamp"));
        assertNotNull(envelope.get("cursor"));
        assertFalse(envelope.containsKey("type"), envelope.toString());
    }

    /** An endpoint that doesn't echo the challenge is refused with challenge_failed. */
    @Test
    void aWrongChallengeIsRefused() throws Exception {
        String url = startReceiver();
        echo = false;
        McpServerAdapter adapter = adapter(url);

        Response response = subscribe(adapter, url, SECRET);
        assertEquals(McpEventErrors.CALLBACK_ENDPOINT_ERROR, McpEventsTestCase.code(response));
        assertEquals(
                "challenge_failed",
                ((Map<?, ?>)
                                ((Map<?, ?>)
                                                MAPPER.readValue(
                                                                McpEventsTestCase.body(response),
                                                                new TypeRef<
                                                                        Map<String, Object>>() {})
                                                        .get("error"))
                                        .get("data"))
                        .get("reason"));
    }

    /** An endpoint nobody listens on is refused with connection_refused. */
    @Test
    void anUnreachableEndpointIsRefused() throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        String url = "http://127.0.0.1:" + port + "/hook";
        McpServerAdapter adapter = adapter(url);

        Response response = subscribe(adapter, url, SECRET);
        assertEquals(McpEventErrors.CALLBACK_ENDPOINT_ERROR, McpEventsTestCase.code(response));
    }

    /** A trusted callback gets no challenge; a failed delivery is retried with its webhook-id. */
    @Test
    void failedDeliveriesAreRetriedWithTheSameId() throws Exception {
        String url = startReceiver();
        McpServerAdapter adapter = adapter(url);
        adapter.getEvents().setTrustedCallbacks((principal, uri) -> true);
        adapter.getEvents()
                .setRetries(
                        List.of(Duration.ofMillis(50), Duration.ofMillis(50)),
                        Duration.ofMinutes(1));
        adapter.start();
        McpEventsTestCase.result(subscribe(adapter, url, SECRET));

        statuses.add(503);
        adapter.getEvents().emit(ORDERS, Map.of("n", 1));
        Received first = next();
        assertEquals("order.created", first.json().get("name"));
        Received second = next();
        assertEquals(first.header("webhook-id"), second.header("webhook-id"));
        assertEquals(first.body(), second.body());
    }

    /** A 410 answer isn't retried. */
    @Test
    void goneIsNotRetried() throws Exception {
        String url = startReceiver();
        McpServerAdapter adapter = adapter(url);
        adapter.getEvents().setTrustedCallbacks((principal, uri) -> true);
        adapter.getEvents()
                .setRetries(
                        List.of(Duration.ofMillis(20), Duration.ofMillis(20)),
                        Duration.ofMinutes(1));
        adapter.start();
        McpEventsTestCase.result(subscribe(adapter, url, SECRET));

        statuses.add(410);
        adapter.getEvents().emit(ORDERS, Map.of("n", 1));
        Received first = next();
        assertEquals(Map.of("n", 1), first.json().get("data"));
        assertNull(received.poll(500, TimeUnit.MILLISECONDS));
    }

    /**
     * Subscribing again with the same key refreshes the subscription: same id, no new challenge,
     * the new secret signing, the delivery status reported.
     */
    @Test
    void subscribingAgainRefreshesAndRotates() throws Exception {
        String url = startReceiver();
        McpServerAdapter adapter = adapter(url);
        adapter.start();
        String id = (String) McpEventsTestCase.result(subscribe(adapter, url, SECRET)).get("id");
        next(); // the challenge
        adapter.getEvents().emit(ORDERS, Map.of("n", 1));
        next();

        // The delivery is recorded once its answer is read: refresh until it shows.
        Map<String, Object> again;
        Map<?, ?> status;
        int refreshes = 0;
        do {
            Thread.sleep(refreshes++ == 0 ? 0 : 50);
            again = McpEventsTestCase.result(subscribe(adapter, url, ROTATED));
            assertEquals(id, again.get("id"));
            status = (Map<?, ?>) again.get("deliveryStatus");
            assertNotNull(status, again.toString());
            assertEquals(true, status.get("active"));
        } while (status.get("lastDeliveryAt") == null && refreshes < 100);
        assertNotNull(status.get("lastDeliveryAt"), again.toString());
        assertNull(status.get("lastError"));

        adapter.getEvents().emit(ORDERS, Map.of("n", 2));
        Received rotated = next();
        assertEquals(Map.of("n", 2), rotated.json().get("data"));
        String[] signatures = rotated.header("webhook-signature").split(" ");
        assertEquals(2, signatures.length, rotated.header("webhook-signature"));
        assertSigned(rotated, ROTATED);
        assertSigned(rotated, SECRET);

        Map<String, Object> other = McpEventsTestCase.result(subscribeAs("bob", adapter, url));
        assertNotEquals(id, other.get("id"));
    }

    /**
     * The ext.crypto Standard Webhooks verifier, as any Standard Webhooks receiver, accepts the
     * deliveries: under the secret of the subscription, then under each secret of a rotation, while
     * both sign.
     */
    @Test
    void deliveriesVerifyWithTheCryptoVerifier() throws Exception {
        String url = startReceiver();
        McpServerAdapter adapter = adapter(url);
        adapter.getEvents().setTrustedCallbacks((principal, uri) -> true);
        adapter.start();
        McpEventsTestCase.result(subscribe(adapter, url, SECRET));

        adapter.getEvents().emit(ORDERS, Map.of("n", 1));
        Received delivered = next();
        assertEquals(Map.of("n", 1), delivered.json().get("data"));
        assertCryptoVerifies(delivered, SECRET);
        assertThrows(
                WebhookVerificationException.class, () -> assertCryptoVerifies(delivered, ROTATED));

        McpEventsTestCase.result(subscribe(adapter, url, ROTATED));
        adapter.getEvents().emit(ORDERS, Map.of("n", 2));
        Received rotated = next();
        assertEquals(Map.of("n", 2), rotated.json().get("data"));
        assertCryptoVerifies(rotated, ROTATED);
        assertCryptoVerifies(rotated, SECRET);
    }

    /** Unsubscribing stops deliveries; a second time the subscription is unknown. */
    @Test
    void unsubscribeStopsDeliveries() throws Exception {
        String url = startReceiver();
        McpServerAdapter adapter = adapter(url);
        adapter.getEvents().setTrustedCallbacks((principal, uri) -> true);
        adapter.start();
        McpEventsTestCase.result(subscribe(adapter, url, SECRET));

        Map<String, Object> params = new LinkedHashMap<>();
        params.put("name", ORDERS);
        params.put("delivery", Map.of("url", url));
        assertEquals(
                "complete",
                McpEventsTestCase.result(
                                adapter.handle(
                                        as(
                                                "alice",
                                                McpEventsTestCase.request(
                                                        "events/unsubscribe", params, ORDERS))))
                        .get("resultType"));
        adapter.getEvents().emit(ORDERS, Map.of("n", 1));
        assertNull(received.poll(300, TimeUnit.MILLISECONDS));
        assertEquals(
                McpEventErrors.NOT_FOUND,
                McpEventsTestCase.code(
                        adapter.handle(
                                as(
                                        "alice",
                                        McpEventsTestCase.request(
                                                "events/unsubscribe", params, ORDERS)))));
    }

    /** Removing a type ends its webhook subscriptions with a terminated envelope. */
    @Test
    void removingATypeSendsTerminated() throws Exception {
        String url = startReceiver();
        McpServerAdapter adapter = adapter(url);
        adapter.getEvents().setTrustedCallbacks((principal, uri) -> true);
        adapter.start();
        McpEventsTestCase.result(subscribe(adapter, url, SECRET));

        adapter.getEvents().remove(ORDERS);
        Received terminated = next();
        assertSigned(terminated, SECRET);
        assertTrue(terminated.header("webhook-id").startsWith("msg_terminated_"));
        Map<String, Object> body = terminated.json();
        assertEquals("terminated", body.get("type"));
        assertEquals(
                McpEventErrors.NOT_FOUND,
                ((Number) ((Map<?, ?>) body.get("error")).get("code")).intValue());
    }

    /**
     * A subscription from a cursor past the buffer is answered truncated, with the fresh cursor the
     * deliveries follow, and gets the events still held.
     */
    @Test
    void aStaleCursorIsTruncatedWithAFreshOne() throws Exception {
        String url = startReceiver();
        McpServerAdapter adapter = adapter(url);
        adapter.getEvents().setTrustedCallbacks((principal, uri) -> true);
        adapter.start();
        adapter.getEvents().emit(ORDERS, Map.of("n", 1));
        Map<String, Object> params = webhook(url, SECRET);
        params.put("cursor", "e00000000.0");

        Map<String, Object> result =
                McpEventsTestCase.result(
                        adapter.handle(
                                as(
                                        "alice",
                                        McpEventsTestCase.request(
                                                "events/subscribe", params, ORDERS))));
        assertEquals(true, result.get("truncated"));
        assertNotEquals("e00000000.0", result.get("cursor"));
        Received delivery = next();
        assertEquals(Map.of("n", 1), delivery.json().get("data"));
        assertNull(received.poll(300, TimeUnit.MILLISECONDS), "the gap was told twice");
    }

    /** The TTL asked for is clamped to the minimum. */
    @Test
    void theTtlIsClamped() throws Exception {
        String url = startReceiver();
        McpServerAdapter adapter = adapter(url);
        adapter.getEvents().setTrustedCallbacks((principal, uri) -> true);
        adapter.start();
        Map<String, Object> params = webhook(url, SECRET);
        params.put("ttlMs", 1000);

        Map<String, Object> result =
                McpEventsTestCase.result(
                        adapter.handle(
                                as(
                                        "alice",
                                        McpEventsTestCase.request(
                                                "events/subscribe", params, ORDERS))));
        Instant refresh = Instant.parse((String) result.get("refreshBefore"));
        assertTrue(refresh.isAfter(Instant.now().plusSeconds(50)), refresh.toString());
        assertTrue(refresh.isBefore(Instant.now().plusSeconds(70)), refresh.toString());
    }

    /**
     * A refresh handled by a replica that doesn't deliver the subscription starts no second pump
     * there: the events go on being delivered once (#1893).
     */
    @Test
    void aRefreshOnAnotherReplicaStartsNoSecondPump() throws Exception {
        String url = startReceiver();
        McpEventSubscriptionStore shared = McpEventSubscriptionStore.inMemory();
        Map<String, String> leases = new ConcurrentHashMap<>();
        McpServerAdapter first = replica(url, new Replica(shared, leases, "a"), null);
        McpServerAdapter second = replica(url, new Replica(shared, leases, "b"), first);
        String id = (String) McpEventsTestCase.result(subscribe(first, url, SECRET)).get("id");
        next(); // the challenge

        Map<String, Object> again = McpEventsTestCase.result(subscribe(second, url, ROTATED));
        assertEquals(id, again.get("id"));
        assertNotNull(again.get("cursor"), again.toString());

        first.getEvents().emit(ORDERS, Map.of("n", 1));
        Received delivered = next();
        assertEquals(Map.of("n", 1), delivered.json().get("data"));
        assertSigned(delivered, ROTATED);
        assertNull(received.poll(500, TimeUnit.MILLISECONDS), "delivered twice");
        assertFalse(second.getEvents().runtime().delivers(id));
        assertEquals("a", leases.get(id));
    }

    /**
     * A replica whose delivery lease another one took over stops its pump on its next recovery
     * pass, so that only the new holder delivers (#1891).
     */
    @Test
    void aReplicaThatLosesItsLeaseStopsDelivering() throws Exception {
        String url = startReceiver();
        McpEventSubscriptionStore shared = McpEventSubscriptionStore.inMemory();
        Map<String, String> leases = new ConcurrentHashMap<>();
        McpServerAdapter first = replica(url, new Replica(shared, leases, "a"), null);
        McpServerAdapter second = replica(url, new Replica(shared, leases, "b"), first);
        String id = (String) McpEventsTestCase.result(subscribe(first, url, SECRET)).get("id");
        next(); // the challenge

        leases.put(id, "b");
        second.start();
        second.getEvents().runtime().recover();
        first.getEvents().runtime().recover();

        first.getEvents().emit(ORDERS, Map.of("n", 1));
        assertEquals(Map.of("n", 1), next().json().get("data"));
        assertNull(received.poll(500, TimeUnit.MILLISECONDS), "delivered twice");
        assertFalse(first.getEvents().runtime().delivers(id));
        assertTrue(second.getEvents().runtime().delivers(id));
    }

    /**
     * A replica that can't read a subscription still asks the store whether it holds it, and stops
     * its pump when the store says no (#1927).
     */
    @Test
    void aReplicaThatCantReadTheStoreStopsWhenItsClaimIsRefused() throws Exception {
        String url = startReceiver();
        Map<String, String> leases = new ConcurrentHashMap<>();
        Replica store = new Replica(McpEventSubscriptionStore.inMemory(), leases, "a");
        McpServerAdapter adapter = replica(url, store, null);
        String id = (String) McpEventsTestCase.result(subscribe(adapter, url, SECRET)).get("id");
        next(); // the challenge

        store.failGet = true;
        leases.put(id, "b");
        adapter.getEvents().runtime().recover();
        assertFalse(adapter.getEvents().runtime().delivers(id));
    }

    /** A replica that can't read a subscription but still holds it keeps delivering it (#1927). */
    @Test
    void aReplicaThatCantReadTheStoreKeepsDeliveringWhileItsClaimHolds() throws Exception {
        String url = startReceiver();
        Replica store =
                new Replica(McpEventSubscriptionStore.inMemory(), new ConcurrentHashMap<>(), "a");
        McpServerAdapter adapter = replica(url, store, null);
        String id = (String) McpEventsTestCase.result(subscribe(adapter, url, SECRET)).get("id");
        next(); // the challenge

        store.failGet = true;
        adapter.getEvents().runtime().recover();
        assertTrue(adapter.getEvents().runtime().delivers(id));
    }

    /** A replica keeps delivering when the store answers neither the read nor the claim (#1927). */
    @Test
    void aReplicaKeepsDeliveringWhenTheStoreAnswersNothing() throws Exception {
        String url = startReceiver();
        Map<String, String> leases = new ConcurrentHashMap<>();
        Replica store = new Replica(McpEventSubscriptionStore.inMemory(), leases, "a");
        McpServerAdapter adapter = replica(url, store, null);
        String id = (String) McpEventsTestCase.result(subscribe(adapter, url, SECRET)).get("id");
        next(); // the challenge

        store.failGet = true;
        store.failClaim = true;
        leases.put(id, "b");
        adapter.getEvents().runtime().recover();
        assertTrue(adapter.getEvents().runtime().delivers(id));
    }

    /**
     * A subscribe on a replica the store doesn't let deliver stores the subscription and starts no
     * pump there; the replica that claims it on its recovery pass delivers it.
     */
    @Test
    void aSubscribeOnAReplicaWithoutTheLeaseStartsNoPump() throws Exception {
        String url = startReceiver();
        McpEventSubscriptionStore shared = McpEventSubscriptionStore.inMemory();
        Map<String, String> leases = new ConcurrentHashMap<>();
        Replica refusing = new Replica(shared, leases, "a");
        refusing.refuse = true;
        McpServerAdapter first = replica(url, refusing, null);
        McpServerAdapter second = replica(url, new Replica(shared, leases, "b"), first);
        String id = (String) McpEventsTestCase.result(subscribe(first, url, SECRET)).get("id");
        next(); // the challenge
        assertNotNull(shared.get(id).block());
        assertFalse(first.getEvents().runtime().delivers(id));

        second.start();
        second.getEvents().runtime().recover();
        assertTrue(second.getEvents().runtime().delivers(id));
        first.getEvents().emit(ORDERS, Map.of("n", 1));
        assertEquals(Map.of("n", 1), next().json().get("data"));
        assertNull(received.poll(500, TimeUnit.MILLISECONDS), "delivered twice");
    }

    /**
     * A replica stops delivering a subscription that another one unsubscribed, on its next recovery
     * pass.
     */
    @Test
    void aSubscriptionRemovedByAnotherReplicaStopsItsPump() throws Exception {
        String url = startReceiver();
        McpEventSubscriptionStore shared = McpEventSubscriptionStore.inMemory();
        Map<String, String> leases = new ConcurrentHashMap<>();
        McpServerAdapter first = replica(url, new Replica(shared, leases, "a"), null);
        McpServerAdapter second = replica(url, new Replica(shared, leases, "b"), first);
        String id = (String) McpEventsTestCase.result(subscribe(first, url, SECRET)).get("id");
        next(); // the challenge

        second.start();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("name", ORDERS);
        params.put("delivery", Map.of("url", url));
        McpEventsTestCase.result(
                second.handle(
                        as(
                                "alice",
                                McpEventsTestCase.request("events/unsubscribe", params, ORDERS))));
        assertTrue(first.getEvents().runtime().delivers(id));
        first.getEvents().runtime().recover();
        assertFalse(first.getEvents().runtime().delivers(id));

        first.getEvents().emit(ORDERS, Map.of("n", 1));
        assertNull(received.poll(500, TimeUnit.MILLISECONDS), "delivered after unsubscribe");
    }

    /**
     * Saving the delivery position keeps the expiry and secret that another replica stored
     * meanwhile (#1892).
     */
    @Test
    void savingTheCursorKeepsAConcurrentRefresh() throws Exception {
        String url = startReceiver();
        McpEventSubscriptionStore shared = McpEventSubscriptionStore.inMemory();
        Replica store = new Replica(shared, new ConcurrentHashMap<>(), "a");
        McpServerAdapter adapter = replica(url, store, null);
        String id = (String) McpEventsTestCase.result(subscribe(adapter, url, SECRET)).get("id");
        next(); // the challenge

        Instant later = Instant.now().plus(Duration.ofDays(1)).truncatedTo(ChronoUnit.SECONDS);
        // Another replica refreshes while this one saves the cursor.
        store.race(
                () ->
                        shared.get(id)
                                .flatMap(
                                        stored ->
                                                shared.put(
                                                        stored.withSecret(ROTATED, later)
                                                                .withExpiry(later)))
                                .block());
        adapter.getEvents().runtime().persistCursor(id, "moved");

        // The cursor itself may already be the pump's own again.
        McpEventSubscription stored = shared.get(id).block();
        assertNotNull(stored);
        assertEquals(ROTATED, stored.secret());
        assertEquals(later, stored.expiresAt());
    }

    /** events/stream over a real HTTP connection: active, then live events. */
    @Test
    void streamsOverHttp() throws Exception {
        McpServerAdapter adapter = new McpServerAdapter();
        adapters.add(adapter);
        adapter.getEvents().put(McpEventType.of(ORDERS, "New orders"));
        adapter.start();
        server = new Server(new Context(), Protocol.HTTP, 0, adapter);
        server.start();
        Context cc = new Context();
        cc.getParameters().set("followRedirects", "false");
        client = new Client(cc, Protocol.HTTP);
        client.start();

        Request request =
                McpEventsTestCase.request("events/stream", Map.of("name", ORDERS), ORDERS);
        request.setResourceRef("http://localhost:" + server.getActualPort() + "/mcp");
        Response response = client.handle(request);
        assertEquals(200, response.getStatus().getCode());
        assertEquals(MediaType.TEXT_EVENT_STREAM, response.getEntity().getMediaType());
        EventStreamReader reader = McpListenNotificationsTestCase.reader(response);
        assertEquals(
                "notifications/events/active",
                McpListenNotificationsTestCase.next(reader).get("method"));
        for (int i = 0; i < 50; i++) {
            adapter.getEvents().emit(ORDERS, Map.of("n", i));
        }
        for (int i = 0; i < 50; i++) {
            Map<String, Object> event = McpListenNotificationsTestCase.next(reader);
            assertEquals("notifications/events/event", event.get("method"), event.toString());
            assertEquals(
                    i,
                    ((Number) ((Map<?, ?>) ((Map<?, ?>) event.get("params")).get("data")).get("n"))
                            .intValue());
        }
    }

    /**
     * A read that fails for one expired subscription doesn't keep the other pumps from being woken
     * on that tick, and the expired one is handled on a later tick once the store answers (#1932).
     * The pumps are checked in hash map order: without the fix, the test passes only when the 4
     * live pumps come before the 4 expired ones, 1 run in 70.
     */
    @Test
    void aFailedReadOfOneExpiredSubscriptionStillWakesTheOthers() throws Exception {
        String url = startReceiver();
        MovableClock clock = new MovableClock(Instant.now());
        McpServerAdapter source = adapter(url);
        source.start();
        Replica store =
                new Replica(McpEventSubscriptionStore.inMemory(), new ConcurrentHashMap<>(), "a");
        McpServerAdapter replica = replica(url, store, source);
        replica.getEvents().setClock(clock);
        replica.start();

        // Expire at +60s (the minimum TTL), ahead of the ones subscribed 30s later.
        List<String> expiring = new ArrayList<>();
        for (String user : List.of("alice", "carol", "dave", "erin")) {
            expiring.add(subscribeBriefly(user, replica, url));
        }
        clock.advance(Duration.ofSeconds(30));
        Set<String> live = new HashSet<>();
        for (String user : List.of("bob", "frank", "grace", "heidi")) {
            live.add(subscribeBriefly(user, replica, url));
        }
        while (received.poll(500, TimeUnit.MILLISECONDS) != null) {
            // the challenges
        }
        clock.advance(Duration.ofSeconds(40));
        store.unreadable.addAll(expiring);

        // Only a tick wakes a pump for an event emitted on another replica.
        source.getEvents().emit(ORDERS, Map.of("n", 1));
        Set<String> delivered = new HashSet<>();
        for (int i = 0; i < live.size(); i++) {
            Received got = next();
            assertEquals(Map.of("n", 1), got.json().get("data"));
            delivered.add(got.headers().get("x-mcp-subscription-id"));
        }
        assertEquals(live, delivered);
        for (String id : expiring) {
            assertTrue(replica.getEvents().runtime().delivers(id), id);
        }

        store.unreadable.clear();
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (expiring.stream().anyMatch(replica.getEvents().runtime()::delivers)
                && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        for (String id : expiring) {
            assertFalse(replica.getEvents().runtime().delivers(id), id);
        }
        for (String id : live) {
            assertTrue(replica.getEvents().runtime().delivers(id), id);
        }
    }

    // ---------------------------------------------------------------- helpers

    /** Subscribes {@code user} with the minimum TTL, giving the subscription's identifier. */
    private String subscribeBriefly(String user, McpServerAdapter adapter, String url)
            throws Exception {
        Map<String, Object> params = webhook(url, SECRET);
        params.put("ttlMs", 1000);
        return (String)
                McpEventsTestCase.result(
                                adapter.handle(
                                        as(
                                                user,
                                                McpEventsTestCase.request(
                                                        "events/subscribe", params, ORDERS))))
                        .get("id");
    }

    /** A clock that tests move forward. */
    private static final class MovableClock extends Clock {
        private volatile Instant now;

        MovableClock(Instant start) {
            now = start;
        }

        void advance(Duration by) {
            now = now.plus(by);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    /**
     * One replica's view of a store shared by several replicas, which leases each subscription to
     * the first replica that claims it; and, on the thread that arms it, a concurrent write by
     * another replica, made once on the next read or cursor update.
     */
    private static final class Replica implements McpEventSubscriptionStore {
        private final McpEventSubscriptionStore shared;
        private final Map<String, String> leases;
        private final String name;
        private volatile Thread racer;
        private volatile Runnable race;
        private volatile boolean refuse;
        private volatile boolean failGet;
        private volatile boolean failClaim;
        private final Set<String> unreadable = ConcurrentHashMap.newKeySet();

        Replica(McpEventSubscriptionStore shared, Map<String, String> leases, String name) {
            this.shared = shared;
            this.leases = leases;
            this.name = name;
        }

        void race(Runnable value) {
            race = value;
            racer = Thread.currentThread();
        }

        private void raced() {
            Runnable value = race;
            if (value != null && racer == Thread.currentThread()) {
                race = null;
                value.run();
            }
        }

        @Override
        public Mono<McpEventSubscription> get(String id) {
            if (failGet || unreadable.contains(id)) {
                return Mono.error(new IllegalStateException("store unreachable"));
            }
            return shared.get(id).doOnNext(_ -> raced());
        }

        @Override
        public Mono<Void> put(McpEventSubscription subscription) {
            return shared.put(subscription);
        }

        @Override
        public Mono<Boolean> delete(String id) {
            return shared.delete(id);
        }

        @Override
        public Flux<McpEventSubscription> list(String event) {
            return shared.list(event);
        }

        @Override
        public Mono<Void> updateCursor(String id, String cursor) {
            return Mono.defer(
                    () -> {
                        raced();
                        return shared.updateCursor(id, cursor);
                    });
        }

        @Override
        public Mono<Boolean> claim(String id) {
            if (failClaim) {
                return Mono.error(new IllegalStateException("store unreachable"));
            }
            return Mono.fromSupplier(
                    () -> !refuse && name.equals(leases.computeIfAbsent(id, _ -> name)));
        }
    }

    /** A replica on a shared store, reading the events of another replica if given. */
    private McpServerAdapter replica(
            String url, McpEventSubscriptionStore store, McpServerAdapter events) {
        McpServerAdapter adapter = adapter(url);
        adapter.getEvents().setSubscriptions(store);
        if (events != null) {
            adapter.getEvents().setSource(events.getEvents().getBuffer());
        }
        return adapter;
    }

    private String startReceiver() throws Exception {
        receiver =
                new Server(
                        new Context(),
                        Protocol.HTTP,
                        0,
                        new Restlet() {
                            @Override
                            public void handle(Request request, Response response) {
                                try {
                                    receive(request, response);
                                } catch (Exception e) {
                                    response.setStatus(Status.SERVER_ERROR_INTERNAL, e);
                                }
                            }
                        });
        receiver.start();
        return "http://127.0.0.1:" + receiver.getActualPort() + "/hook";
    }

    private void receive(Request request, Response response) throws Exception {
        Map<String, String> headers = new LinkedHashMap<>();
        for (var header : request.getHeaders()) {
            headers.put(header.getName().toLowerCase(java.util.Locale.ROOT), header.getValue());
        }
        Received got = new Received(headers, request.getEntity().getText());
        received.add(got);
        Map<String, Object> body = got.json();
        if ("verification".equals(body.get("type"))) {
            Object challenge = echo ? body.get("challenge") : "wrong";
            response.setEntity(
                    new StringRepresentation(
                            MAPPER.writeValueAsString(Map.of("challenge", challenge)),
                            MediaType.APPLICATION_JSON));
            return;
        }
        Integer status = statuses.poll();
        response.setStatus(status == null ? Status.SUCCESS_OK : Status.valueOf(status));
    }

    private Received next() throws Exception {
        Received got = received.poll(WAIT.toMillis(), TimeUnit.MILLISECONDS);
        assertNotNull(got, "no webhook request arrived");
        return got;
    }

    private McpServerAdapter adapter(String url) {
        McpServerAdapter adapter = new McpServerAdapter();
        adapters.add(adapter);
        adapter.getEvents().put(McpEventType.of(ORDERS, "New orders"));
        adapter.getEvents()
                .getAllowedCallbackOrigins()
                .add(McpWebhookSender.origin(java.net.URI.create(url)));
        adapter.getEvents().setCheckInterval(Duration.ofMillis(100));
        return adapter;
    }

    private static Map<String, Object> webhook(String url, String secret) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("name", ORDERS);
        params.put("delivery", Map.of("mode", "webhook", "url", url, "secret", secret));
        return params;
    }

    private static Response subscribe(McpServerAdapter adapter, String url, String secret)
            throws Exception {
        if (!adapter.isStarted()) {
            adapter.start();
        }
        return adapter.handle(
                as(
                        "alice",
                        McpEventsTestCase.request(
                                "events/subscribe", webhook(url, secret), ORDERS)));
    }

    private Response subscribeAs(String user, McpServerAdapter adapter, String url) {
        return adapter.handle(
                as(
                        user,
                        McpEventsTestCase.request(
                                "events/subscribe", webhook(url, SECRET), ORDERS)));
    }

    private static Request as(String user, Request request) {
        request.getClientInfo().setUser(new User(user));
        return request;
    }

    /** Verifies a delivery with the ext.crypto Standard Webhooks verifier and a secret. */
    private static void assertCryptoVerifies(Received request, String secret)
            throws WebhookVerificationException {
        new StandardWebhooks(secret)
                .verify(
                        request.header(StandardWebhooks.HEADER_ID),
                        request.header(StandardWebhooks.HEADER_TIMESTAMP),
                        request.header(StandardWebhooks.HEADER_SIGNATURE),
                        request.body().getBytes(StandardCharsets.UTF_8));
    }

    /** Checks one of the {@code v1} signatures against a secret, as a receiver would. */
    private static void assertSigned(Received request, String secret) throws Exception {
        byte[] key = Base64.getDecoder().decode(secret.substring("whsec_".length()));
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        String signed =
                request.header("webhook-id")
                        + "."
                        + request.header("webhook-timestamp")
                        + "."
                        + request.body();
        String expected =
                "v1,"
                        + Base64.getEncoder()
                                .encodeToString(
                                        mac.doFinal(signed.getBytes(StandardCharsets.UTF_8)));
        String header = request.header("webhook-signature");
        assertNotNull(header);
        assertTrue(List.of(header.split(" ")).contains(expected), header);
        long timestamp = Long.parseLong(request.header("webhook-timestamp"));
        assertTrue(Math.abs(Instant.now().getEpochSecond() - timestamp) < 60);
    }
}
