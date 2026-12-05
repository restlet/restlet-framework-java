/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.restlet.ext.mcp.McpListenNotificationsTestCase.honoured;
import static org.restlet.ext.mcp.McpListenNotificationsTestCase.listen;
import static org.restlet.ext.mcp.McpListenNotificationsTestCase.next;

import io.modelcontextprotocol.modern.McpSchema.MetaKeys;
import io.modelcontextprotocol.modern.McpSchema.SubscriptionFilter;
import io.modelcontextprotocol.modern.server.feature.ServerChange;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.restlet.Response;
import org.restlet.data.MediaType;
import org.restlet.ext.mcp.internal.McpCoalescingFeed;
import org.restlet.ext.mcp.internal.McpStreamGate;
import org.restlet.representation.EventStreamReader;
import reactor.core.Disposable;

/**
 * The lifetime the authorization step gives a {@code subscriptions/listen} stream through {@link
 * McpRequestContext#setStreamExpiry} and {@link McpRequestContext#setStreamCheck}: the stream ends
 * gracefully, with its completion result, at the credential's expiry or once its check refuses.
 */
class McpStreamExpiryTestCase {
    private static final String JOBS = "com.example/jobs";
    private static final String TASKS = "io.modelcontextprotocol/tasks";

    private final List<McpServerAdapter> adapters = new ArrayList<>();

    @AfterEach
    void cleanup() throws Exception {
        for (McpServerAdapter adapter : adapters) {
            adapter.stop();
        }
    }

    /**
     * A listen stream delivers its notifications until its expiry, then ends with the completion
     * result of {@code subscriptions/listen}, and closes.
     */
    @Test
    void aListenStreamEndsGracefullyAtItsExpiry() throws Exception {
        McpServerAdapter adapter = adapter(Duration.ofMillis(1500), null);
        adapter.getSubscriptions().add(McpSubscription.of(JOBS));
        adapter.start();

        EventStreamReader reader = listen(adapter, Map.of(JOBS, true), null);
        assertEquals(Map.of(JOBS, true), honoured(next(reader)));
        adapter.getChanges()
                .broadcast(McpNotification.of("notifications/jobs", Map.of("id", "j-1"), JOBS));
        assertEquals("notifications/jobs", next(reader).get("method"));

        assertClosedGracefully(next(reader));
        assertEnded(reader);
    }

    /**
     * A stream of task notifications, scoped to the principal that opened it, ends at that
     * principal's credential expiry, and a later task change no longer reaches it.
     */
    @Test
    void aTaskStreamEndsAtItsCredentialsExpiry() throws Exception {
        McpServerAdapter adapter = adapter(Duration.ofMillis(1500), null);
        adapter.getSubscriptions().add(McpSubscription.scopedToPrincipal(TASKS));
        adapter.start();

        EventStreamReader reader = listen(adapter, Map.of(TASKS, true), "alice");
        assertEquals(McpSubscription.principalScope("alice"), honoured(next(reader)).get(TASKS));
        adapter.getChanges().broadcast(task("t-1", "working"));
        Map<String, Object> working = next(reader);
        assertEquals("notifications/tasks", working.get("method"));
        assertEquals("working", ((Map<?, ?>) working.get("params")).get("status"));

        Map<String, Object> closing = next(reader);
        assertClosedGracefully(closing);
        adapter.getChanges().broadcast(task("t-1", "completed"));
        assertEnded(reader);
    }

    /** Without expiry or check, a stream stays open past the time another would have ended. */
    @Test
    void withoutExpiryAStreamStaysOpen() throws Exception {
        McpServerAdapter adapter = adapter(null, null);
        adapter.getSubscriptions().add(McpSubscription.of(JOBS));
        adapter.start();

        EventStreamReader reader = listen(adapter, Map.of(JOBS, true), null);
        honoured(next(reader));
        Thread.sleep(1000);
        adapter.getChanges()
                .broadcast(McpNotification.of("notifications/jobs", Map.of("id", "j-1"), JOBS));
        assertEquals("notifications/jobs", next(reader).get("method"));
    }

