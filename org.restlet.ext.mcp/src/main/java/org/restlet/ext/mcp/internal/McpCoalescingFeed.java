/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp.internal;

import io.modelcontextprotocol.modern.server.feature.McpChangeBroadcaster;
import io.modelcontextprotocol.modern.server.feature.McpChangePublisher;
import io.modelcontextprotocol.modern.server.feature.ServerChange;
import java.time.Duration;
import java.time.Instant;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.restlet.ext.mcp.McpNotification;
import reactor.core.Disposable;
import reactor.core.Disposables;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;
import reactor.core.scheduler.Schedulers;

/**
 * The changes of an adapter, kept for each listening stream until it can take them, so that the
 * publisher is never held by a slow stream. A stream read through an exchange takes a change when
 * fewer than {@link McpStreamGate#MAX_IN_FLIGHT} of its changes are on their way to the client, and
 * only keeps the changes its acknowledged subscriptions let through; otherwise it takes what its
 * subscriber asks for. A pending change is replaced in place by a later one of the same coalescing
 * identity: an {@link McpNotification} with the same method, field, scope and {@link
 * McpNotification#key() key}, or another change equal to it, such as a list change. Past {@link
 * #MAX_PENDING}, the oldest pending change is dropped, logged as a warning once per stream. A gated
 * stream completes, dropping what it has pending, at its gate's expiry or before a change its gate
 * no longer permits, so that the SDK ends it with its completion result. Internal to the MCP
 * extension.
 */
public final class McpCoalescingFeed implements McpChangePublisher, McpChangeBroadcaster {
    private static final Logger LOGGER = Logger.getLogger(McpCoalescingFeed.class.getName());

    /** The pending changes a stream may hold. */
    public static final int MAX_PENDING = 1024;

    /** The longest delay a stream's expiry is timed for, as many nanoseconds as a long holds. */
    private static final Duration MAX_TIMED = Duration.ofNanos(Long.MAX_VALUE);

    private final Set<Stream> streams = ConcurrentHashMap.newKeySet();

    private final UnaryOperator<ServerChange> prepare;

    /** Creates a feed broadcasting any change as it is. */
    public McpCoalescingFeed() {
        this(UnaryOperator.identity());
    }

    /**
     * Creates a feed preparing each change before broadcasting it.
     *
     * @param prepare Returns the change to broadcast, or throws if it must not be.
     */
    public McpCoalescingFeed(UnaryOperator<ServerChange> prepare) {
        this.prepare = Objects.requireNonNull(prepare, "prepare");
    }

    @Override
    public void broadcast(ServerChange change) {
        ServerChange prepared = prepare.apply(Objects.requireNonNull(change, "change"));
        for (Stream stream : streams) {
            stream.offer(prepared);
        }
    }

    @Override
    public Flux<ServerChange> changes() {
        return Flux.create(
                sink -> {
                    McpStreamGate gate = sink.contextView().getOrDefault(McpStreamGate.KEY, null);
                    Stream stream = new Stream(sink, gate);
                    streams.add(stream);
                    sink.onRequest(ignored -> stream.drain());
                    Disposable.Swap timer = Disposables.swap();
                    // A sink takes one dispose action only.
                    sink.onDispose(
                            () -> {
                                streams.remove(stream);
                                timer.dispose();
                            });
                    if (gate != null) {
                        gate.onReady(stream::drain);
                        // Disposed at once should the stream have ended meanwhile.
                        timer.update(expiry(stream, gate.expiry()));
                        stream.drain();
                    }
                },
                FluxSink.OverflowStrategy.ERROR);
    }

    /**
     * Ends a stream at its expiry, at once if it already passed.
     *
     * @return The timer, or an empty disposable without expiry, once ended, or for an expiry too
     *     far to be timed, such as {@link Instant#MAX}, which only the gate's check sees.
     */
    private static Disposable expiry(Stream stream, Instant expiry) {
        if (expiry == null) {
            return Disposables.single();
        }
        Duration delay = Duration.between(Instant.now(), expiry);
        if (delay.isNegative() || delay.isZero()) {
            stream.end();
            return Disposables.single();
        }
        if (delay.compareTo(MAX_TIMED) > 0) {
            return Disposables.single();
        }
        return Schedulers.parallel().schedule(stream::end, delay.toNanos(), TimeUnit.NANOSECONDS);
    }

    /** The identity under which a change replaces a pending one. */
    private static Object coalescing(ServerChange change) {
        if (change instanceof McpNotification notification) {
            return notification.key() == null
                    ? new Object()
                    : new Key(
                            notification.method(),
                            notification.field(),
                            notification.scope(),
                            notification.key());
        }
        // The SDK's changes are records: an equal one says the same.
        return change;
    }

    /** One listening stream's pending changes. */
    private static final class Stream {
        private final FluxSink<ServerChange> sink;
        private final McpStreamGate gate;
        private final Map<Object, ServerChange> pending = new LinkedHashMap<>();
        private final AtomicInteger draining = new AtomicInteger();

        /** Whether a drop was logged as a warning yet; the next ones are logged finely. */
        private boolean warned;

        /** Whether the stream ended: it takes no more changes. */
        private volatile boolean ended;

        private Stream(FluxSink<ServerChange> sink, McpStreamGate gate) {
            this.sink = sink;
            this.gate = gate;
        }

        private void offer(ServerChange change) {
            if (ended || (gate != null && !gate.admits(change))) {
                return;
            }
            Object key = coalescing(change);
            synchronized (pending) {
                // A replaced change keeps its place: the stream still sees changes in order.
                if (pending.replace(key, change) == null) {
                    if (pending.size() >= MAX_PENDING) {
                        Iterator<ServerChange> oldest = pending.values().iterator();
                        LOGGER.log(
                                warned ? Level.FINE : Level.WARNING,
                                "Dropping the oldest MCP change for a stream too slow: {0}",
                                oldest.next().method());
                        warned = true;
                        oldest.remove();
                    }
                    pending.put(key, change);
                }
            }
            drain();
        }

        /** Whether the stream can take one more change now. */
        private boolean ready() {
            return !ended
                    && sink.requestedFromDownstream() > 0
                    && !sink.isCancelled()
                    && (gate == null || gate.isAcknowledged());
        }

        /** Emits what the stream can take, one drainer at a time. */
        private void drain() {
            if (draining.getAndIncrement() != 0) {
                return;
            }
            int missed = 1;
            do {
                while (ready()) {
                    ServerChange next;
                    synchronized (pending) {
                        next = take();
                    }
                    if (next == null) {
                        break;
                    }
                    if (gate != null && !gate.permits()) {
                        end();
                        break;
                    }
                    sink.next(next);
                }
                missed = draining.addAndGet(-missed);
            } while (missed != 0);
        }

        /** Completes the stream, dropping its pending changes. */
        private void end() {
            ended = true;
            synchronized (pending) {
                pending.clear();
            }
            sink.complete();
        }

        /**
         * Takes the next pending change the stream admits, dropping those queued before its
         * acknowledgment that it refuses, or null if none or no room.
         */
        private ServerChange take() {
            for (Iterator<ServerChange> changes = pending.values().iterator();
                    changes.hasNext(); ) {
                ServerChange next = changes.next();
                if (gate != null && !gate.admits(next)) {
                    changes.remove();
                } else if (gate == null || gate.tryAcquire()) {
                    changes.remove();
                    return next;
                } else {
                    return null;
                }
            }
            return null;
        }
    }

    /** A coalescing key, apart from the unkeyed notifications' own identities. */
    private record Key(String method, String field, Object scope, Object value) {}
}
