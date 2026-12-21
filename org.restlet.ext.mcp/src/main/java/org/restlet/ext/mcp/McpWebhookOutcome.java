/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp;

import java.util.Set;

/**
 * How one attempt to deliver a {@link McpWebhookMessage} ended. Experimental.
 *
 * @param delivered Whether the endpoint accepted it with a 2xx status.
 * @param retryable Whether another attempt may succeed: false once delivered, and for a {@code 410
 *     Gone} or {@code 413 Payload Too Large}, or a subscription that is gone.
 * @param error The failure category, one of {@link #CATEGORIES}, or null once delivered. Never the
 *     endpoint's own answer, so that it can't serve as a response oracle.
 */
public record McpWebhookOutcome(boolean delivered, boolean retryable, String error) {

    /** The failure categories of SEP-3415's {@code deliveryStatus.lastError}. */
    public static final Set<String> CATEGORIES =
            Set.of(
                    "connection_refused",
                    "timeout",
                    "tls_error",
                    "http_4xx",
                    "http_5xx",
                    "challenge_failed");

    /** A delivered message. */
    public static final McpWebhookOutcome DELIVERED = new McpWebhookOutcome(true, false, null);

    /** Creates an outcome. */
    public McpWebhookOutcome {
        if (delivered != (error == null)) {
            throw new IllegalArgumentException("A failed attempt, and only one, has a category");
        }
        if (error != null && !CATEGORIES.contains(error)) {
            throw new IllegalArgumentException("Unknown failure category: " + error);
        }
        if (delivered && retryable) {
            throw new IllegalArgumentException("A delivered message isn't retried");
        }
    }

    /**
     * A failed attempt.
     *
     * @param error The category.
     * @param retryable Whether another attempt may succeed.
     * @return The outcome.
     */
    public static McpWebhookOutcome failed(String error, boolean retryable) {
        return new McpWebhookOutcome(false, retryable, error);
    }
}
