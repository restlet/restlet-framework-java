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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.data.Status;
import org.restlet.ext.crypto.DigestUtils;
import org.restlet.ext.crypto.StandardWebhooks;
import org.restlet.ext.mcp.internal.McpWebhookSignature;
import org.restlet.representation.StringRepresentation;

/** The endpoint of webhook subscriptions: signatures, timestamps, challenges and limits. */
class McpWebhookReceiverTestCase {
    private static final String SECRET = "whsec_MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw";
    private static final String OTHER = "whsec_" + Base64.getEncoder().encodeToString(new byte[32]);
    private static final String SUBSCRIPTION = "sub-1";
    private static final Instant NOW = Instant.parse("2026-12-20T10:00:00Z");

    private final List<McpWebhookReceiver.Received> received = new ArrayList<>();

    @Test
    void handsSignedMessagesToTheConsumer() throws Exception {
        McpWebhookReceiver receiver = receiver();
        String body = "{\"name\":\"order.created\",\"eventId\":\"e1\",\"data\":{\"n\":1}}";

        Response response = post(receiver, SECRET, NOW, body);
        assertEquals(Status.SUCCESS_NO_CONTENT, response.getStatus());
        assertEquals(1, received.size());
        McpWebhookReceiver.Received got = received.get(0);
        assertEquals("msg_1", got.webhookId());
        assertEquals("sub-1", got.subscriptionId());
        assertNull(got.type());
        assertEquals(Map.of("n", 1), got.body().get("data"));

        post(receiver, SECRET, NOW, "{\"type\":\"gap\",\"cursor\":\"c\"}");
        assertEquals("gap", received.get(1).type());
    }

    @Test
    void echoesTheVerificationChallenge() throws Exception {
        McpWebhookReceiver receiver = receiver();
        Response response =
                post(receiver, SECRET, NOW, "{\"type\":\"verification\",\"challenge\":\"abc\"}");
        assertEquals(Status.SUCCESS_OK, response.getStatus());
        assertEquals("{\"challenge\":\"abc\"}", response.getEntity().getText());
        assertTrue(received.isEmpty());

        assertEquals(
                Status.CLIENT_ERROR_BAD_REQUEST,
                post(receiver, SECRET, NOW, "{\"type\":\"verification\"}").getStatus());
    }

    @Test
    void refusesWrongSignaturesAndStaleTimestamps() {
        McpWebhookReceiver receiver = receiver();
        String body = "{\"name\":\"order.created\"}";
        assertEquals(
                Status.CLIENT_ERROR_UNAUTHORIZED, post(receiver, OTHER, NOW, body).getStatus());
        assertEquals(
                Status.CLIENT_ERROR_UNAUTHORIZED,
                post(receiver, SECRET, NOW.minus(Duration.ofMinutes(6)), body).getStatus());
        assertEquals(
                Status.CLIENT_ERROR_UNAUTHORIZED,
                post(receiver, SECRET, NOW.plus(Duration.ofMinutes(6)), body).getStatus());
        Request unsigned = new Request(Method.POST, "http://localhost/hook");
        unsigned.setEntity(new StringRepresentation(body, MediaType.APPLICATION_JSON));
        assertEquals(Status.CLIENT_ERROR_UNAUTHORIZED, handle(receiver, unsigned).getStatus());
        Request badTime = signed(SECRET, NOW, body);
        badTime.getHeaders().set("webhook-timestamp", "soon");
        assertEquals(Status.CLIENT_ERROR_UNAUTHORIZED, handle(receiver, badTime).getStatus());
        assertTrue(received.isEmpty());

        receiver.setTolerance(Duration.ofMinutes(10));
        assertEquals(
                Status.SUCCESS_NO_CONTENT,
                post(receiver, SECRET, NOW.minus(Duration.ofMinutes(6)), body).getStatus());
    }

    @Test
    void acceptsEverySecretOfARotation() {
        McpWebhookReceiver receiver = receiver();
        receiver.bind(SUBSCRIPTION, OTHER);
        String body = "{\"name\":\"order.created\"}";
        assertEquals(Status.SUCCESS_NO_CONTENT, post(receiver, OTHER, NOW, body).getStatus());
        assertEquals(Status.SUCCESS_NO_CONTENT, post(receiver, SECRET, NOW, body).getStatus());
        receiver.unbind(SUBSCRIPTION, SECRET);
        assertEquals(
                Status.CLIENT_ERROR_UNAUTHORIZED, post(receiver, SECRET, NOW, body).getStatus());
        receiver.forget(SUBSCRIPTION);
        assertEquals(
                Status.CLIENT_ERROR_UNAUTHORIZED, post(receiver, OTHER, NOW, body).getStatus());
        assertThrows(IllegalArgumentException.class, () -> receiver.register("secret"));
        assertThrows(IllegalArgumentException.class, () -> receiver.bind(SUBSCRIPTION, null));
    }

