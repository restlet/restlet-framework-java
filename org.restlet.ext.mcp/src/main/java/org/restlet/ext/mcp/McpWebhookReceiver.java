/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.TypeRef;
import java.io.IOException;
import java.io.InputStream;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.logging.Level;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.data.Status;
import org.restlet.ext.crypto.StandardWebhooks;
import org.restlet.ext.mcp.internal.McpWebhookSignature;
import org.restlet.representation.Representation;
import org.restlet.representation.StringRepresentation;

/**
 * The endpoint of MCP Events webhook subscriptions ({@link McpEvents#EXTENSION_ID}, SEP-3415): it
 * checks the Standard Webhooks signature and timestamp of each POST, answers the server's
 * verification challenge, and hands the other messages (events, {@code gap} and {@code terminated})
 * to a consumer.
 *
 * <p>Secrets are picked by the {@code X-MCP-Subscription-Id} of each message, as SEP-3415 says, so
 * that a server can't sign for another server's subscription: {@link #register(String) register} a
 * secret before giving it to {@link McpEventsClient#subscribe}, and the first message signed with
 * it, the verification challenge or, when the server skips it, a delivery, binds it to the id of
 * its subscription, unless that id has secrets already. {@link #bind(String, String) Binding} the
 * id returned by the subscription does the same. To rotate it, {@link #bind(String, String) bind}
 * the new secret before subscribing again with it, then {@link #unbind(String, String) unbind} the
 * old one once the server's grace window is over.
 *
 * <p>Answers 401 to a message whose signature or timestamp doesn't check, 413 past the size limit,
 * 400 to a body that isn't a JSON object, 410 when the consumer throws {@link Rejected}, 500 when
 * it fails otherwise, so that the server delivers again, and 204 otherwise. A message can be
 * delivered more than once: the consumer drops the {@link Received#webhookId() webhookId} it has
 * already seen. Experimental.
 */
public class McpWebhookReceiver extends Restlet {
    private static final TypeRef<Map<String, Object>> MAP = new TypeRef<>() {};

    private static final SecureRandom RANDOM = new SecureRandom();

    /**
     * Thrown by the consumer to refuse a message for good: answered {@code 410 Gone}, which the
     * server doesn't retry, where another exception is answered 500 and retried.
     */
    public static class Rejected extends RuntimeException {
        private static final long serialVersionUID = 1L;

        /**
         * Creates a refusal.
         *
         * @param message Why.
         */
        public Rejected(String message) {
            super(message);
        }
    }

    /**
     * A signed message.
     *
     * @param webhookId The {@code webhook-id}, the same on each delivery of the message.
     * @param subscriptionId The {@code X-MCP-Subscription-Id}.
     * @param body The message: an event, with {@code name}, {@code eventId}, {@code timestamp},
     *     {@code data} and {@code cursor}, or a {@code type} of {@code gap} or {@code terminated}.
     */
    public record Received(String webhookId, String subscriptionId, Map<String, Object> body) {

        /**
         * The type of control message.
         *
         * @return {@code gap}, {@code terminated}, or null for an event.
         */
        public String type() {
            return body.get("type") instanceof String type ? type : null;
        }
    }

    private final Consumer<Received> consumer;

    /** The secrets registered and not yet bound to a subscription. */
    private final Set<String> unbound = new LinkedHashSet<>();

    /** The secrets of each subscription, by id. */
    private final Map<String, Set<String>> bound = new ConcurrentHashMap<>();

    private volatile Duration tolerance = Duration.ofMinutes(5);
    private volatile int maxBodyBytes = 1024 * 1024;
    private volatile McpJsonMapper jsonMapper = McpJsonDefaults.getMapper();
    private volatile Clock clock = Clock.systemUTC();

    /**
     * Creates a receiver.
     *
     * @param context The context, or null.
     * @param consumer Given each message, verification challenges excepted.
     */
    public McpWebhookReceiver(Context context, Consumer<Received> consumer) {
        super(context);
        this.consumer = Objects.requireNonNull(consumer, "consumer");
    }

