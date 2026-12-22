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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.server.McpHeaders;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.net.ssl.SSLException;
import org.junit.jupiter.api.Test;
import org.restlet.ext.mcp.internal.McpCallbackAddresses;
import org.restlet.ext.mcp.internal.McpCanonicalJson;
import org.restlet.ext.mcp.internal.McpParamHeaders;
import org.restlet.ext.mcp.internal.McpWebhookSignature;

/** The building blocks of the MCP Events extension, without a server. */
class McpEventsUnitTestCase {
    private static final String SECRET = "whsec_MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw";

    /** Only globally routable addresses may be called back. */
    @Test
    void callbackAddressesMustBeGlobal() throws Exception {
        for (String local :
                List.of(
                        "127.0.0.1",
                        "10.1.2.3",
                        "172.16.0.1",
                        "192.168.1.1",
                        "169.254.169.254",
                        "100.64.0.1",
                        "0.0.0.0",
                        "224.0.0.1",
                        "255.255.255.255",
                        "192.0.2.1",
                        "198.18.0.1",
                        "::1",
                        "::",
                        "fe80::1",
                        "fc00::1",
                        "ff02::1",
                        "::ffff:127.0.0.1",
                        "64:ff9b::a00:1",
                        "2001:db8::1",
                        "3fff::1")) {
            assertFalse(McpCallbackAddresses.isGlobal(InetAddress.getByName(local)), local);
        }
        for (String global : List.of("8.8.8.8", "1.1.1.1", "2606:4700::1111")) {
            assertTrue(McpCallbackAddresses.isGlobal(InetAddress.getByName(global)), global);
        }
    }

    /** Secrets are whsec_ and base64 of 24 to 64 bytes. */
    @Test
    void secretsAreChecked() {
        assertTrue(McpWebhookSignature.isValidSecret(SECRET));
        assertTrue(
                McpWebhookSignature.isValidSecret(
                        "whsec_" + Base64.getEncoder().encodeToString(new byte[64])));
        assertFalse(
                McpWebhookSignature.isValidSecret(
                        "whsec_" + Base64.getEncoder().encodeToString(new byte[23])));
        assertFalse(
                McpWebhookSignature.isValidSecret(
                        "whsec_" + Base64.getEncoder().encodeToString(new byte[65])));
        assertFalse(McpWebhookSignature.isValidSecret("MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw"));
        assertFalse(McpWebhookSignature.isValidSecret("whsec_!!!"));
        assertFalse(McpWebhookSignature.isValidSecret(null));
    }

    /** The Standard Webhooks test vector picks its secret, among others, in any position. */
    @Test
    void signaturesFollowStandardWebhooks() {
        byte[] body = "{\"test\": 2432232314}".getBytes(StandardCharsets.UTF_8);
        String id = "msg_p5jXN8AQM9LWM0D4loKWxJek";
        String vector = "v1,g0hM9SsE+OTPJTGt/tmIKtSyZlE3uFJELVlNIOLJ1OE=";
        String other = "whsec_" + Base64.getEncoder().encodeToString(new byte[32]);
        assertEquals(
                SECRET, McpWebhookSignature.match(vector, List.of(SECRET), id, 1614265330, body));
        assertEquals(
                SECRET,
                McpWebhookSignature.match(
                        "v2a,AAAA  v1,AAAA " + vector + " ",
                        List.of(other, SECRET),
                        id,
                        1614265330,
                        body));
        assertNull(McpWebhookSignature.match(vector, List.of(other), id, 1614265330, body));
        assertNull(McpWebhookSignature.match(vector, List.of(SECRET), id, 1614265331, body));
        assertNull(
                McpWebhookSignature.match(
                        vector.substring(3), List.of(SECRET), id, 1614265330, body));
        assertNull(McpWebhookSignature.match(null, List.of(SECRET), id, 1614265330, body));
        assertNull(McpWebhookSignature.match(vector, List.of(SECRET), "", 1614265330, body));
    }

    /** A webhook message needs a webhook-id, which Standard Webhooks signs. */
    @Test
    void webhookMessagesNeedAnId() {
        assertEquals(
                "msg_1", new McpWebhookMessage("sub-1", "msg_1", null, Map.of(), null).webhookId());
        assertThrows(
                IllegalArgumentException.class,
                () -> new McpWebhookMessage("sub-1", "", null, Map.of(), null));
    }

