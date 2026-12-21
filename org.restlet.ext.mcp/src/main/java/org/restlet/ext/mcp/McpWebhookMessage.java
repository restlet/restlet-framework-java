/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * One message for a webhook subscription of the MCP Events extension: an event, or a {@code gap} or
 * {@code terminated} control envelope. Its fields are plain data, so that a durable {@link
 * McpWebhookDelivery} can keep it and attempt it later, through {@link McpEvents#attempt}; it holds
 * no secret, the attempt reading the subscription's. Experimental.
 *
 * @param subscriptionId The subscription it goes to.
 * @param webhookId The {@code webhook-id}: unique per message, kept across retries, never derived
 *     from the event identifier, not empty.
 * @param type The control envelope type, {@code gap} or {@code terminated}, or null for an event.
 * @param body The JSON body.
 * @param position The subscription position once this message is settled, or null.
 */
public record McpWebhookMessage(
        String subscriptionId,
        String webhookId,
        String type,
        Map<String, Object> body,
        String position) {

    /** Creates a message. */
    public McpWebhookMessage {
        Objects.requireNonNull(subscriptionId, "subscriptionId");
        Objects.requireNonNull(webhookId, "webhookId");
        if (webhookId.isEmpty()) {
            // Standard Webhooks signs no message without an identifier.
            throw new IllegalArgumentException("webhookId must not be empty");
        }
        Objects.requireNonNull(body, "body");
        body = Collections.unmodifiableMap(new LinkedHashMap<>(body));
    }

    /**
     * Whether this message is an event, not a control envelope.
     *
     * @return True for an event.
     */
    public boolean isEvent() {
        return type == null;
    }
}