    /**
     * Generates a secret from a CSPRNG, 32 bytes as SEP-3415 advises, and registers it: the one to
     * give to {@link McpEventsClient#subscribe}.
     *
     * @return The secret, {@code whsec_} and the base64 of its bytes.
     */
    public String newSecret() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        String secret = StandardWebhooks.SECRET_PREFIX + Base64.getEncoder().encodeToString(bytes);
        register(secret);
        return secret;
    }

    /**
     * Registers a secret about to be given to {@link McpEventsClient#subscribe}: the first message
     * of the subscription binds it to the subscription's id. {@link #newSecret()} generates one.
     *
     * @param secret The secret, {@code whsec_} and the base64 of 24 to 64 bytes.
     */
    public void register(String secret) {
        check(secret);
        synchronized (unbound) {
            unbound.add(secret);
        }
    }

    /**
     * Withdraws a registered secret that no subscription took, such as after a failed subscribe.
     *
     * @param secret The secret.
     */
    public void unregister(String secret) {
        synchronized (unbound) {
            unbound.remove(secret);
        }
    }

    /**
     * Binds a secret to a subscription, besides those it has, such as the new secret of a rotation
     * before subscribing again with it.
     *
     * @param subscriptionId The subscription id.
     * @param secret The secret.
     */
    public void bind(String subscriptionId, String secret) {
        Objects.requireNonNull(subscriptionId, "subscriptionId");
        check(secret);
        synchronized (unbound) {
            unbound.remove(secret);
            bound.computeIfAbsent(subscriptionId, _ -> ConcurrentHashMap.newKeySet()).add(secret);
        }
    }

    /**
     * Stops accepting a secret for a subscription, such as the old secret of a rotation.
     *
     * @param subscriptionId The subscription id.
     * @param secret The secret.
     */
    public void unbind(String subscriptionId, String secret) {
        synchronized (unbound) {
            Set<String> secrets = bound.get(subscriptionId);
            if (secrets != null) {
                secrets.remove(secret);
                if (secrets.isEmpty()) {
                    bound.remove(subscriptionId);
                }
            }
        }
    }

    /**
     * Forgets a subscription and its secrets, such as once unsubscribed.
     *
     * @param subscriptionId The subscription id.
     */
    public void forget(String subscriptionId) {
        synchronized (unbound) {
            bound.remove(subscriptionId);
        }
    }

    private static void check(String secret) {
        if (!McpWebhookSignature.isValidSecret(secret)) {
            throw new IllegalArgumentException("Invalid webhook secret");
        }
    }

    /**
     * Sets how far a message's timestamp may be from now, against replays. Five minutes by default.
     *
     * @param value The tolerance.
     */
    public void setTolerance(Duration value) {
        if (value.isNegative()) {
            throw new IllegalArgumentException("tolerance must not be negative");
        }
        tolerance = value;
    }

    /**
     * Sets the largest body read, 1 MiB by default.
     *
     * @param value The limit in bytes.
     */
    public void setMaxBodyBytes(int value) {
        if (value <= 0) {
            throw new IllegalArgumentException("maxBodyBytes must be positive");
        }
        maxBodyBytes = value;
    }

    /**
     * Sets the JSON mapper reading the messages.
     *
     * @param value The mapper.
     */
    public void setJsonMapper(McpJsonMapper value) {
        jsonMapper = Objects.requireNonNull(value, "jsonMapper");
    }

    /** Sets the clock checking timestamps, for tests. */
    void setClock(Clock value) {
        clock = Objects.requireNonNull(value, "clock");
    }

    @Override
    public void handle(Request request, Response response) {
        super.handle(request, response);
        if (!Method.POST.equals(request.getMethod())) {
            response.setStatus(Status.CLIENT_ERROR_METHOD_NOT_ALLOWED);
            response.getAllowedMethods().add(Method.POST);
            return;
        }
        String id = request.getHeaders().getFirstValue(StandardWebhooks.HEADER_ID, true);
        String sent = request.getHeaders().getFirstValue(StandardWebhooks.HEADER_TIMESTAMP, true);
        String signature =
                request.getHeaders().getFirstValue(StandardWebhooks.HEADER_SIGNATURE, true);
        String subscription =
                request.getHeaders().getFirstValue(McpEvents.SUBSCRIPTION_ID_HEADER, true);
        if (id == null || sent == null || signature == null || subscription == null) {
            response.setStatus(Status.CLIENT_ERROR_UNAUTHORIZED);
            return;
        }
        long timestamp;
        try {
            timestamp = Long.parseLong(sent.trim());
        } catch (NumberFormatException _) {
            response.setStatus(Status.CLIENT_ERROR_UNAUTHORIZED);
            return;
        }
        long now = clock.instant().getEpochSecond();
        if (Math.abs(now - timestamp) > tolerance.toSeconds()) {
            response.setStatus(Status.CLIENT_ERROR_UNAUTHORIZED);
            return;
        }
        byte[] body = read(request.getEntity());
        if (body == null) {
            response.setStatus(Status.CLIENT_ERROR_REQUEST_ENTITY_TOO_LARGE);
            return;
        }
        Set<String> own = bound.get(subscription);
        String secret =
                own == null ? null : McpWebhookSignature.match(signature, own, id, timestamp, body);
        boolean pending = false;
        if (own == null) {
            // A first message names an id not bound yet: the registered secrets are tried.
            secret = McpWebhookSignature.match(signature, unbound(), id, timestamp, body);
            pending = secret != null;
        }
        if (secret == null) {
            response.setStatus(Status.CLIENT_ERROR_UNAUTHORIZED);
            return;
        }
        Map<String, Object> message;
        try {
            message = jsonMapper.readValue(body, MAP);
        } catch (IOException | RuntimeException _) {
            message = null;
        }
        if (message == null) {
            response.setStatus(Status.CLIENT_ERROR_BAD_REQUEST);
            return;
        }
        if ("verification".equals(message.get("type"))) {
            if (answer(response, message.get("challenge")) && pending) {
                claim(subscription, secret);
            }
            return;
        }
        if (pending) {
            // The server skipped the challenge, such as for an endpoint it verified before.
            claim(subscription, secret);
        }
        try {
            consumer.accept(new Received(id, subscription, message));
            response.setStatus(Status.SUCCESS_NO_CONTENT);
        } catch (Rejected e) {
            response.setStatus(Status.CLIENT_ERROR_GONE);
        } catch (RuntimeException e) {
            getLogger().log(Level.WARNING, "Unable to consume an MCP webhook message", e);
            response.setStatus(Status.SERVER_ERROR_INTERNAL);
        }
    }

    /** Binds a registered secret to a subscription that has none yet. */
    private void claim(String subscriptionId, String secret) {
        synchronized (unbound) {
            if (unbound.remove(secret) && !bound.containsKey(subscriptionId)) {
                bound.computeIfAbsent(subscriptionId, _ -> ConcurrentHashMap.newKeySet())
                        .add(secret);
            }
        }
    }

    private Collection<String> unbound() {
        synchronized (unbound) {
            return List.copyOf(unbound);
        }
    }

    /** Echoes a verification challenge: true once answered. */
    private boolean answer(Response response, Object challenge) {
        if (!(challenge instanceof String text)) {
            response.setStatus(Status.CLIENT_ERROR_BAD_REQUEST);
            return false;
        }
        try {
            response.setEntity(
                    new StringRepresentation(
                            jsonMapper.writeValueAsString(Map.of("challenge", text)),
                            MediaType.APPLICATION_JSON));
            response.setStatus(Status.SUCCESS_OK);
            return true;
        } catch (IOException e) {
            throw new IllegalStateException("Unable to write a challenge answer", e);
        }
    }

    /** The body, empty when none, or null past the limit. */
    private byte[] read(Representation entity) {
        if (entity == null) {
            return new byte[0];
        }
        int limit = maxBodyBytes;
        if (entity.getSize() > limit) {
            entity.release();
            return null;
        }
        try (InputStream input = entity.getStream()) {
            if (input == null) {
                return new byte[0];
            }
            byte[] bytes = input.readNBytes(limit + 1);
            return bytes.length > limit ? null : bytes;
        } catch (IOException _) {
            return new byte[0];
        }
    }
}