    /** Canonical JSON sorts keys at every depth. */
    @Test
    void canonicalJsonSortsKeys() {
        Map<String, Object> first = new LinkedHashMap<>();
        first.put("b", 1);
        first.put("a", Map.of("y", 1, "x", List.of(Map.of("d", 1, "c", 2))));
        Map<String, Object> second = new LinkedHashMap<>();
        second.put("a", Map.of("x", List.of(Map.of("c", 2, "d", 1)), "y", 1));
        second.put("b", 1);

        String canonical = McpCanonicalJson.of(McpJsonDefaults.getMapper(), first);
        assertEquals(canonical, McpCanonicalJson.of(McpJsonDefaults.getMapper(), second));
        assertEquals("{\"a\":{\"x\":[{\"c\":2,\"d\":1}],\"y\":1},\"b\":1}", canonical);
    }

    /** Outcomes keep their categories consistent. */
    @Test
    void outcomesAreChecked() {
        assertTrue(McpWebhookOutcome.DELIVERED.delivered());
        assertEquals("timeout", McpWebhookOutcome.failed("timeout", true).error());
        assertThrows(IllegalArgumentException.class, () -> McpWebhookOutcome.failed("nope", true));
        assertThrows(IllegalArgumentException.class, () -> new McpWebhookOutcome(true, true, null));
        assertThrows(
                IllegalArgumentException.class,
                () -> new McpWebhookOutcome(true, false, "timeout"));
        assertThrows(
                IllegalArgumentException.class, () -> new McpWebhookOutcome(false, true, null));
    }

    /** Answers map to outcomes: 2xx delivered, 410 and 413 final, the rest retried. */
    @Test
    void answersMapToOutcomes() {
        assertEquals(
                McpWebhookOutcome.DELIVERED,
                McpWebhookSender.outcome(new McpWebhookSender.Answer(204, null, null)));
        assertEquals(
                McpWebhookOutcome.failed("http_4xx", false),
                McpWebhookSender.outcome(new McpWebhookSender.Answer(410, null, null)));
        assertEquals(
                McpWebhookOutcome.failed("http_4xx", false),
                McpWebhookSender.outcome(new McpWebhookSender.Answer(413, null, null)));
        assertEquals(
                McpWebhookOutcome.failed("http_4xx", true),
                McpWebhookSender.outcome(new McpWebhookSender.Answer(429, null, null)));
        assertEquals(
                McpWebhookOutcome.failed("http_5xx", true),
                McpWebhookSender.outcome(new McpWebhookSender.Answer(503, null, null)));
        assertEquals(
                McpWebhookOutcome.failed("timeout", true),
                McpWebhookSender.outcome(McpWebhookSender.Answer.failed("timeout")));
        assertEquals("tls_error", McpWebhookSender.category(new SSLException("x")));
        assertEquals(
                "timeout",
                McpWebhookSender.category(new RuntimeException(new SocketTimeoutException())));
        assertEquals("connection_refused", McpWebhookSender.category(null));
        assertEquals(
                "https://example.com:8443",
                McpWebhookSender.origin(URI.create("HTTPS://Example.COM:8443/hook")));
    }

    /** Local addresses are refused before dialling, unless their origin is allowed. */
    @Test
    void theSenderChecksAddresses() {
        McpWebhookSender sender =
                new McpWebhookSender(
                        null,
                        java.util.Set.of("http://127.0.0.1:9"),
                        Duration.ofSeconds(1),
                        java.time.Clock.systemUTC());
        assertNull(sender.checkAddress(URI.create("http://127.0.0.1:9/hook")));
        assertEquals("connection_refused", sender.checkAddress(URI.create("http://8.8.8.8/hook")));
        assertEquals(
                "connection_refused", sender.checkAddress(URI.create("https://127.0.0.1/hook")));
        assertEquals("connection_refused", sender.checkAddress(URI.create("https://[::1]/hook")));
        assertEquals(
                "connection_refused",
                sender.post(
                                URI.create("https://10.0.0.1/hook"),
                                "msg_1",
                                new byte[0],
                                List.of(SECRET),
                                "sub_1",
                                false)
                        .error());
    }