    /** An expiry too far to be timed, such as {@link Instant#MAX}, leaves the stream open. */
    @Test
    void aFarExpiryLeavesTheStreamOpen() throws Exception {
        McpServerAdapter adapter = new McpServerAdapter();
        adapters.add(adapter);
        adapter.getInterceptors()
                .add(
                        (message, context, chain) -> {
                            context.setStreamExpiry(Instant.MAX);
                            return chain.proceed(message, context);
                        });
        adapter.getSubscriptions().add(McpSubscription.of(JOBS));
        adapter.start();

        EventStreamReader reader = listen(adapter, Map.of(JOBS, true), null);
        assertEquals(Map.of(JOBS, true), honoured(next(reader)));
        adapter.getChanges()
                .broadcast(McpNotification.of("notifications/jobs", Map.of("id", "j-1"), JOBS));
        assertEquals("notifications/jobs", next(reader).get("method"));
    }

    /**
     * A stream whose credential expired before it opened is acknowledged, as the protocol requires
     * of its first message, then ends at once without a notification.
     */
    @Test
    void anExpiryAlreadyPassedEndsTheStreamAfterItsAcknowledgment() throws Exception {
        McpServerAdapter adapter = adapter(Duration.ofSeconds(-1), null);
        adapter.getSubscriptions().add(McpSubscription.of(JOBS));
        adapter.start();

        EventStreamReader reader = listen(adapter, Map.of(JOBS, true), null);
        assertEquals(Map.of(JOBS, true), honoured(next(reader)));
        assertClosedGracefully(next(reader));
        assertEnded(reader);
    }

    /**
     * A stream whose check refuses, as for a revoked credential, doesn't deliver the notification
     * and ends gracefully; one whose check throws ends too.
     */
    @Test
    void aStreamCheckRefusingEndsTheStream() throws Exception {
        AtomicBoolean valid = new AtomicBoolean(true);
        McpServerAdapter adapter = adapter(null, valid::get);
        adapter.getSubscriptions().add(McpSubscription.of(JOBS));
        adapter.start();

        EventStreamReader reader = listen(adapter, Map.of(JOBS, true), null);
        honoured(next(reader));
        adapter.getChanges()
                .broadcast(McpNotification.of("notifications/jobs", Map.of("id", "j-1"), JOBS));
        assertEquals("notifications/jobs", next(reader).get("method"));
        valid.set(false);
        adapter.getChanges()
                .broadcast(McpNotification.of("notifications/jobs", Map.of("id", "j-2"), JOBS));
        assertClosedGracefully(next(reader));
        assertEnded(reader);

        McpServerAdapter failing =
                adapter(
                        null,
                        () -> {
                            throw new IllegalStateException("introspection down");
                        });
        failing.getSubscriptions().add(McpSubscription.of(JOBS));
        failing.start();
        EventStreamReader other = listen(failing, Map.of(JOBS, true), null);
        honoured(next(other));
        failing.getChanges()
                .broadcast(McpNotification.of("notifications/jobs", Map.of("id", "j-1"), JOBS));
        assertClosedGracefully(next(other));
    }

    /** A stream ended at its expiry frees its listen slot for the next stream. */
    @Test
    void anEndedStreamReleasesItsSlot() throws Exception {
        AtomicInteger opened = new AtomicInteger();
        McpServerAdapter adapter = new McpServerAdapter();
        adapters.add(adapter);
        // Only the first stream expires.
        adapter.getInterceptors()
                .add(
                        (message, context, chain) -> {
                            if (opened.getAndIncrement() == 0) {
                                context.setStreamExpiry(Instant.now().plusMillis(500));
                            }
                            return chain.proceed(message, context);
                        });
        adapter.setMaxListenStreams(1);
        adapter.getSubscriptions().add(McpSubscription.of(JOBS));
        adapter.start();

        EventStreamReader first = listen(adapter, Map.of(JOBS, true), null);
        honoured(next(first));
        assertClosedGracefully(next(first));
        assertEnded(first);

        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        Response response = McpListenNotificationsTestCase.open(adapter, Map.of(JOBS, true), null);
        while (!MediaType.TEXT_EVENT_STREAM.equals(response.getEntity().getMediaType())
                && System.nanoTime() < deadline) {
            Thread.sleep(50);
            response = McpListenNotificationsTestCase.open(adapter, Map.of(JOBS, true), null);
        }
        EventStreamReader second = McpListenNotificationsTestCase.reader(response);
        assertEquals(Map.of(JOBS, true), honoured(next(second)));
    }