    @Test
    void bindsARegisteredSecretOnItsVerification() throws Exception {
        McpWebhookReceiver receiver = receiver();
        receiver.register(OTHER);
        String event = "{\"name\":\"order.created\"}";

        assertEquals(
                Status.SUCCESS_OK,
                post(
                                receiver,
                                OTHER,
                                NOW,
                                "{\"type\":\"verification\",\"challenge\":\"abc\"}",
                                "sub-2")
                        .getStatus());
        assertEquals(
                Status.SUCCESS_NO_CONTENT, post(receiver, OTHER, NOW, event, "sub-2").getStatus());
        assertEquals("sub-2", received.get(0).subscriptionId());
        // Bound to its subscription: no other subscription verifies with it.
        assertEquals(
                Status.CLIENT_ERROR_UNAUTHORIZED,
                post(receiver, OTHER, NOW, event, "sub-3").getStatus());
    }

    @Test
    void bindsARegisteredSecretOnAFirstDeliveryWithoutChallenge() {
        McpWebhookReceiver receiver = receiver();
        receiver.register(OTHER);
        String event = "{\"name\":\"order.created\"}";

        // A subscription already bound can't be claimed with a registered secret.
        assertEquals(
                Status.CLIENT_ERROR_UNAUTHORIZED,
                post(receiver, OTHER, NOW, event, SUBSCRIPTION).getStatus());
        assertEquals(
                Status.SUCCESS_NO_CONTENT, post(receiver, OTHER, NOW, event, "sub-2").getStatus());
        assertEquals(
                Status.CLIENT_ERROR_UNAUTHORIZED,
                post(receiver, OTHER, NOW, event, "sub-3").getStatus());
        assertEquals(1, received.size());
    }

    @Test
    void generatesAndWithdrawsRegisteredSecrets() {
        McpWebhookReceiver receiver = receiver();
        String generated = receiver.newSecret();
        assertTrue(McpWebhookSignature.isValidSecret(generated), generated);
        assertEquals(32, Base64.getDecoder().decode(generated.substring(6)).length);
        receiver.unregister(generated);
        assertEquals(
                Status.CLIENT_ERROR_UNAUTHORIZED,
                post(receiver, generated, NOW, "{\"name\":\"order.created\"}", "sub-2")
                        .getStatus());
    }

    @Test
    void answersGoneWhenTheConsumerRejects() {
        McpWebhookReceiver receiver =
                new McpWebhookReceiver(
                        null,
                        message -> {
                            throw new McpWebhookReceiver.Rejected("unknown subscription");
                        });
        receiver.setClock(Clock.fixed(NOW, ZoneOffset.UTC));
        receiver.bind(SUBSCRIPTION, SECRET);
        assertEquals(
                Status.CLIENT_ERROR_GONE,
                post(receiver, SECRET, NOW, "{\"name\":\"order.created\"}").getStatus());
    }

    @Test
    void refusesASecretOfAnotherSubscription() {
        McpWebhookReceiver receiver = receiver();
        receiver.bind("sub-2", OTHER);
        assertEquals(
                Status.CLIENT_ERROR_UNAUTHORIZED,
                post(receiver, OTHER, NOW, "{\"name\":\"order.created\"}").getStatus());
        assertTrue(received.isEmpty());
    }

    @Test
    void refusesOversizeBadAndNonPostRequests() {
        McpWebhookReceiver receiver = receiver();
        receiver.setMaxBodyBytes(64);
        assertEquals(
                Status.CLIENT_ERROR_REQUEST_ENTITY_TOO_LARGE,
                post(receiver, SECRET, NOW, "{\"pad\":\"" + "x".repeat(100) + "\"}").getStatus());
        assertEquals(
                Status.CLIENT_ERROR_BAD_REQUEST, post(receiver, SECRET, NOW, "[1]").getStatus());
        assertEquals(Status.CLIENT_ERROR_BAD_REQUEST, post(receiver, SECRET, NOW, "{").getStatus());
        Response get = handle(receiver, new Request(Method.GET, "http://localhost/hook"));
        assertEquals(Status.CLIENT_ERROR_METHOD_NOT_ALLOWED, get.getStatus());
        assertTrue(get.getAllowedMethods().contains(Method.POST));
        assertThrows(IllegalArgumentException.class, () -> receiver.setMaxBodyBytes(0));
        assertThrows(
                IllegalArgumentException.class,
                () -> receiver.setTolerance(Duration.ofSeconds(-1)));
    }