    /** Subscriptions expire, rotate their secrets with a grace, and hide them. */
    @Test
    void subscriptionsRotateAndExpire() {
        Instant now = Instant.parse("2026-12-20T10:00:00Z");
        McpEventSubscription subscription =
                new McpEventSubscription(
                        "sub_1",
                        "alice",
                        "order.created",
                        Map.of(),
                        "https://example.com/h",
                        SECRET,
                        null,
                        null,
                        now.plusSeconds(60),
                        now,
                        "c1");
        assertFalse(subscription.isExpired(now));
        assertTrue(subscription.isExpired(now.plusSeconds(60)));
        assertFalse(subscription.withExpiry(null).isExpired(now.plusSeconds(1_000_000)));
        assertEquals(List.of(SECRET), subscription.signingSecrets(now));

        String other = "whsec_" + Base64.getEncoder().encodeToString(new byte[32]);
        McpEventSubscription rotated = subscription.withSecret(other, now.plusSeconds(300));
        assertEquals(List.of(other, SECRET), rotated.signingSecrets(now));
        assertEquals(List.of(other), rotated.signingSecrets(now.plusSeconds(301)));
        assertEquals(List.of(SECRET), subscription.withSecret(SECRET, now).signingSecrets(now));
        assertEquals("c2", subscription.withCursor("c2").cursor());
        assertFalse(rotated.toString().contains("whsec_"), rotated.toString());
    }

    /** The in-memory store keeps subscriptions by id and lists them by name. */
    @Test
    void theInMemoryStoreWorks() {
        McpEventSubscriptionStore store = McpEventSubscriptionStore.inMemory();
        Instant now = Instant.now();
        McpEventSubscription subscription =
                new McpEventSubscription(
                        "sub_1",
                        "alice",
                        "a",
                        Map.of(),
                        "https://x/h",
                        SECRET,
                        null,
                        null,
                        null,
                        now,
                        null);
        store.put(subscription).block();
        assertEquals(subscription, store.get("sub_1").block());
        assertEquals(List.of(subscription), store.list("a").collectList().block());
        assertEquals(List.of(), store.list("b").collectList().block());
        assertFalse(store.isDurable());
        assertTrue(store.delete("sub_1").block());
        assertFalse(store.delete("sub_1").block());
        assertNull(store.get("sub_1").block());
    }

    /** Event types and pages keep their defaults and copies. */
    @Test
    void typesAndPagesHaveDefaults() {
        McpEventType type = McpEventType.of("a", "A");
        assertEquals(Map.of("type", "object"), type.inputSchema());
        assertEquals(Map.of("type", "object"), type.payloadSchema());
        assertTrue(type.offers(McpEventMode.POLL));
        assertTrue(type.offers(McpEventMode.PUSH));
        assertTrue(type.offers(McpEventMode.WEBHOOK));
        McpEventType poll = type.withDelivery(java.util.Set.of(McpEventMode.POLL));
        assertFalse(poll.offers(McpEventMode.PUSH));
        assertFalse(type.sameDescriptor(poll));
        assertTrue(type.sameDescriptor(type.withFilter((event, args, ctx) -> event)));
        assertThrows(IllegalArgumentException.class, () -> McpEventType.of("", null));
        assertThrows(IllegalArgumentException.class, () -> type.withDelivery(java.util.Set.of()));

        McpEventPage page =
                McpEventPage.at("c").asTruncated().withMore().withNextPoll(Duration.ofSeconds(5));
        assertTrue(page.truncated());
        assertTrue(page.hasMore());
        assertEquals(5000L, page.nextPollMs());
        assertEquals(List.of(), page.events());
        assertEquals("c", page.gapCursor());
        assertEquals("s", McpEventPage.at("c").asTruncatedFrom("s").gapCursor());

        McpEvent event = McpEvent.of("e1", Instant.EPOCH, Map.of("a", 1));
        assertEquals("c9", event.withCursor("c9").cursor());
        assertEquals(Map.of("b", 2), event.withData(Map.of("b", 2)).data());
        assertNotEquals(event, event.withCursor("c9"));
        assertEquals("poll", McpEventMode.POLL.wireName());
    }

