/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp;

import java.time.Instant;
import java.util.Map;

/**
 * A webhook subscription as {@code events/subscribe} answered it. Experimental.
 *
 * @param id The subscription identifier, sent in the {@code X-MCP-Subscription-Id} header of its
 *     deliveries.
 * @param refreshBefore When to subscribe again to keep it, or null if it doesn't expire.
 * @param cursor Where deliveries start.
 * @param truncated Whether events were skipped before the cursor asked for.
 * @param deliveryStatus The delivery status of a subscription refreshed, or null.
 */
public record McpWebhookRegistration(
        String id,
        Instant refreshBefore,
        String cursor,
        boolean truncated,
        Map<String, Object> deliveryStatus) {}
