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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.restlet.ext.mcp.McpListenNotificationsTestCase.honoured;
import static org.restlet.ext.mcp.McpListenNotificationsTestCase.listen;
import static org.restlet.ext.mcp.McpListenNotificationsTestCase.next;

import io.modelcontextprotocol.modern.McpSchema.MetaKeys;
import io.modelcontextprotocol.modern.McpSchema.SubscriptionFilter;
import io.modelcontextprotocol.modern.server.feature.ServerChange;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.restlet.ext.mcp.internal.McpCoalescingFeed;
import org.restlet.ext.mcp.internal.McpStreamGate;
import org.restlet.representation.EventStreamReader;
import reactor.core.Disposable;
import reactor.core.publisher.BaseSubscriber;

/**
 * The handle an application gets on each {@code subscriptions/listen} stream through {@link
 * McpSubscription.Listener}, and the notifications {@link McpNotification#forElement for an
 * element} of a list-valued field, as a stream of the Tasks extension uses them over HTTP.
 */
class McpListenStreamTestCase {
    private static final String TASKS = "taskIds";
    private static final String JOBS = "com.example/jobs";

    private final List<McpServerAdapter> adapters = new ArrayList<>();

    @AfterEach
    void cleanup() throws Exception {
        for (McpServerAdapter adapter : adapters) {
            adapter.stop();
        }
    }

    /**
     * A notification sent through a stream's handle reaches that stream after its acknowledgment,
     * and never another stream acknowledged with the same tasks.
     */
    @Test
    void aSentNotificationReachesItsStreamOnly() throws Exception {
        AtomicInteger streams = new AtomicInteger();
        // Recorded in the listener, whose failures are only logged, and asserted here.
        List<Boolean> taken = new CopyOnWriteArrayList<>();
        McpServerAdapter adapter = adapter();
        adapter.getSubscriptions()
                .add(
                        tasks(
                                (context, honoured, stream) -> {
                                    int n = streams.incrementAndGet();
                                    for (Object taskId : (List<?>) honoured) {
                                        taken.add(stream.send(state(taskId, "working", n)));
                                    }
                                }));
        adapter.getSubscriptions().add(McpSubscription.of(JOBS));
        adapter.start();

        EventStreamReader first = listen(adapter, Map.of(TASKS, List.of("t-1"), JOBS, true), null);
        assertEquals(List.of("t-1"), honoured(next(first)).get(TASKS));
        assertEquals(1, stream(next(first)));
        EventStreamReader second = listen(adapter, Map.of(TASKS, List.of("t-1"), JOBS, true), null);
        assertEquals(List.of("t-1"), honoured(next(second)).get(TASKS));
        assertEquals(2, stream(next(second)));
        assertEquals(List.of(true, true), taken);

        // Nothing else reached either stream before this.
        adapter.getChanges().broadcast(McpNotification.of("notifications/jobs", Map.of(), JOBS));
        assertEquals("notifications/jobs", next(first).get("method"));
        assertEquals("notifications/jobs", next(second).get("method"));
    }

    /**
     * A notification for an element reaches the streams whose honoured list contains it, and no
     * other.
     */
    @Test
    void aNotificationForAnElementReachesTheStreamsThatAgreedToIt() throws Exception {
        McpServerAdapter adapter = adapter();
        adapter.getSubscriptions().add(tasks(null));
        adapter.getSubscriptions().add(McpSubscription.of(JOBS));
        adapter.start();

        EventStreamReader both =
                listen(adapter, Map.of(TASKS, List.of("t-1", "t-2"), JOBS, true), null);
        EventStreamReader second = listen(adapter, Map.of(TASKS, List.of("t-2"), JOBS, true), null);
        EventStreamReader other = listen(adapter, Map.of(TASKS, List.of("t-3"), JOBS, true), null);
        honoured(next(both));
        honoured(next(second));
        honoured(next(other));

        adapter.getChanges().broadcast(state("t-2", "working", 0));
        adapter.getChanges().broadcast(state("t-1", "completed", 0));
        adapter.getChanges().broadcast(McpNotification.of("notifications/jobs", Map.of(), JOBS));

        assertEquals("t-2", taskId(next(both)));
        assertEquals("t-1", taskId(next(both)));
        assertEquals("notifications/jobs", next(both).get("method"));
        assertEquals("t-2", taskId(next(second)));
        assertEquals("notifications/jobs", next(second).get("method"));
        assertEquals("notifications/jobs", next(other).get("method"));
    }

