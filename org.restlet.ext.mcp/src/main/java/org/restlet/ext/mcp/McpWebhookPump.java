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
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Feeds one webhook subscription: reads its source from the delivery position, hands each event to
 * the delivery, and keeps the safe-to-persist cursor, the position up to which every message was
 * settled. At most {@link #MAX_IN_FLIGHT} messages are unsettled at once; past that, the source is
 * read no further until some settle, so nothing is dropped.
 */
final class McpWebhookPump {
    private static final Logger LOGGER = Logger.getLogger(McpWebhookPump.class.getName());

    /** The messages of a subscription unsettled at once before its source is read further. */
    static final int MAX_IN_FLIGHT = 100;

    /** One unsettled message, and the position once it is settled. */
    private static final class Slot {
        private final String position;
        private boolean settled;

        private Slot(String position) {
            this.position = position;
        }
    }

    private final McpEventsRuntime runtime;
    private final String id;
    private final String name;
    private final String principal;
    private final Map<String, Object> arguments;
    private final LinkedHashMap<String, Slot> inFlight = new LinkedHashMap<>();
    private String position;
    private String watermark;
    private Instant notBefore;
    private boolean quietGap;
    private volatile Instant expiresAt;
    private boolean running;
    private boolean again;
    private boolean stopped;

    /**
     * Creates the pump of a subscription.
     *
     * @param position Where delivery starts, or null.
     * @param notBefore The oldest event time to replay on the first read, or null.
     * @param quietGap Whether a gap on the first read was already told in the subscribe response.
     */
    McpWebhookPump(
            McpEventsRuntime runtime,
            McpEventSubscription subscription,
            String position,
            Instant notBefore,
            boolean quietGap) {
        this.runtime = runtime;
        this.id = subscription.id();
        this.name = subscription.name();
        this.principal = subscription.principal();
        this.arguments = subscription.arguments();
        this.position = position;
        this.watermark = position;
        this.notBefore = notBefore;
        this.quietGap = quietGap;
        this.expiresAt = subscription.expiresAt();
    }

    String id() {
        return id;
    }

    String name() {
        return name;
    }

    String principal() {
        return principal;
    }

    void setExpiresAt(Instant value) {
        expiresAt = value;
    }

    boolean isExpired(Instant now) {
        Instant end = expiresAt;
        return end != null && !now.isBefore(end);
    }

    /** The safe-to-persist cursor. */
    synchronized String watermark() {
        return watermark;
    }

    /** Stops reading the source; messages already handed to the delivery go on. */
    synchronized void stop() {
        stopped = true;
    }

    /** Reads the source now, or once the current read ends. */
    void wake() {
        synchronized (this) {
            if (stopped) {
                return;
            }
            if (running) {
                again = true;
                return;
            }
            running = true;
            again = false;
        }
        runtime.execute(this::drain);
    }

    private void drain() {
        try {
            while (readOnce()) {
                // A full page, or a wake during the read: read again.
            }
        } catch (RuntimeException e) {
            LOGGER.log(Level.WARNING, e, () -> "Unable to feed the MCP webhook subscription " + id);
            synchronized (this) {
                running = false;
            }
        }
    }

    /** One read of the source; true to read again at once. */
    private boolean readOnce() {
        String from;
        Instant floor;
        int room;
        synchronized (this) {
            room = MAX_IN_FLIGHT - inFlight.size();
            if (stopped || room <= 0) {
                running = false;
                return false;
            }
            again = false;
            from = position;
            floor = notBefore;
        }
        McpEventType type = runtime.type(name);
        if (type == null) {
            runtime.terminateSubscription(id, McpEventErrors.eventRemoved());
            return finish(false);
        }
        McpEventContext context = new McpEventContext(McpEventMode.WEBHOOK, principal, floor, null);
        McpEventPage page;
        try {
            if (!runtime.authorized(type, arguments, context)) {
                runtime.terminateSubscription(id, McpEventErrors.forbidden("Access revoked"));
                return finish(false);
            }
            page =
                    runtime.check(
                            type, arguments, from, Math.min(room, McpEventsRuntime.PAGE), context);
        } catch (McpException e) {
            if (McpEventErrors.isTerminal(e.error().code())) {
                runtime.terminateSubscription(id, e);
            } else {
                LOGGER.log(Level.FINE, e, () -> "MCP event source failed for " + id);
            }
            return finish(false);
        }
        List<McpWebhookMessage> messages = new ArrayList<>();
        boolean more;
        String safe;
        synchronized (this) {
            if (stopped) {
                running = false;
                return false;
            }
            notBefore = null;
            if (page.truncated() && page.cursor() != null && !quietGap) {
                // Before the events after the gap, with the cursor they follow.
                Map<String, Object> gap = new LinkedHashMap<>();
                gap.put("type", "gap");
                gap.put("cursor", inFlight.isEmpty() ? page.gapCursor() : watermark);
                messages.add(
                        new McpWebhookMessage(
                                id, McpEventsRuntime.messageId("gap"), "gap", gap, null));
            }
            List<McpEvent> events = page.events();
            for (int i = 0; i < events.size(); i++) {
                McpEvent event = events.get(i);
                String at =
                        event.cursor() != null
                                ? event.cursor()
                                : i == events.size() - 1 ? page.cursor() : from;
                if (floor != null && event.timestamp().isBefore(floor)) {
                    continue;
                }
                // An event's own position only once everything before it settled.
                String cursor = inFlight.isEmpty() ? at : watermark;
                Map<String, Object> envelope = runtime.webhookEnvelope(name, event, cursor);
                if (runtime.size(envelope) > runtime.eventBudget()) {
                    // Never deliverable: skipped, so that it doesn't block the others.
                    LOGGER.warning(() -> "Skipping an MCP event too large to deliver to " + id);
                    if (inFlight.isEmpty()) {
                        watermark = at;
                    }
                    continue;
                }
                String webhookId = McpEventsRuntime.messageId(null);
                inFlight.put(webhookId, new Slot(at));
                messages.add(new McpWebhookMessage(id, webhookId, null, envelope, at));
            }
            quietGap = false;
            position = page.cursor();
            if (inFlight.isEmpty()) {
                watermark = position;
            }
            // Only while the position moves, so that a source stuck on a page isn't spun on.
            more = page.hasMore() && !java.util.Objects.equals(page.cursor(), from);
            safe = watermark;
        }
        // Only what is settled: a restart delivers again what was in flight.
        runtime.persistCursor(id, safe);
        for (McpWebhookMessage message : messages) {
            runtime.schedule(message);
        }
        return finish(more);
    }

    /** Ends a read: true to read again, as the page or a wake asks. */
    private synchronized boolean finish(boolean more) {
        if (!stopped && (more || again) && inFlight.size() < MAX_IN_FLIGHT) {
            again = false;
            return true;
        }
        running = false;
        return false;
    }

    /**
     * Records a settled message, delivered or given up, moving the safe cursor past every settled
     * message that no unsettled one precedes.
     *
     * @param webhookId The message.
     */
    void settled(String webhookId) {
        boolean resume;
        String before;
        String safe;
        synchronized (this) {
            before = watermark;
            Slot slot = inFlight.get(webhookId);
            if (slot == null) {
                return;
            }
            boolean full = inFlight.size() >= MAX_IN_FLIGHT;
            slot.settled = true;
            for (Iterator<Slot> it = inFlight.values().iterator(); it.hasNext(); ) {
                Slot head = it.next();
                if (!head.settled) {
                    break;
                }
                watermark = head.position;
                it.remove();
            }
            if (inFlight.isEmpty()) {
                watermark = position;
            }
            resume = full && inFlight.size() < MAX_IN_FLIGHT;
            safe = watermark;
        }
        if (!java.util.Objects.equals(before, safe)) {
            runtime.persistCursor(id, safe);
        }
        if (resume) {
            wake();
        }
    }
}
