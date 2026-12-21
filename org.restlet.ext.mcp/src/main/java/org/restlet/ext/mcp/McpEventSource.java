/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp;

import java.util.Map;
import reactor.core.publisher.Mono;

/**
 * The events of the application, for {@link McpEvents#setSource}: the <em>check</em> function of
 * SEP-3415, telling what happened since a cursor. Every delivery mode is served from it: {@code
 * events/poll} calls it with the client's cursor, an {@code events/stream} calls it again whenever
 * {@link McpEvents#signal} wakes it, and a webhook subscription calls it to find what to deliver
 * next. The default source is an {@link McpEventBuffer} fed by {@link McpEvents#emit}.
 *
 * <p>Cursors are the source's own, opaque to clients: a durable source, such as one over an event
 * log or an upstream change feed, returns positions that survive a restart, so that a client
 * resuming with an old cursor loses nothing. A cursor the source can't serve from, too old or not
 * one of its own, is answered with a truncated page from the oldest position it can serve. The
 * source applies the subscription's arguments, filtering and shaping the events of that
 * subscription; an event filtered out still advances the position. Experimental.
 */
@FunctionalInterface
public interface McpEventSource {

    /**
     * Reads the events of one subscription after a cursor.
     *
     * @param type The event type.
     * @param arguments The subscription arguments, valid against the type's {@code inputSchema}.
     * @param cursor The position to read after, or null to start from now: the page then holds no
     *     events and the current position, which the adapter drops events from anyway.
     * @param limit The most events to return, positive.
     * @param context Who reads, how, and from which time on.
     * @return The page. An {@link io.modelcontextprotocol.modern.McpException}, such as one of
     *     {@link McpEventErrors}, is answered to the client: a forbidden, not-found or unsupported
     *     error ends a stream or a webhook subscription; any other error only reports a transient
     *     failure there.
     */
    Mono<McpEventPage> check(
            McpEventType type,
            Map<String, Object> arguments,
            String cursor,
            int limit,
            McpEventContext context);
}