    /**
     * Completing a stream writes what it already took, then its completion result, and the stream
     * ends; it takes nothing more meanwhile.
     */
    @Test
    void aCompletedStreamWritesWhatItTookThenItsResult() throws Exception {
        AtomicReference<McpListenStream> handle = new AtomicReference<>();
        CountDownLatch ended = new CountDownLatch(1);
        AtomicInteger ends = new AtomicInteger();
        // Recorded in the listener, whose failures are only logged, and asserted here.
        List<Boolean> observed = new CopyOnWriteArrayList<>();
        McpServerAdapter adapter = adapter();
        adapter.getSubscriptions()
                .add(
                        tasks(
                                (context, honoured, stream) -> {
                                    handle.set(stream);
                                    stream.onEnd(
                                            () -> {
                                                ends.incrementAndGet();
                                                ended.countDown();
                                            });
                                    for (int i = 0; i < McpStreamGate.MAX_IN_FLIGHT * 2; i++) {
                                        stream.send(
                                                McpNotification.of(
                                                                "notifications/jobs",
                                                                Map.of("n", i),
                                                                TASKS)
                                                        .forElement("t-1"));
                                    }
                                    observed.add(stream.isOpen());
                                    stream.complete();
                                    observed.add(stream.isOpen());
                                    observed.add(stream.send(state("t-1", "completed", 0)));
                                }));
        adapter.start();

        EventStreamReader reader = listen(adapter, Map.of(TASKS, List.of("t-1")), null);
        honoured(next(reader));
        adapter.getChanges().broadcast(state("t-1", "completed", 0));
        for (int i = 0; i < McpStreamGate.MAX_IN_FLIGHT * 2; i++) {
            assertEquals(i, ((Number) params(next(reader)).get("n")).intValue());
        }
        assertClosedGracefully(next(reader));
        assertEnded(reader);
        assertEquals(List.of(true, false, false), observed, "open, then completing, refusing");
        assertTrue(ended.await(5, TimeUnit.SECONDS));
        assertEquals(1, ends.get());
        handle.get().complete();
        assertFalse(handle.get().send(state("t-1", "completed", 0)));
        AtomicBoolean late = new AtomicBoolean();
        handle.get().onEnd(() -> late.set(true));
        assertTrue(late.get(), "An action registered once ended runs at once");
        assertEquals(1, ends.get());
    }

    /** The end callback runs once when the stream's expiry or check ends it. */
    @Test
    void theEndCallbackRunsAtTheExpiryAndOnACheckRefusing() throws Exception {
        AtomicBoolean valid = new AtomicBoolean(true);
        AtomicInteger ends = new AtomicInteger();
        CountDownLatch ended = new CountDownLatch(2);
        McpServerAdapter adapter = adapter();
        adapter.getInterceptors()
                .add(
                        (message, context, chain) -> {
                            if (message
                                            instanceof
                                            io.modelcontextprotocol.modern.JsonRpc.JSONRPCRequest
                                                    rpc
                                    && rpc.id() instanceof Number) {
                                context.setStreamCheck(valid::get);
                            }
                            return chain.proceed(message, context);
                        });
        adapter.getSubscriptions()
                .add(
                        tasks(
                                (context, honoured, stream) ->
                                        stream.onEnd(
                                                () -> {
                                                    ends.incrementAndGet();
                                                    ended.countDown();
                                                })));
        adapter.start();

        EventStreamReader checked = listen(adapter, Map.of(TASKS, List.of("t-1")), null);
        honoured(next(checked));
        valid.set(false);
        adapter.getChanges().broadcast(state("t-1", "working", 0));
        assertClosedGracefully(next(checked));
        assertEnded(checked);

        McpServerAdapter expiring = adapter();
        expiring.getInterceptors()
                .add(
                        (message, context, chain) -> {
                            context.setStreamExpiry(Instant.now().plusMillis(300));
                            return chain.proceed(message, context);
                        });
        expiring.getSubscriptions()
                .add(
                        tasks(
                                (context, honoured, stream) ->
                                        stream.onEnd(
                                                () -> {
                                                    ends.incrementAndGet();
                                                    ended.countDown();
                                                })));
        expiring.start();
        EventStreamReader expired = listen(expiring, Map.of(TASKS, List.of("t-1")), null);
        honoured(next(expired));
        assertClosedGracefully(next(expired));
        assertTrue(ended.await(5, TimeUnit.SECONDS));
        Thread.sleep(100);
        assertEquals(2, ends.get());
    }

