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
import io.modelcontextprotocol.modern.server.McpAsyncNotifier;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.restlet.ext.mcp.internal.McpStreamCredit;

/**
 * One {@code events/stream}: confirms the subscription with {@code notifications/events/active},
 * then reads the source from its cursor whenever {@link McpEvents#signal} wakes it or its check
 * interval passes, writing each event, a heartbeat carrying its cursor after each quiet heartbeat
 * interval, a fresh {@code active} marked truncated on a gap, and {@code
 * notifications/events/error} on a transient failure. It ends with {@code
 * notifications/events/terminated} when its type is removed or its access lost, or gracefully when
 * its credential expires or the adapter stops.
 *
 * <p>Each notification waits for a slot of the stream's {@link McpStreamCredit}, so the source is
 * read only as fast as the client reads, and nothing is dropped.
 */
final class McpEventStream {
    private static final Logger LOGGER = Logger.getLogger(McpEventStream.class.getName());

    /** How often a stream waiting for its client checks whether it should end. */
    private static final long POLL_MILLIS = 250;

    private final McpEventsRuntime runtime;
    private final String name;
    private final Map<String, Object> arguments;
    private final String principal;
    private final Instant notBefore;
    private final McpRequestContext request;
    private final Object subscriptionId;
    private final McpAsyncNotifier notifier;
    private final McpStreamCredit credit;
    private final long heartbeatMillis;
    private final long checkMillis;
    private final McpEventPage first;
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition woken = lock.newCondition();
    private final ArrayDeque<Pending> pending = new ArrayDeque<>();
    private String cursor;
    private boolean signaled;
    private volatile boolean cancelled;
    private volatile boolean closing;
    private volatile McpException terminated;
    private volatile Thread thread;

    /** An event to write, with its position. */
    private record Pending(McpEvent event, String position) {}

    McpEventStream(
            McpEventsRuntime runtime,
            String name,
            Map<String, Object> arguments,
            String principal,
            String cursor,
            Instant notBefore,
            McpRequestContext request,
            Object subscriptionId,
            McpAsyncNotifier notifier,
            McpStreamCredit credit,
            long heartbeatMillis,
            long checkMillis,
            McpEventPage first) {
        this.runtime = runtime;
        this.name = name;
        this.arguments = arguments;
        this.principal = principal;
        this.cursor = cursor;
        this.notBefore = notBefore;
        this.request = request;
        this.subscriptionId = subscriptionId;
        this.notifier = notifier;
        this.credit = credit;
        this.heartbeatMillis = heartbeatMillis;
        this.checkMillis = checkMillis;
        this.first = first;
    }

    String name() {
        return name;
    }

    String principal() {
        return principal;
    }