    /**
     * Through its gate, a stream of the feed completes at its expiry, dropping what it has pending,
     * and is no longer fed; a stream cancelled first is not ended later.
     */
    @Test
    void theFeedCompletesAGatedStreamAtItsExpiry() throws Exception {
        McpCoalescingFeed feed = new McpCoalescingFeed();
        McpStreamGate gate = new McpStreamGate();
        gate.bound(Instant.now().plusMillis(300), null);
        List<ServerChange> received = new java.util.concurrent.CopyOnWriteArrayList<>();
        var completed = new java.util.concurrent.CompletableFuture<Void>();
        feed.changes()
                .contextWrite(context -> context.put(McpStreamGate.KEY, gate))
                .subscribe(
                        received::add,
                        completed::completeExceptionally,
                        () -> completed.complete(null));
        gate.acknowledged(SubscriptionFilter.of(Map.of(JOBS, true)));
        feed.broadcast(McpNotification.of("n/x", Map.of(), JOBS));
        assertEquals(1, received.size());

        completed.get(5, java.util.concurrent.TimeUnit.SECONDS);
        feed.broadcast(McpNotification.of("n/x", Map.of(), JOBS));
        assertEquals(1, received.size());

        McpStreamGate later = new McpStreamGate();
        later.bound(Instant.now().plusMillis(200), () -> true);
        AtomicBoolean ended = new AtomicBoolean();
        Disposable cancelled =
                feed.changes()
                        .contextWrite(context -> context.put(McpStreamGate.KEY, later))
                        .subscribe(null, null, () -> ended.set(true));
        cancelled.dispose();
        Thread.sleep(400);
        assertFalse(ended.get());
    }

    /**
     * A check throwing an error ends its own stream only: the publisher doesn't see the error, and
     * the other streams still get the change.
     */
    @Test
    void aCheckThrowingAnErrorEndsItsStreamOnly() throws Exception {
        McpCoalescingFeed feed = new McpCoalescingFeed();
        McpStreamGate failing = new McpStreamGate();
        failing.bound(
                null,
                () -> {
                    throw new AssertionError("check broken");
                });
        var completed = new java.util.concurrent.CompletableFuture<Void>();
        feed.changes()
                .contextWrite(context -> context.put(McpStreamGate.KEY, failing))
                .subscribe(null, completed::completeExceptionally, () -> completed.complete(null));
        McpStreamGate healthy = new McpStreamGate();
        healthy.bound(null, () -> true);
        List<ServerChange> received = new java.util.concurrent.CopyOnWriteArrayList<>();
        feed.changes()
                .contextWrite(context -> context.put(McpStreamGate.KEY, healthy))
                .subscribe(received::add);
        failing.acknowledged(SubscriptionFilter.of(Map.of(JOBS, true)));
        healthy.acknowledged(SubscriptionFilter.of(Map.of(JOBS, true)));

        feed.broadcast(McpNotification.of("n/x", Map.of(), JOBS));
        completed.get(5, java.util.concurrent.TimeUnit.SECONDS);
        assertEquals(1, received.size());
    }

    /** An adapter whose authorization step bounds the streams it opens. */
    private McpServerAdapter adapter(Duration expiresIn, BooleanSupplier check) {
        McpServerAdapter adapter = new McpServerAdapter();
        adapters.add(adapter);
        adapter.getInterceptors()
                .add(
                        (message, context, chain) -> {
                            assertTrue(context.streamExpiry().isEmpty());
                            assertTrue(context.streamCheck().isEmpty());
                            if (expiresIn != null) {
                                context.setStreamExpiry(Instant.now().plus(expiresIn));
                            }
                            context.setStreamCheck(check);
                            return chain.proceed(message, context);
                        });
        return adapter;
    }

    private static McpNotification task(String taskId, String status) {
        return McpNotification.of(
                        "notifications/tasks", Map.of("taskId", taskId, "status", status), TASKS)
                .scopedTo(McpSubscription.principalScope("alice"))
                .coalescedBy(taskId);
    }

    /** Asserts a message is the completion result of the listen request. */
    private static void assertClosedGracefully(Map<String, Object> message) {
        assertEquals(1, ((Number) message.get("id")).intValue(), message.toString());
        Map<?, ?> result = (Map<?, ?>) message.get("result");
        assertTrue(result != null, message.toString());
        assertEquals("complete", result.get("resultType"));
        assertEquals(
                1,
                ((Number) ((Map<?, ?>) result.get("_meta")).get(MetaKeys.SUBSCRIPTION_ID))
                        .intValue());
    }

    /** Asserts a stream has nothing more. */
    private static void assertEnded(EventStreamReader reader) {
        ExecutionException ended = assertThrows(ExecutionException.class, () -> next(reader));
        assertTrue(ended.getCause() instanceof IllegalStateException, ended.toString());
    }
}