    /** The end callback runs once when the client goes away, and when the adapter stops. */
    @Test
    void theEndCallbackRunsOnADisconnectAndAtStop() throws Exception {
        List<McpListenStream> handles = new CopyOnWriteArrayList<>();
        AtomicInteger ends = new AtomicInteger();
        CountDownLatch disconnected = new CountDownLatch(1);
        CountDownLatch stopped = new CountDownLatch(2);
        McpServerAdapter adapter = adapter();
        adapter.getSubscriptions()
                .add(
                        tasks(
                                (context, honoured, stream) -> {
                                    handles.add(stream);
                                    stream.onEnd(
                                            () -> {
                                                ends.incrementAndGet();
                                                disconnected.countDown();
                                                stopped.countDown();
                                            });
                                }));
        adapter.start();

        var response =
                McpListenNotificationsTestCase.open(adapter, Map.of(TASKS, List.of("t-1")), null);
        var input = new java.io.PipedInputStream(1 << 16);
        var output = new java.io.PipedOutputStream(input);
        Thread writer =
                Thread.ofVirtual()
                        .start(
                                () -> {
                                    try (output) {
                                        response.getEntity().write(output);
                                    } catch (java.io.IOException _) {
                                        // The reader went away.
                                    }
                                });
        EventStreamReader gone = new EventStreamReader(input);
        honoured(next(gone));
        assertTrue(handles.getFirst().isOpen());
        // The client goes away: the next write fails.
        input.close();
        adapter.getChanges().broadcast(state("t-1", "working", 0));
        assertTrue(disconnected.await(10, TimeUnit.SECONDS));
        writer.join(10_000);
        assertFalse(handles.getFirst().isOpen());

        EventStreamReader open = listen(adapter, Map.of(TASKS, List.of("t-1")), null);
        honoured(next(open));
        adapter.stop();
        assertTrue(stopped.await(10, TimeUnit.SECONDS));
        assertEquals(2, ends.get());
        assertEquals(2, handles.size());
    }

    /**
     * A sent notification is checked as a broadcast one, and against the stream's own
     * subscriptions; a listener that throws is logged, and the stream goes on.
     */
    @Test
    void aSentNotificationIsCheckedAndAFailingListenerIsLogged() throws Exception {
        List<Class<?>> refused = new CopyOnWriteArrayList<>();
        McpServerAdapter adapter = adapter();
        adapter.getSubscriptions()
                .add(
                        tasks(
                                (context, honoured, stream) -> {
                                    for (McpNotification wrong :
                                            List.of(
                                                    state("t-2", "working", 0),
                                                    McpNotification.of("n/x", Map.of(), "other"),
                                                    McpNotification.of("n/x", Map.of(), JOBS))) {
                                        try {
                                            stream.send(wrong);
                                        } catch (IllegalArgumentException e) {
                                            refused.add(e.getClass());
                                        }
                                    }
                                    throw new IllegalStateException("listener broken");
                                }));
        adapter.getSubscriptions().add(McpSubscription.of(JOBS));
        adapter.start();

        EventStreamReader reader = listen(adapter, Map.of(TASKS, List.of("t-1")), null);
        honoured(next(reader));
        assertEquals(3, refused.size());
        adapter.getChanges().broadcast(state("t-1", "working", 0));
        assertEquals("t-1", taskId(next(reader)));
    }

