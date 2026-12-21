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
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * One occurrence of an event of the MCP Events extension, as an {@link McpEventSource} returns it.
 * The adapter writes it as the SEP-3415 envelope {@code {eventId, name, timestamp, data, cursor}},
 * the name being its event type's. Experimental.
 *
 * @param eventId The stable identifier of the upstream event, for deduplication within a
 *     subscription, such as the upstream's own event or delivery identifier.
 * @param timestamp When the event occurred.
 * @param data The payload, conforming to the event type's {@code payloadSchema}.
 * @param meta The {@code _meta} of the occurrence, or null.
 * @param cursor The position just after this event, opaque to the client, or null when the source
 *     only knows the position after a whole page. With it, the adapter can hand a client part of a
 *     page, and give each pushed event its own cursor; without it, events before a page's last
 *     carry the position the page started from.
 */
public record McpEvent(
        String eventId,
        Instant timestamp,
        Map<String, Object> data,
        Map<String, Object> meta,
        String cursor) {

    /**
     * Creates an occurrence.
     *
     * @throws IllegalArgumentException If the identifier is blank.
     */
    public McpEvent {
        Objects.requireNonNull(eventId, "eventId");
        Objects.requireNonNull(timestamp, "timestamp");
        Objects.requireNonNull(data, "data");
        if (eventId.isEmpty()) {
            throw new IllegalArgumentException("An MCP event identifier must not be empty");
        }
        data = Collections.unmodifiableMap(new LinkedHashMap<>(data));
        meta = meta == null ? null : Collections.unmodifiableMap(new LinkedHashMap<>(meta));
    }

    /**
     * Creates an occurrence without {@code _meta} or cursor of its own.
     *
     * @param eventId The identifier.
     * @param timestamp When it occurred.
     * @param data The payload.
     * @return The occurrence.
     */
    public static McpEvent of(String eventId, Instant timestamp, Map<String, ?> data) {
        return new McpEvent(eventId, timestamp, new LinkedHashMap<>(data), null, null);
    }

    /**
     * This occurrence at another position.
     *
     * @param value The position just after it, or null.
     * @return A copy of this occurrence.
     */
    public McpEvent withCursor(String value) {
        return new McpEvent(eventId, timestamp, data, meta, value);
    }

    /**
     * This occurrence with another payload, as a per-subscription transform makes it.
     *
     * @param value The payload.
     * @return A copy of this occurrence.
     */
    public McpEvent withData(Map<String, ?> value) {
        return new McpEvent(eventId, timestamp, new LinkedHashMap<>(value), meta, cursor);
    }
}
