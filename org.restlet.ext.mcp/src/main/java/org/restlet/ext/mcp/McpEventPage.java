/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * What an {@link McpEventSource} found after a cursor: the events of one subscription, in the order
 * the source produced them, and the position after them. Experimental.
 *
 * @param events The events, at most the limit asked for.
 * @param cursor The position after these events, opaque to the client, or null for an event type
 *     without replay, whose clients always start from now.
 * @param truncated Whether the page starts later than the cursor asked for, so that events were
 *     skipped: the cursor fell out of the source's retention, or was never one of its own. Ignored
 *     when {@code cursor} is null.
 * @param hasMore Whether more events follow the page already, so that the client should ask again
 *     at once.
 * @param nextPollMs How long a polling client should wait before its next poll, or null for the
 *     adapter's default.
 */
public record McpEventPage(
        List<McpEvent> events, String cursor, boolean truncated, boolean hasMore, Long nextPollMs) {

    /** Creates a page. */
    public McpEventPage {
        events = List.copyOf(Objects.requireNonNull(events, "events"));
        if (nextPollMs != null && nextPollMs < 0) {
            throw new IllegalArgumentException("nextPollMs must not be negative");
        }
    }

    /**
     * A page of events, complete for now.
     *
     * @param events The events.
     * @param cursor The position after them, or null without replay.
     * @return The page.
     */
    public static McpEventPage of(List<McpEvent> events, String cursor) {
        return new McpEventPage(events, cursor, false, false, null);
    }

    /**
     * An empty page at a position, such as the current one for a client starting from now.
     *
     * @param cursor The position, or null without replay.
     * @return The page.
     */
    public static McpEventPage at(String cursor) {
        return of(List.of(), cursor);
    }

    /**
     * This page, marked as starting later than the cursor asked for.
     *
     * @return A copy of this page.
     */
    public McpEventPage asTruncated() {
        return new McpEventPage(events, cursor, true, hasMore, nextPollMs);
    }

    /**
     * This page, marked as followed by more events.
     *
     * @return A copy of this page.
     */
    public McpEventPage withMore() {
        return new McpEventPage(events, cursor, truncated, true, nextPollMs);
    }

    /**
     * This page, recommending a polling interval.
     *
     * @param value The interval.
     * @return A copy of this page.
     */
    public McpEventPage withNextPoll(Duration value) {
        return new McpEventPage(events, cursor, truncated, hasMore, value.toMillis());
    }
}
