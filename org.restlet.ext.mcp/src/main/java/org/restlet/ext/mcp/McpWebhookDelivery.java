/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp;

/**
 * Schedules the delivery attempts of webhook messages, for {@link McpEvents#setDelivery}. The
 * adapter decides what to deliver, builds each message, signs and sends each attempt, and
 * classifies its answer; the delivery decides when each attempt runs and when to give up, so that a
 * durable host can keep pending messages and retry them from any replica.
 *
 * <p>For each message, the delivery runs {@link McpEvents#attempt} until an attempt delivers it or
 * isn't {@link McpWebhookOutcome#retryable() retryable}, or until it gives up, retries being
 * bounded (SEP-3415 suggests 3 to 5 attempts within 10 to 15 minutes); then it reports the last
 * outcome through {@link McpEvents#settle}, which advances the subscription's safe cursor. Each
 * subscription's messages are independent, so that a slow endpoint holds back no other. The default
 * delivery retries in memory, after 1, 2, 30 and 300 seconds. Experimental.
 */
@FunctionalInterface
public interface McpWebhookDelivery {

    /**
     * Schedules the attempts of a message. Must not block.
     *
     * @param message The message.
     */
    void schedule(McpWebhookMessage message);
}
