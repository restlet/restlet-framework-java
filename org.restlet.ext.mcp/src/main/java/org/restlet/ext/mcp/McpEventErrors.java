/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp;

import io.modelcontextprotocol.modern.McpException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The errors of the MCP Events extension (SEP-3415), as JSON-RPC errors a {@link McpEventSource} or
 * an authorizer may throw, and the adapter answers with. Experimental.
 */
public final class McpEventErrors {

    /** {@code InvalidParams}: the request is statically invalid. */
    public static final int INVALID_PARAMS = -32602;

    /**
     * {@code HeaderMismatch}: the {@code Mcp-Name} header doesn't mirror {@code params.name}, or an
     * {@code Mcp-Param-*} header doesn't mirror the argument its {@code x-mcp-header} annotation
     * names.
     */
    public static final int HEADER_MISMATCH = -32020;

    /** {@code NotFound}: an unknown event type, or no subscription matching on unsubscribe. */
    public static final int NOT_FOUND = -32023;

    /** {@code Forbidden}: the principal may not use this event with these arguments. */
    public static final int FORBIDDEN = -32024;

    /** {@code ResourceExhausted}: a server limit or quota was reached. */
    public static final int RESOURCE_EXHAUSTED = -32025;

    /** {@code Unsupported}: a well-formed request for something not offered here. */
    public static final int UNSUPPORTED = -32026;

    /**
     * {@code CallbackEndpointError}: the webhook endpoint failed verification or is unreachable.
     */
    public static final int CALLBACK_ENDPOINT_ERROR = -32027;

    private McpEventErrors() {}

    /**
     * An unknown event type.
     *
     * @param name The event name.
     * @return The error, with {@code data.kind} {@code event}.
     */
    public static McpException unknownEvent(String name) {
        return new McpException(NOT_FOUND, "Unknown event type: " + name, Map.of("kind", "event"));
    }

    /**
     * A removed event type, ending its subscriptions.
     *
     * @return The error, with {@code data.kind} {@code event}.
     */
    public static McpException eventRemoved() {
        return new McpException(NOT_FOUND, "Event type removed", Map.of("kind", "event"));
    }

    /**
     * No subscription matching an {@code events/unsubscribe}.
     *
     * @return The error, with {@code data.kind} {@code subscription}.
     */
    public static McpException unknownSubscription() {
        return new McpException(
                NOT_FOUND, "Subscription not found", Map.of("kind", "subscription"));
    }

    /**
     * A principal not permitted, or whose access was revoked.
     *
     * @param reason Why, or null.
     * @return The error.
     */
    public static McpException forbidden(String reason) {
        return reason == null
                ? new McpException(FORBIDDEN, "Forbidden")
                : new McpException(FORBIDDEN, "Forbidden", Map.of("reason", reason));
    }

    /**
     * A server limit reached.
     *
     * @param limit What is limited, such as {@code subscriptions}.
     * @param max The ceiling, or null.
     * @return The error.
     */
    public static McpException resourceExhausted(String limit, Integer max) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("limit", limit);
        if (max != null) {
            data.put("max", max);
        }
        return new McpException(RESOURCE_EXHAUSTED, "Resource exhausted: " + limit, data);
    }

    /**
     * A delivery mode the event type doesn't offer.
     *
     * @param name The event name.
     * @param mode The mode.
     * @return The error, with {@code data} {@code {feature: deliveryMode, value}}.
     */
    public static McpException unsupportedMode(String name, McpEventMode mode) {
        return new McpException(
                UNSUPPORTED,
                "Event type " + name + " does not offer " + mode.wireName() + " delivery",
                Map.of("feature", "deliveryMode", "value", mode.wireName()));
    }

    /**
     * An event type whose schema changed in place, ending its subscriptions.
     *
     * @param feature {@code inputSchema} or {@code payloadSchema}.
     * @return The error, with {@code data.reason} {@code schema_changed}.
     */
    public static McpException schemaChanged(String feature) {
        return new McpException(
                UNSUPPORTED,
                "Event type " + feature + " changed",
                Map.of("feature", feature, "reason", "schema_changed"));
    }

    /**
     * A webhook endpoint that failed verification or couldn't be reached.
     *
     * @param reason One of the {@code lastError} categories, such as {@code challenge_failed}.
     * @return The error, with {@code data.reason}.
     */
    public static McpException callbackEndpoint(String reason) {
        return new McpException(
                CALLBACK_ENDPOINT_ERROR,
                "Webhook endpoint verification failed: " + reason,
                Map.of("reason", reason));
    }

    /**
     * Whether an error ends a subscription rather than reporting a transient failure.
     *
     * @param code The JSON-RPC error code.
     * @return True for {@link #FORBIDDEN}, {@link #NOT_FOUND} and {@link #UNSUPPORTED}.
     */
    public static boolean isTerminal(int code) {
        return code == FORBIDDEN || code == NOT_FOUND || code == UNSUPPORTED;
    }
}