    /** A notification for an element matches a list containing it only, and can't be scoped. */
    @Test
    void aNotificationForAnElementMatchesAListContainingIt() {
        McpNotification any = McpNotification.of("n/x", Map.of(), TASKS);
        McpNotification forT1 = any.forElement("t-1");
        assertEquals("t-1", forT1.element());
        assertTrue(forT1.isHonouredBy(SubscriptionFilter.of(Map.of(TASKS, List.of("t-0", "t-1")))));
        assertFalse(forT1.isHonouredBy(SubscriptionFilter.of(Map.of(TASKS, List.of("t-2")))));
        assertFalse(forT1.isHonouredBy(SubscriptionFilter.of(Map.of(TASKS, "t-1"))));
        assertFalse(forT1.isHonouredBy(SubscriptionFilter.of(Map.of(TASKS, false))));
        assertFalse(forT1.isHonouredBy(SubscriptionFilter.EMPTY));
        assertTrue(any.isHonouredBy(SubscriptionFilter.of(Map.of(TASKS, List.of("t-2")))));
        assertEquals("t-1", forT1.coalescedBy("t-1").element());
        assertThrows(NullPointerException.class, () -> any.forElement(null));
        assertThrows(IllegalArgumentException.class, () -> forT1.scopedTo("s1"));
        assertThrows(IllegalArgumentException.class, () -> any.scopedTo("s1").forElement("t-1"));
        assertEquals(
                any,
                new McpNotification(any.method(), any.params(), any.field(), null, null, null));
        assertThrows(
                NullPointerException.class, () -> McpSubscription.of(TASKS).withListener(null));
        assertSame(null, McpSubscription.of(TASKS).listener());
    }

    /**
     * A slow stream coalesces the notifications for an element by key, sent or broadcast, apart
     * from another element's; completing it ends it once it took them.
     */
    @Test
    void aSlowStreamCoalescesByKeyThenCompletes() {
        McpCoalescingFeed feed = new McpCoalescingFeed();
        McpStreamGate gate = new McpStreamGate();
        List<ServerChange> received = new ArrayList<>();
        AtomicBoolean completed = new AtomicBoolean();
        BaseSubscriber<ServerChange> slow =
                new BaseSubscriber<>() {
                    @Override
                    protected void hookOnSubscribe(org.reactivestreams.Subscription subscription) {
                        // Asks for nothing yet.
                    }

                    @Override
                    protected void hookOnNext(ServerChange value) {
                        received.add(value);
                    }

                    @Override
                    protected void hookOnComplete() {
                        completed.set(true);
                    }
                };
        feed.changes()
                .contextWrite(context -> context.put(McpStreamGate.KEY, gate))
                .subscribe(slow);
        gate.acknowledged(SubscriptionFilter.of(Map.of(TASKS, List.of("t-1", "t-2"))));
        McpListenStream stream = gate.stream();
        assertNotNull(stream);

        assertTrue(stream.send(state("t-1", "working", 0)));
        feed.broadcast(state("t-2", "working", 0));
        feed.broadcast(state("t-1", "input_required", 0));
        feed.broadcast(state("t-3", "working", 0));
        assertTrue(stream.send(state("t-1", "completed", 0)));
        stream.complete();
        assertFalse(completed.get(), "Not before it took what it had pending");
        feed.broadcast(state("t-2", "completed", 0));

        slow.request(Long.MAX_VALUE);
        assertEquals(2, received.size(), received.toString());
        assertEquals("completed", ((McpNotification) received.get(0)).params().get("status"));
        assertEquals("t-2", ((McpNotification) received.get(1)).params().get("taskId"));
        assertEquals("working", ((McpNotification) received.get(1)).params().get("status"));
        assertTrue(completed.get());
    }