    @Test
    void answersAServerErrorWhenTheConsumerFails() {
        McpWebhookReceiver receiver =
                new McpWebhookReceiver(
                        null,
                        message -> {
                            throw new IllegalStateException("down");
                        });
        receiver.setClock(Clock.fixed(NOW, ZoneOffset.UTC));
        receiver.bind(SUBSCRIPTION, SECRET);
        assertEquals(
                Status.SERVER_ERROR_INTERNAL,
                post(receiver, SECRET, NOW, "{\"name\":\"order.created\"}").getStatus());
    }

    /**
     * A message signed by the ext.crypto signer, as any Standard Webhooks sender signs it, is
     * accepted, whatever the position of the subscription's signature among those of a rotation,
     * and refused once altered.
     */
    @Test
    void acceptsMessagesSignedByTheCryptoSigner() throws Exception {
        McpWebhookReceiver receiver = receiver();
        String body = "{\"name\":\"order.created\",\"eventId\":\"e1\"}";
        for (StandardWebhooks signer :
                List.of(
                        new StandardWebhooks(SECRET),
                        new StandardWebhooks(OTHER, SECRET),
                        new StandardWebhooks(SECRET, OTHER))) {
            Request request = new Request(Method.POST, "http://localhost/hook");
            request.setEntity(new StringRepresentation(body, MediaType.APPLICATION_JSON));
            signer.sign(request, "msg_crypto", NOW);
            request.getHeaders().set(McpEvents.SUBSCRIPTION_ID_HEADER, SUBSCRIPTION);
            assertEquals(Status.SUCCESS_NO_CONTENT, handle(receiver, request).getStatus());
        }
        assertEquals(3, received.size());
        assertEquals("msg_crypto", received.get(0).webhookId());

        Request altered = new Request(Method.POST, "http://localhost/hook");
        altered.setEntity(new StringRepresentation(body, MediaType.APPLICATION_JSON));
        new StandardWebhooks(SECRET).sign(altered, "msg_crypto", NOW);
        altered.getHeaders().set(McpEvents.SUBSCRIPTION_ID_HEADER, SUBSCRIPTION);
        altered.setEntity(new StringRepresentation(body + " ", MediaType.APPLICATION_JSON));
        assertEquals(Status.CLIENT_ERROR_UNAUTHORIZED, handle(receiver, altered).getStatus());
        assertEquals(3, received.size());
    }

    /**
     * A message with an empty {@code webhook-id}, which Standard Webhooks doesn't sign, is refused
     * even when its HMAC is right.
     */
    @Test
    void refusesAnEmptyWebhookId() {
        McpWebhookReceiver receiver = receiver();
        String body = "{\"name\":\"order.created\"}";
        long timestamp = NOW.getEpochSecond();
        byte[] hmac =
                DigestUtils.toHMacSha256(
                        ("." + timestamp + "." + body).getBytes(StandardCharsets.UTF_8),
                        StandardWebhooks.decodeSecret(SECRET));
        Request request = signed(SECRET, NOW, body);
        request.getHeaders().set("webhook-id", "");
        request.getHeaders()
                .set("webhook-signature", "v1," + Base64.getEncoder().encodeToString(hmac));
        assertEquals(Status.CLIENT_ERROR_UNAUTHORIZED, handle(receiver, request).getStatus());
        assertTrue(received.isEmpty());
    }

    private McpWebhookReceiver receiver() {
        McpWebhookReceiver receiver = new McpWebhookReceiver(null, received::add);
        receiver.setClock(Clock.fixed(NOW, ZoneOffset.UTC));
        receiver.bind(SUBSCRIPTION, SECRET);
        return receiver;
    }

    private static Response post(
            McpWebhookReceiver receiver, String secret, Instant at, String body) {
        return post(receiver, secret, at, body, SUBSCRIPTION);
    }

    private static Response post(
            McpWebhookReceiver receiver,
            String secret,
            Instant at,
            String body,
            String subscription) {
        Request request = signed(secret, at, body);
        request.getHeaders().set(McpEvents.SUBSCRIPTION_ID_HEADER, subscription);
        return handle(receiver, request);
    }

    private static Request signed(String secret, Instant at, String body) {
        Request request = new Request(Method.POST, "http://localhost/hook");
        request.setEntity(new StringRepresentation(body, MediaType.APPLICATION_JSON));
        long timestamp = at.getEpochSecond();
        request.getHeaders().set("webhook-id", "msg_1");
        request.getHeaders().set("webhook-timestamp", Long.toString(timestamp));
        request.getHeaders()
                .set(
                        "webhook-signature",
                        new StandardWebhooks(secret)
                                .sign("msg_1", timestamp, body.getBytes(StandardCharsets.UTF_8)));
        request.getHeaders().set(McpEvents.SUBSCRIPTION_ID_HEADER, SUBSCRIPTION);
        return request;
    }

    private static Response handle(McpWebhookReceiver receiver, Request request) {
        Response response = new Response(request);
        receiver.handle(request, response);
        return response;
    }
}
