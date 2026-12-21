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
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.logging.Level;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.data.Status;
import org.restlet.ext.mcp.internal.McpWebhookSignature;
import org.restlet.representation.Representation;
import org.restlet.representation.StringRepresentation;

/**
 * The endpoint of MCP Events webhook subscriptions ({@link McpEvents#EXTENSION_ID}, SEP-3415): it
 * checks the Standard Webhooks signature and timestamp of each POST, answers the server's
 * verification challenge, and hands the other messages (events, {@code gap} and {@code terminated})
 * to a consumer.
 *
 * <p>Answers 401 to a message whose signature or timestamp doesn't check, 413 past the size limit,
 * 400 to a body that isn't a JSON object, 500 when the consumer fails, so that the server delivers
 * again, and 204 otherwise. A message can be delivered more than once: the consumer drops the
 * {@link Received#webhookId() webhookId} it has already seen. Experimental.
 */
public class McpWebhookReceiver extends Restlet {
    private static final TypeRef<Map<String, Object>> MAP = new TypeRef<>() {};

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
    private volatile List<String> secrets;
    private volatile Duration tolerance = Duration.ofMinutes(5);
    private volatile int maxBodyBytes = 1024 * 1024;
    private volatile McpJsonMapper jsonMapper = McpJsonDefaults.getMapper();
    private volatile Clock clock = Clock.systemUTC();

    /**
     * Creates a receiver.
     *
     * @param context The context, or null.
     * @param secrets The secrets accepted, the ones given to {@link McpEventsClient#subscribe}.
     * @param consumer Given each message, verification challenges excepted.
     */
    public McpWebhookReceiver(Context context, List<String> secrets, Consumer<Received> consumer) {
        super(context);
        setSecrets(secrets);
        this.consumer = Objects.requireNonNull(consumer, "consumer");
    }

    /**
     * Replaces the secrets accepted, to rotate them: the server signs with the new secret once
     * subscribed again with it, so both are accepted in between.
     *
     * @param value The secrets, each {@code whsec_} and the base64 of 24 to 64 bytes.
     */
    public void setSecrets(List<String> value) {
        List<String> copy = List.copyOf(value);
        if (copy.isEmpty()) {
            throw new IllegalArgumentException("A webhook receiver needs a secret");
        }
        for (String secret : copy) {
            if (!McpWebhookSignature.isValidSecret(secret)) {
                throw new IllegalArgumentException("Invalid webhook secret");
            }
        }
        secrets = copy;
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
        String id = request.getHeaders().getFirstValue("webhook-id", true);
        String sent = request.getHeaders().getFirstValue("webhook-timestamp", true);
        String signature = request.getHeaders().getFirstValue("webhook-signature", true);
        if (id == null || sent == null || signature == null) {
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
        if (!McpWebhookSignature.verify(signature, secrets, id, timestamp, body)) {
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
            answer(response, message.get("challenge"));
            return;
        }
        try {
            consumer.accept(
                    new Received(
                            id,
                            request.getHeaders()
                                    .getFirstValue(McpEvents.SUBSCRIPTION_ID_HEADER, true),
                            message));
            response.setStatus(Status.SUCCESS_NO_CONTENT);
        } catch (RuntimeException e) {
            getLogger().log(Level.WARNING, "Unable to consume an MCP webhook message", e);
            response.setStatus(Status.SERVER_ERROR_INTERNAL);
        }
    }

    /** Echoes a verification challenge. */
    private void answer(Response response, Object challenge) {
        if (!(challenge instanceof String text)) {
            response.setStatus(Status.CLIENT_ERROR_BAD_REQUEST);
            return;
        }
        try {
            response.setEntity(
                    new StringRepresentation(
                            jsonMapper.writeValueAsString(Map.of("challenge", text)),
                            MediaType.APPLICATION_JSON));
            response.setStatus(Status.SUCCESS_OK);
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
