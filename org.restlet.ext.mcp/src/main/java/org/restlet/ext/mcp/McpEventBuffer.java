/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import reactor.core.publisher.Mono;

/**
 * The default {@link McpEventSource}: an in-memory ring buffer of the events {@link McpEvents#emit}
 * publishes, per event type, bounded by age and count, for event types whose upstream has no
 * history of its own. Each subscription gets the events its type's {@link McpEventType#filter()}
 * lets through, shaped by it.
 *
 * <p>A cursor is a position in the buffer of this process, {@code e<epoch>.<sequence>}. A cursor
 * older than the buffer holds, or from another process, such as one before a restart, is answered
 * from the oldest event held, marked truncated. Events are therefore delivered at most once across
 * restarts, as SEP-3415 says of emit-only event types. Experimental.
 */
public final class McpEventBuffer implements McpEventSource {
    private static final SecureRandom RANDOM = new SecureRandom();

    private static final Pattern CURSOR = Pattern.compile("e([0-9a-f]{8})\\.(0|[1-9][0-9]{0,18})");

    private final Duration maxAge;
    private final int maxEvents;
    private final Clock clock;
    private final String epoch;
    private final Map<String, Ring> rings = new ConcurrentHashMap<>();

    /** Creates a buffer keeping ten minutes of events, at most 10,000 per event type. */
    public McpEventBuffer() {
        this(Duration.ofMinutes(10), 10_000);
    }

    /**
     * Creates a buffer.
     *
     * @param maxAge How long an event is kept, positive.
     * @param maxEvents How many events are kept per event type, positive.
     */
    public McpEventBuffer(Duration maxAge, int maxEvents) {
        this(maxAge, maxEvents, Clock.systemUTC());
    }

    McpEventBuffer(Duration maxAge, int maxEvents, Clock clock) {
        if (maxAge.isZero() || maxAge.isNegative() || maxEvents <= 0) {
            throw new IllegalArgumentException("maxAge and maxEvents must be positive");
        }
        this.maxAge = maxAge;
        this.maxEvents = maxEvents;
        this.clock = clock;
        byte[] random = new byte[4];
        RANDOM.nextBytes(random);
        this.epoch = HexFormat.of().formatHex(random);
    }

    /**
     * Appends an event of a type. {@link McpEvents#emit} appends and then wakes the readers.
     *
     * @param name The event name.
     * @param event The event; given a random identifier when its own is null, and the current time
     *     when its timestamp is null.
     * @return The event as stored, with its position as cursor.
     */
    public McpEvent append(String name, McpEvent event) {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(event, "event");
        return rings.computeIfAbsent(name, _ -> new Ring()).append(event);
    }

    /**
     * Appends an event made of its payload only, with a random identifier and the current time.
     *
     * @param name The event name.
     * @param data The payload.
     * @return The event as stored.
     */
    public McpEvent append(String name, Map<String, ?> data) {
        return append(name, McpEvent.of(UUID.randomUUID().toString(), clock.instant(), data));
    }

    /**
     * Forgets the events of a type, so that every cursor on it reads as a gap; for an event type
     * removed or changed in place.
     *
     * @param name The event name.
     */
    public void clear(String name) {
        Ring ring = rings.get(name);
        if (ring != null) {
            ring.clear();
        }
    }

    @Override
    public Mono<McpEventPage> check(
            McpEventType type,
            Map<String, Object> arguments,
            String cursor,
            int limit,
            McpEventContext context) {
        return Mono.fromSupplier(
                () ->
                        rings.computeIfAbsent(type.name(), _ -> new Ring())
                                .read(type, arguments, cursor, limit, context));
    }

    private String cursor(long sequence) {
        return "e" + epoch + "." + sequence;
    }

    /** An event and when it was appended. */
    private record Entry(long sequence, Instant at, McpEvent event) {}

    /** The events of one type, from sequence {@code evicted + 1} to {@code last}. */
    private final class Ring {
        private final ArrayDeque<Entry> entries = new ArrayDeque<>();
        private long last;
        private long evicted;

        synchronized McpEvent append(McpEvent event) {
            Instant now = clock.instant();
            McpEvent stored =
                    new McpEvent(
                            event.eventId(),
                            event.timestamp(),
                            event.data(),
                            event.meta(),
                            cursor(++last));
            entries.addLast(new Entry(last, now, stored));
            evict(now);
            return stored;
        }

        synchronized void clear() {
            entries.clear();
            evicted = last;
        }

        private void evict(Instant now) {
            Instant oldest = now.minus(maxAge);
            while (!entries.isEmpty()
                    && (entries.size() > maxEvents || entries.peekFirst().at().isBefore(oldest))) {
                evicted = entries.removeFirst().sequence();
            }
        }

        synchronized McpEventPage read(
                McpEventType type,
                Map<String, Object> arguments,
                String cursor,
                int limit,
                McpEventContext context) {
            evict(clock.instant());
            if (cursor == null) {
                return McpEventPage.at(cursor(last));
            }
            long position = position(cursor);
            boolean truncated = false;
            if (position < evicted || position > last) {
                // Older than held, or not one of this process: from the oldest held.
                position = evicted;
                truncated = true;
            }
            List<McpEvent> events = new ArrayList<>();
            // The position the page's events follow, past the events skipped before the first.
            long start = position;
            for (Entry entry : entries) {
                if (entry.sequence() <= position) {
                    continue;
                }
                if (events.size() >= limit) {
                    break;
                }
                position = entry.sequence();
                if (context.notBefore() != null
                        && entry.event().timestamp().isBefore(context.notBefore())) {
                    truncated = true;
                    if (events.isEmpty()) {
                        start = position;
                    }
                    continue;
                }
                McpEvent event = entry.event();
                if (type.filter() != null) {
                    event = type.filter().apply(event, arguments, context);
                    if (event == null) {
                        continue;
                    }
                    event = event.withCursor(cursor(entry.sequence()));
                }
                events.add(event);
            }
            McpEventPage page = McpEventPage.of(events, cursor(position));
            if (truncated) {
                page = page.asTruncatedFrom(cursor(start));
            }
            return position < last ? page.withMore() : page;
        }

        /** The sequence of a cursor of this process, or -1. */
        private long position(String cursor) {
            Matcher matcher = CURSOR.matcher(cursor);
            if (!matcher.matches() || !matcher.group(1).equals(epoch)) {
                return -1;
            }
            try {
                return Long.parseLong(matcher.group(2));
            } catch (NumberFormatException _) {
                return -1;
            }
        }
    }
}
