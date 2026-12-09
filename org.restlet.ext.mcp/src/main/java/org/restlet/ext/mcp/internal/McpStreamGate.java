/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp.internal;

import io.modelcontextprotocol.modern.McpSchema.SubscriptionFilter;
import io.modelcontextprotocol.modern.server.feature.ServerChange;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.restlet.ext.mcp.McpListenStream;
import reactor.core.Exceptions;

/**
 * What a {@code subscriptions/listen} stream's transport tells the {@link McpCoalescingFeed}, which
 * the SDK can't: the subscriptions the stream was acknowledged with, and how many of its changes
 * are still on their way to the client, and until when it may go on. The SDK queues a stream's
 * notifications without bound and keeps asking for more, so a stream's backlog is only seen where
 * its events are written; the exchange puts the gate in the Reactor context of the stream it reads.
 * Internal to the MCP extension.
 */
public final class McpStreamGate {
    private static final Logger LOGGER = Logger.getLogger(McpStreamGate.class.getName());

    /** The Reactor context key of a stream's gate. */
    public static final Object KEY = McpStreamGate.class;

    /** The changes a stream may have on their way to the client before the feed holds the next. */
    public static final int MAX_IN_FLIGHT = 16;

    private final AtomicInteger inFlight = new AtomicInteger();
    private volatile SubscriptionFilter honoured;
    private volatile Runnable wake = () -> {};
    private volatile Instant expiry;
    private volatile BooleanSupplier check;
    private volatile McpListenStream stream;

    /**
     * Bounds the stream's lifetime, before the stream subscribes to the feed: the feed ends it at
     * the expiry, or before a change the check refuses.
     *
     * @param expiry The instant the stream ends at, or null.
     * @param check Whether the stream may deliver one more change, or null.
     */
    public void bound(Instant expiry, BooleanSupplier check) {
        this.expiry = expiry;
        this.check = check;
    }

    /** The instant the stream ends at, or null. */
    Instant expiry() {
        return expiry;
    }

    /**
     * Whether the stream may deliver one more change: before its expiry, and as its check says. A
     * check that throws, short of a JVM-fatal error, ends the stream, so that it neither wedges the
     * stream's drain nor reaches the publisher.
     */
    boolean permits() {
        Instant end = expiry;
        if (end != null && !Instant.now().isBefore(end)) {
            return false;
        }
        BooleanSupplier current = check;
        if (current == null) {
            return true;
        }
        try {
            return current.getAsBoolean();
        } catch (Throwable e) {
            Exceptions.throwIfJvmFatal(e);
            LOGGER.log(Level.WARNING, "Ending an MCP listen stream whose check failed", e);
            return false;
        }
    }

    /**
     * Records the subscriptions the stream was acknowledged with, before the acknowledgment is
     * queued for writing.
     *
     * @param filter The honoured subscriptions.
     */
    public void acknowledged(SubscriptionFilter filter) {
        // The acknowledgment's own write is counted like a change's.
        inFlight.incrementAndGet();
        honoured = filter;
        wake.run();
    }

    /** Records that one of the stream's events was written to the client. */
    public void written() {
        if (inFlight.decrementAndGet() < MAX_IN_FLIGHT) {
            wake.run();
        }
    }

    /**
     * Whether a change may reach the stream at all: once acknowledged, only those its honoured
     * subscriptions let through, as the SDK filters them.
     *
     * @param change The change.
     * @return False if the stream was acknowledged and its subscriptions refuse the change.
     */
    boolean admits(ServerChange change) {
        SubscriptionFilter filter = honoured;
        return filter == null || change.isHonouredBy(filter);
    }

    /** Whether the stream was acknowledged. */
    boolean isAcknowledged() {
        return honoured != null;
    }

    /** Takes a slot for one more change in flight, if the stream was acknowledged and has room. */
    boolean tryAcquire() {
        // Only the stream's single drainer acquires, so the check and the increment don't race.
        if (honoured == null || inFlight.get() >= MAX_IN_FLIGHT) {
            return false;
        }
        inFlight.incrementAndGet();
        return true;
    }

    /**
     * The stream's handle for the application, once the stream subscribed to the feed.
     *
     * @return The handle, or null if the stream never subscribed.
     */
    public McpListenStream stream() {
        return stream;
    }

    /** Records the stream's handle, as it subscribes to the feed. */
    void attach(McpListenStream value) {
        stream = value;
    }

    /** Sets what to run when the stream may take more changes. */
    void onReady(Runnable action) {
        wake = action;
    }
}