    /** The error factories carry the data SEP-3415 defines. */
    @Test
    void errorsCarryTheirData() {
        assertEquals(
                Map.of("limit", "streams", "max", 3),
                McpEventErrors.resourceExhausted("streams", 3).error().data());
        assertEquals(
                Map.of("reason", "timeout"),
                McpEventErrors.callbackEndpoint("timeout").error().data());
        assertEquals(
                Map.of("feature", "inputSchema", "reason", "schema_changed"),
                McpEventErrors.schemaChanged("inputSchema").error().data());
        assertEquals(McpEventErrors.FORBIDDEN, McpEventErrors.forbidden(null).error().code());
        assertTrue(McpEventErrors.isTerminal(McpEventErrors.FORBIDDEN));
        assertFalse(McpEventErrors.isTerminal(-32603));
    }

    /**
     * Mcp-Param headers can't be checked without the transport's headers: annotated arguments then
     * fail as an internal error, and a schema without annotations needs none.
     */
    @Test
    void paramHeadersNeedTheTransportsHeaders() {
        Map<String, Object> annotated =
                Map.of(
                        "type",
                        "object",
                        "properties",
                        Map.of("region", Map.of("type", "string", "x-mcp-header", "Region")));
        Map<String, Object> arguments = Map.of("region", "eu");

        McpException missing =
                assertThrows(
                        McpException.class,
                        () -> McpParamHeaders.mismatch("event e", annotated, arguments, null));
        assertEquals(-32603, missing.error().code());
        assertNull(McpParamHeaders.mismatch("event e", Map.of("type", "object"), arguments, null));
        assertNull(
                McpParamHeaders.mismatch("event e", annotated, arguments, McpHeaders.NOT_MIRRORED));
        assertNull(
                McpParamHeaders.mismatch(
                        "event e",
                        annotated,
                        arguments,
                        McpHeaders.builder().paramHeader("region", "eu").build()));
        assertEquals(
                "Mcp-Param-Region header is malformed",
                McpParamHeaders.mismatch(
                        "event e",
                        annotated,
                        arguments,
                        McpHeaders.builder().paramHeader("Region", null).build()));
    }

    /**
     * A store's cursor update changes the cursor alone, by default through get and put, and leaves
     * a missing subscription missing; a store claims every subscription by default.
     */
    @Test
    void storesUpdateTheCursorAloneAndClaimByDefault() {
        McpEventSubscriptionStore memory = McpEventSubscriptionStore.inMemory();
        McpEventSubscriptionStore plain =
                new McpEventSubscriptionStore() {
                    @Override
                    public reactor.core.publisher.Mono<McpEventSubscription> get(String id) {
                        return memory.get(id);
                    }

                    @Override
                    public reactor.core.publisher.Mono<Void> put(
                            McpEventSubscription subscription) {
                        return memory.put(subscription);
                    }

                    @Override
                    public reactor.core.publisher.Mono<Boolean> delete(String id) {
                        return memory.delete(id);
                    }

                    @Override
                    public reactor.core.publisher.Flux<McpEventSubscription> list(String name) {
                        return memory.list(name);
                    }
                };
        Instant now = Instant.parse("2026-12-22T10:00:00Z");
        McpEventSubscription subscription =
                new McpEventSubscription(
                        "sub_1",
                        "alice",
                        "order.created",
                        Map.of(),
                        "https://example.com/hook",
                        SECRET,
                        null,
                        null,
                        now.plusSeconds(3600),
                        now,
                        "c1");
        for (McpEventSubscriptionStore store : List.of(memory, plain)) {
            store.put(subscription).block();
            store.updateCursor("sub_1", "c2").block();
            assertEquals(subscription.withCursor("c2"), store.get("sub_1").block());
            store.updateCursor("sub_1", "c2").block();
            assertEquals("c2", store.get("sub_1").block().cursor());
            assertTrue(store.delete("sub_1").block());
            store.updateCursor("sub_1", "c3").block();
            assertNull(store.get("sub_1").block());
            assertTrue(store.claim("sub_1").block());
        }
    }
}