    /** Wakes the stream to read its source. */
    void signal() {
        lock.lock();
        try {
            signaled = true;
            woken.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /** Ends the stream with a terminated notification. */
    void terminate(McpException error) {
        terminated = error;
        signal();
    }

    /** Ends the stream gracefully, with its result. */
    void close() {
        closing = true;
        signal();
    }

    /** Stops the stream at once, its client gone. */
    void cancel() {
        cancelled = true;
        Thread current = thread;
        if (current != null) {
            current.interrupt();
        }
    }

    /**
     * Runs the stream until it ends, from the first page read before the stream was confirmed.
     *
     * @return The final result.
     * @throws CancellationException When the client went away.
     */
    McpJsonResult run() throws InterruptedException {
        thread = Thread.currentThread();
        if (cancelled) {
            throw new CancellationException();
        }
        McpEventContext context =
                new McpEventContext(McpEventMode.PUSH, principal, notBefore, request);
        boolean truncated = false;
        boolean more = false;
        // The active cursor comes before the replayed events: resuming from it replays them.
        String start = first.cursor();
        if (cursor != null && first.cursor() != null) {
            boolean skipped = queue(first, cursor, notBefore);
            truncated = first.truncated() || skipped;
            more = first.hasMore();
            start = truncated ? McpEventsRuntime.freshCursor(first, cursor, notBefore) : cursor;
        }
        cursor = first.cursor();
        send("notifications/events/active", active(start, truncated));
        return loop(context, more);
    }

    /** Writes events and heartbeats, reads the source again, until the stream ends. */
    private McpJsonResult loop(McpEventContext context, boolean more) throws InterruptedException {
        long lastWrite = System.nanoTime();
        long nextCheck = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(checkMillis);
        boolean hasMore = more;
        for (; ; ) {
            McpJsonResult end = ending();
            if (end != null) {
                return end;
            }
            Pending next = pending.poll();
            if (next != null) {
                Map<String, Object> envelope =
                        runtime.pushEnvelope(name, next.event(), next.position());
                if (runtime.size(envelope) > runtime.eventBudget()) {
                    // Never deliverable: told and skipped, so that it doesn't block the others.
                    send(
                            "notifications/events/error",
                            error(
                                    new McpException(
                                            -32603,
                                            "Skipped event "
                                                    + next.event().eventId()
                                                    + ": too large to send")));
                } else {
                    send("notifications/events/event", envelope);
                }
                lastWrite = System.nanoTime();
                continue;
            }
            boolean due;
            lock.lock();
            try {
                due = signaled || hasMore || System.nanoTime() - nextCheck >= 0;
                signaled = false;
            } finally {
                lock.unlock();
            }
            if (due) {
                McpEventType type = runtime.type(name);
                if (type == null) {
                    send("notifications/events/terminated", error(McpEventErrors.eventRemoved()));
                    return result();
                }
                McpEventContext read =
                        new McpEventContext(McpEventMode.PUSH, principal, null, request);
                String from = cursor;
                try {
                    if (!runtime.authorized(type, arguments, read)) {
                        send(
                                "notifications/events/terminated",
                                error(McpEventErrors.forbidden("Access revoked")));
                        return result();
                    }
                    McpEventPage page =
                            runtime.check(type, arguments, from, McpEventsRuntime.PAGE, read);
                    if (page.truncated() && page.cursor() != null && from != null) {
                        send("notifications/events/active", active(page.gapCursor(), true));
                        lastWrite = System.nanoTime();
                    }
                    queue(page, from, null);
                    cursor = page.cursor();
                    hasMore = page.hasMore() && !Objects.equals(page.cursor(), from);
                } catch (McpException e) {
                    if (McpEventErrors.isTerminal(e.error().code())) {
                        send("notifications/events/terminated", error(e));
                        return result();
                    }
                    send("notifications/events/error", error(e));
                    lastWrite = System.nanoTime();
                    hasMore = false;
                } catch (RuntimeException e) {
                    // A transient failure of the source or authorizer: told, then read again.
                    LOGGER.log(
                            Level.FINE, e, () -> "MCP event source failed for a stream of " + name);
                    send(
                            "notifications/events/error",
                            error(new McpException(-32603, "The event source failed")));
                    lastWrite = System.nanoTime();
                    hasMore = false;
                }
                nextCheck = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(checkMillis);
                continue;
            }
            long now = System.nanoTime();
            long heartbeatAt = lastWrite + TimeUnit.MILLISECONDS.toNanos(heartbeatMillis);
            if (now - heartbeatAt >= 0) {
                Map<String, Object> params = new LinkedHashMap<>();
                params.put("cursor", cursor);
                send("notifications/events/heartbeat", params);
                lastWrite = System.nanoTime();
                continue;
            }
            long wait = Math.min(heartbeatAt - now, nextCheck - now);
            wait = Math.min(wait, TimeUnit.MILLISECONDS.toNanos(POLL_MILLIS));
            lock.lock();
            try {
                if (!signaled && !closing && terminated == null && wait > 0) {
                    wait = woken.awaitNanos(wait);
                }
            } finally {
                lock.unlock();
            }
        }
    }

    /**
     * Queues the events of a page with their positions: an event's own cursor, else the page's for
     * the last and the position before the page for the others. Events older than a floor are
     * skipped.
     *
     * @return Whether events were skipped for the floor.
     */
    private boolean queue(McpEventPage page, String from, Instant floor) {
        boolean skipped = false;
        List<McpEvent> events = page.events();
        for (int i = 0; i < events.size(); i++) {
            McpEvent event = events.get(i);
            if (floor != null && event.timestamp().isBefore(floor)) {
                skipped = true;
                continue;
            }
            String position =
                    event.cursor() != null
                            ? event.cursor()
                            : i == events.size() - 1 ? page.cursor() : from;
            pending.add(new Pending(event, page.cursor() == null ? null : position));
        }
        return skipped;
    }

    /** The result ending the stream now, or null to go on. */
    private McpJsonResult ending() throws InterruptedException {
        if (cancelled) {
            throw new CancellationException();
        }
        McpException error = terminated;
        if (error != null) {
            send("notifications/events/terminated", error(error));
            return result();
        }
        if (closing) {
            return result();
        }
        if (request != null) {
            Instant expiry = request.streamExpiry().orElse(null);
            if (expiry != null && !Instant.now().isBefore(expiry)) {
                return result();
            }
            BooleanSupplier check = request.streamCheck().orElse(null);
            if (check != null && !permits(check)) {
                send(
                        "notifications/events/terminated",
                        error(McpEventErrors.forbidden("Access revoked")));
                return result();
            }
        }
        return null;
    }

    private static boolean permits(BooleanSupplier check) {
        try {
            return check.getAsBoolean();
        } catch (RuntimeException e) {
            LOGGER.log(Level.WARNING, "Ending an MCP event stream whose check failed", e);
            return false;
        }
    }

    private Map<String, Object> active(String position, boolean truncated) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("cursor", position);
        params.put("truncated", position != null && truncated);
        params.put("heartbeatMs", heartbeatMillis);
        return params;
    }

    private static Map<String, Object> error(McpException e) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("error", McpEventsRuntime.errorObject(e.error()));
        return params;
    }

    /** Writes a notification once the client has room for it, tagged with the stream's id. */
    private void send(String method, Map<String, Object> params) throws InterruptedException {
        if (credit != null) {
            while (!credit.acquire(POLL_MILLIS)) {
                if (cancelled) {
                    throw new CancellationException();
                }
            }
        }
        Map<String, Object> tagged = new LinkedHashMap<>(params);
        Map<String, Object> meta = new LinkedHashMap<>();
        if (params.get("_meta") instanceof Map<?, ?> own) {
            own.forEach((key, value) -> meta.put(String.valueOf(key), value));
        }
        meta.put(McpEvents.SUBSCRIPTION_ID_META, subscriptionId);
        tagged.put("_meta", meta);
        notifier.notify(method, tagged).block();
    }

    /** The empty result closing the stream, carrying its subscription identifier. */
    private McpJsonResult result() {
        return McpJsonResult.complete(
                Map.of("_meta", Map.of(McpEvents.SUBSCRIPTION_ID_META, subscriptionId)));
    }
}