    /**
     * A notification sent while another thread completes the stream is either refused or delivered
     * before the stream completes, never taken then left behind.
     */
    @Test
    void aSendRacingACompletionIsRefusedOrDelivered() throws Exception {
        for (int i = 0; i < 500; i++) {
            McpCoalescingFeed feed = new McpCoalescingFeed();
            McpStreamGate gate = new McpStreamGate();
            List<ServerChange> received = new CopyOnWriteArrayList<>();
            CountDownLatch completed = new CountDownLatch(1);
            feed.changes()
                    .contextWrite(context -> context.put(McpStreamGate.KEY, gate))
                    .subscribe(received::add, null, completed::countDown);
            gate.acknowledged(SubscriptionFilter.of(Map.of(TASKS, List.of("t-1"))));
            McpListenStream stream = gate.stream();
            CountDownLatch start = new CountDownLatch(1);
            var sent =
                    java.util.concurrent.CompletableFuture.supplyAsync(
                            () -> {
                                await(start);
                                return stream.send(state("t-1", "completed", 0));
                            });
            var completing =
                    java.util.concurrent.CompletableFuture.runAsync(
                            () -> {
                                await(start);
                                stream.complete();
                            });
            start.countDown();
            boolean taken = sent.get(5, TimeUnit.SECONDS);
            completing.get(5, TimeUnit.SECONDS);
            assertTrue(completed.await(5, TimeUnit.SECONDS));
            assertEquals(taken ? 1 : 0, received.size(), "taken: " + taken);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** A stream cancelled before its expiry ends once, and its handle says so. */
    @Test
    void aCancelledStreamEndsOnce() {
        McpCoalescingFeed feed = new McpCoalescingFeed();
        McpStreamGate gate = new McpStreamGate();
        Disposable subscription =
                feed.changes()
                        .contextWrite(context -> context.put(McpStreamGate.KEY, gate))
                        .subscribe();
        McpListenStream stream = gate.stream();
        AtomicInteger ends = new AtomicInteger();
        stream.onEnd(ends::incrementAndGet);
        stream.onEnd(
                () -> {
                    throw new IllegalStateException("broken end action");
                });
        stream.onEnd(ends::incrementAndGet);
        subscription.dispose();
        assertEquals(2, ends.get());
        assertFalse(stream.isOpen());
        assertFalse(stream.send(McpNotification.of("n/x", Map.of(), JOBS)));
        stream.complete();
        assertEquals(2, ends.get());
    }

    private McpServerAdapter adapter() {
        McpServerAdapter adapter = new McpServerAdapter();
        adapters.add(adapter);
        return adapter;
    }

    /** The task field, honoured with the tasks asked for, given to a listener if any. */
    private static McpSubscription tasks(McpSubscription.Listener listener) {
        McpSubscription subscription = new McpSubscription(TASKS, (context, asked) -> asked, false);
        return listener == null ? subscription : subscription.withListener(listener);
    }

    /** A task's state, for the streams that agreed to the task, sent by stream {@code n}. */
    private static McpNotification state(Object taskId, String status, int n) {
        return McpNotification.of(
                        "notifications/tasks",
                        Map.of("taskId", taskId, "status", status, "stream", n),
                        TASKS)
                .forElement(taskId)
                .coalescedBy(taskId);
    }

    private static Map<?, ?> params(Map<String, Object> message) {
        return (Map<?, ?>) message.get("params");
    }

    private static Object taskId(Map<String, Object> message) {
        assertEquals("notifications/tasks", message.get("method"), message.toString());
        return params(message).get("taskId");
    }

    private static int stream(Map<String, Object> message) {
        assertEquals("notifications/tasks", message.get("method"), message.toString());
        return ((Number) params(message).get("stream")).intValue();
    }

    /** Asserts a message is the completion result of the listen request. */
    private static void assertClosedGracefully(Map<String, Object> message) {
        assertEquals(1, ((Number) message.get("id")).intValue(), message.toString());
        Map<?, ?> result = (Map<?, ?>) message.get("result");
        assertNotNull(result, message.toString());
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
