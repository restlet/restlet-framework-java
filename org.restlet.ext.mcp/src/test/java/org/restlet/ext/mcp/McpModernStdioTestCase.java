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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.McpSchema.CallToolOutcome;
import io.modelcontextprotocol.modern.McpSchema.CallToolResult;
import io.modelcontextprotocol.modern.McpSchema.MetaKeys;
import io.modelcontextprotocol.modern.McpSchema.TextContent;
import io.modelcontextprotocol.modern.McpSchema.Tool;
import io.modelcontextprotocol.modern.server.McpAsyncResponse;
import io.modelcontextprotocol.modern.server.feature.McpAsyncTool;
import io.modelcontextprotocol.modern.server.feature.ServerChange;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.Pipe;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Context;
import org.restlet.Server;
import org.restlet.data.Protocol;
import org.restlet.engine.Engine;
import org.restlet.ext.mcp.internal.McpStreamGate;
import reactor.core.publisher.Mono;

/**
 * MCP {@code 2026-07-28} over stdio, one JSON-RPC message per line: the revision is read from each
 * message's {@code _meta}, streamed messages come as separate lines, listen streams stay open, and
 * a cancelled request ends without a response.
 */
class McpModernStdioTestCase {
    private static final McpJsonMapper MAPPER = McpJsonDefaults.getMapper();

    /** The adapter's listen limit, above the default, which stdio must not lower. */
    private static final int LISTENS = McpProtocol.DEFAULT_MAX_LISTEN_STREAMS + 2;

    private final CountDownLatch cancelled = new CountDownLatch(1);
    private final StdioServerHelper prototype = new StdioServerHelper(null);
    private McpServerAdapter adapter;
    private Server server;
    private OutputStream toServer;
    private Pipe requestPipe;

    /** Counted down once the server's output ended: the connector closed. */
    private final CountDownLatch outputClosed = new CountDownLatch(1);

    /** The {@code gated} tool has started, and ends when the gate completes. */
    private final CountDownLatch gateStarted = new CountDownLatch(1);

    private final CompletableFuture<String> gate = new CompletableFuture<>();
    private final java.util.concurrent.BlockingQueue<String> lines =
            new java.util.concurrent.LinkedBlockingQueue<>();

    /** The task streams that ended, once each, by the first task they agreed to. */
    private final java.util.concurrent.BlockingQueue<Object> taskStreamsEnded =
            new java.util.concurrent.LinkedBlockingQueue<>();

    @BeforeEach
    void start() throws Exception {
        Pipe requests = Pipe.open();
        requestPipe = requests;
        Pipe responses = Pipe.open();
        org.restlet.util.StreamTransport stream =
                new org.restlet.util.StreamTransport(
                        Channels.newInputStream(requests.source()),
                        Channels.newOutputStream(responses.sink()),
                        () -> {
                            try {
                                requests.source().close();
                                responses.sink().close();
                            } catch (IOException e) {
                                throw new java.io.UncheckedIOException(e);
                            }
                        });
        toServer = Channels.newOutputStream(requests.sink());
        BufferedReader fromServer =
                new BufferedReader(
                        new InputStreamReader(
                                Channels.newInputStream(responses.source()),
                                StandardCharsets.UTF_8));
        Thread.ofVirtual()
                .start(
                        () -> {
                            try {
                                for (String line = fromServer.readLine();
                                        line != null;
                                        line = fromServer.readLine()) {
                                    lines.add(line);
                                }
                            } catch (IOException _) {
                                // The server output ended.
                            } finally {
                                outputClosed.countDown();
                            }
                        });
        adapter = new McpServerAdapter();
        McpServerAdapterTestCase.addEcho(adapter);
        adapter.getTools()
                .add(
                        McpAsyncTool.of(
                                Tool.builder("progress", Map.of("type", "object")).build(),
                                (ctx, request) ->
                                        Mono.just(
                                                McpAsyncResponse.<CallToolOutcome>streaming(
                                                        notifier ->
                                                                notifier.progress(1, 2.0, "half")
                                                                        .then(
                                                                                Mono.just(
                                                                                        text(
                                                                                                "done")))))));
        adapter.getTools()
                .add(
                        McpAsyncTool.of(
                                Tool.builder("endless", Map.of("type", "object")).build(),
                                (ctx, request) ->
                                        Mono.just(
                                                McpAsyncResponse.<CallToolOutcome>streaming(
                                                        notifier ->
                                                                notifier.progress(
                                                                                1, null, "started")
                                                                        .then(
                                                                                Mono
                                                                                        .<CallToolOutcome>
                                                                                                never()
                                                                                        .doOnCancel(
                                                                                                cancelled
                                                                                                        ::countDown))))));
        adapter.getTools()
                .add(
                        McpAsyncTool.of(
                                Tool.builder("gated", Map.of("type", "object")).build(),
                                (ctx, request) ->
                                        Mono.defer(
                                                () -> {
                                                    gateStarted.countDown();
                                                    return Mono.fromFuture(gate)
                                                            .map(
                                                                    ignored ->
                                                                            McpAsyncResponse
                                                                                    .<CallToolOutcome>
                                                                                            result(
                                                                                                    text(
                                                                                                            "released")));
                                                })));
        adapter.getMethods()
                .add(
                        McpMethod.of(
                                        "com.example/lookup",
                                        (ctx, params) ->
                                                Mono.just(
                                                        McpAsyncResponse.result(
                                                                McpJsonResult.complete(
                                                                        Map.of(
                                                                                "found",
                                                                                params.get(
                                                                                        "key"))))))
                                .withNameParam("key"));
        adapter.getTools()
                .add(
                        McpAsyncTool.of(
                                Tool.builder("upload", Map.of("type", "object")).build(),
                                (ctx, request) ->
                                        Mono.just(
                                                McpAsyncResponse.<CallToolOutcome>result(
                                                        request.requestState() == null
                                                                ? McpRequestStateCodecTestCase
                                                                        .UploadRequired.of("app.u1")
                                                                : text(
                                                                        "uploaded:"
                                                                                + request
                                                                                        .requestState())))));
        adapter.setApplicationRequestStates(McpRequestStateCodecTestCase::uploadState);
        adapter.getSubscriptions().add(McpSubscription.of("com.example/jobs"));
        // A task stream sends the state of each task it agreed to, then completes once it agreed
        // to "done".
        adapter.getSubscriptions()
                .add(
                        new McpSubscription("taskIds", (context, asked) -> asked, false)
                                .withListener(
                                        (context, honoured, taskStream) -> {
                                            List<?> taskIds = (List<?>) honoured;
                                            taskStream.onEnd(
                                                    () -> taskStreamsEnded.add(taskIds.getFirst()));
                                            for (Object taskId : taskIds) {
                                                taskStream.send(
                                                        McpNotification.of(
                                                                        "notifications/tasks",
                                                                        Map.of(
                                                                                "taskId",
                                                                                taskId,
                                                                                "status",
                                                                                "completed"),
                                                                        "taskIds")
                                                                .forElement(taskId));
                                            }
                                            if (taskIds.contains("done")) {
                                                taskStream.complete();
                                            }
                                        }));
        // The listen request of id 12 opens a stream whose credential expires shortly.
        adapter.getInterceptors()
                .add(
                        (message, context, chain) -> {
                            if (message
                                            instanceof
                                            io.modelcontextprotocol.modern.JsonRpc.JSONRPCRequest
                                                    rpc
                                    && rpc.id() instanceof Number id
                                    && id.intValue() == 12) {
                                context.setStreamExpiry(java.time.Instant.now().plusMillis(500));
                            }
                            return chain.proceed(message, context);
                        });
        adapter.setMaxListenStreams(LISTENS);
        adapter.getEvents().put(McpEventType.of("order.created", "New orders"));
        adapter.start();
        Engine.getInstance().getRegisteredServers().add(prototype);
        Context context = new Context();
        context.getAttributes().put(McpProtocol.STREAM_TRANSPORT_ATTRIBUTE, stream);
        server =
                new Server(
                        context,
                        List.of(Protocol.STDIO),
                        null,
                        -1,
                        adapter,
                        StdioServerHelper.class.getCanonicalName());
        server.start();
    }

    @AfterEach
    void stop() throws Exception {
        try {
            if (server != null) {
                server.stop();
            }
        } finally {
            Engine.getInstance().getRegisteredServers().remove(prototype);
            adapter.stop();
        }
    }

    /** Discovery and calls are answered on one line each, without HTTP headers. */
    @Test
    void discoveryAndCallsAreAnswered() throws Exception {
        send(request(1, "server/discover", Map.of(), meta()));
        Map<String, Object> discover = result(read());
        assertEquals(List.of(McpProtocol.MODERN_VERSION), discover.get("supportedVersions"));

        send(
                request(
                        2,
                        "tools/call",
                        Map.of("name", "echo", "arguments", Map.of("text", "line")),
                        meta()));
        Map<String, Object> reply = read();
        assertEquals(2, ((Number) reply.get("id")).intValue());
        assertEquals("echo:line", firstText(result(reply)));
    }

    /**
     * A state the application sealed itself reaches the handler unchanged on the retry, and one
     * neither the predicate nor the codec accepts is refused.
     */
    @Test
    void anApplicationStateReachesTheHandler() throws Exception {
        send(request(4, "tools/call", Map.of("name", "upload", "arguments", Map.of()), meta()));
        Map<String, Object> asked = result(read());
        assertEquals("upload_required", asked.get("resultType"), asked.toString());
        assertEquals("app.u1", asked.get("requestState"));

        send(
                request(
                        5,
                        "tools/call",
                        Map.of("name", "upload", "arguments", Map.of(), "requestState", "app.u1"),
                        meta()));
        assertEquals("uploaded:app.u1", firstText(result(read())));

        send(
                request(
                        6,
                        "tools/call",
                        Map.of("name", "upload", "arguments", Map.of(), "requestState", "other"),
                        meta()));
        Map<String, Object> refused = read();
        assertEquals(-32602, ((Number) ((Map<?, ?>) refused.get("error")).get("code")).intValue());
    }

    /** An extension method is answered on stdio, where no Mcp-Name header is expected. */
    @Test
    void anExtensionMethodIsAnswered() throws Exception {
        send(request(3, "com.example/lookup", Map.of("key", "k1"), meta()));
        Map<String, Object> reply = read();
        assertEquals(3, ((Number) reply.get("id")).intValue());
        Map<String, Object> result = result(reply);
        assertEquals("k1", result.get("found"));
        assertEquals("complete", result.get("resultType"));
    }

    /** A streamed call writes its progress, then its result, as separate lines. */
    @Test
    void streamedMessagesComeAsSeparateLines() throws Exception {
        Map<String, Object> meta = meta();
        meta.put(MetaKeys.PROGRESS_TOKEN, "p1");
        send(request(3, "tools/call", Map.of("name", "progress", "arguments", Map.of()), meta));

        Map<String, Object> progress = read();
        assertEquals("notifications/progress", progress.get("method"));
        Map<String, Object> reply = read();
        assertEquals(3, ((Number) reply.get("id")).intValue());
        assertEquals("done", firstText(result(reply)));
    }

    /** A cancelled request ends its handler and gets no response; the cancel needs no _meta. */
    @Test
    void aCancelledRequestEndsWithoutAResponse() throws Exception {
        Map<String, Object> meta = meta();
        meta.put(MetaKeys.PROGRESS_TOKEN, "p2");
        send(request(4, "tools/call", Map.of("name", "endless", "arguments", Map.of()), meta));
        assertEquals("notifications/progress", read().get("method"));

        Map<String, Object> cancel = new LinkedHashMap<>();
        cancel.put("jsonrpc", "2.0");
        cancel.put("method", "notifications/cancelled");
        cancel.put("params", Map.of("requestId", 4));
        send(cancel);
        assertTrue(cancelled.await(10, TimeUnit.SECONDS), "the handler was not cancelled");

        send(
                request(
                        5,
                        "tools/call",
                        Map.of("name", "echo", "arguments", Map.of("text", "after")),
                        meta()));
        Map<String, Object> next = read();
        assertEquals(5, ((Number) next.get("id")).intValue(), next.toString());
    }

    /**
     * The end of the input is a client with nothing more to send: a request already sent is still
     * answered, and the connector closes after it.
     */
    @Test
    void aRequestInFlightAtTheEndOfInputIsAnswered() throws Exception {
        send(request(8, "tools/call", Map.of("name", "gated", "arguments", Map.of()), meta()));
        assertTrue(gateStarted.await(10, TimeUnit.SECONDS), "the tool did not start");

        toServer.close();

        assertNull(lines.poll(300, TimeUnit.MILLISECONDS), "answered before the tool ended");
        assertEquals(1, outputClosed.getCount(), "closed with a request in flight");
        gate.complete("go");
        Map<String, Object> answer = read();
        assertEquals(8, ((Number) answer.get("id")).intValue(), answer.toString());
        assertEquals("released", firstText(result(answer)));
        assertTrue(outputClosed.await(10, TimeUnit.SECONDS), "the connector did not close");
    }

    /** A listen stream never ends by itself: the end of the input cancels it, and closes. */
    @Test
    void aListenStreamIsCancelledAtTheEndOfInput() throws Exception {
        send(
                request(
                        9,
                        McpSchema.METHOD_SUBSCRIPTIONS_LISTEN,
                        Map.of("notifications", Map.of("toolsListChanged", true)),
                        meta()));
        assertEquals(
                McpSchema.METHOD_NOTIFICATION_SUBSCRIPTIONS_ACKNOWLEDGED, read().get("method"));

        toServer.close();

        assertTrue(outputClosed.await(10, TimeUnit.SECONDS), "the connector did not close");
        assertNull(lines.poll(), "a frame followed the acknowledgement");
    }

    /** A listen with an id another request has is cancelled too: no cancellation names it. */
    @Test
    void aListenWithADuplicateIdIsCancelledAtTheEndOfInput() throws Exception {
        for (int i = 0; i < 2; i++) {
            send(
                    request(
                            11,
                            McpSchema.METHOD_SUBSCRIPTIONS_LISTEN,
                            Map.of("notifications", Map.of("toolsListChanged", true)),
                            meta()));
            assertEquals(
                    McpSchema.METHOD_NOTIFICATION_SUBSCRIPTIONS_ACKNOWLEDGED, read().get("method"));
        }

        toServer.close();

        // not after the request timeout and its grace, which would be 35 seconds
        assertTrue(outputClosed.await(10, TimeUnit.SECONDS), "the connector did not close");
    }

    /** The same for a 2025-11-25 request, which the connector serves with its own slots. */
    @Test
    void aLegacyRequestInFlightAtTheEndOfInputIsAnswered() throws Exception {
        Map<String, Object> legacy = new LinkedHashMap<>();
        legacy.put(MetaKeys.PROTOCOL_VERSION, McpProtocol.VERSION);
        send(request(12, "tools/call", Map.of("name", "gated", "arguments", Map.of()), legacy));
        assertTrue(gateStarted.await(10, TimeUnit.SECONDS), "the tool did not start");

        toServer.close();

        assertNull(lines.poll(300, TimeUnit.MILLISECONDS), "answered before the tool ended");
        assertEquals(1, outputClosed.getCount(), "closed with a request in flight");
        gate.complete("go");
        Map<String, Object> answer = read();
        assertEquals(12, ((Number) answer.get("id")).intValue(), answer.toString());
        assertEquals("released", firstText(result(answer)));
        assertTrue(outputClosed.await(10, TimeUnit.SECONDS), "the connector did not close");
    }

    /** A clean end of the input is not a warning. */
    @Test
    void aCleanEndOfInputIsNotLoggedAsAWarning() throws Exception {
        List<java.util.logging.LogRecord> warnings = new CopyOnWriteArrayList<>();
        java.util.logging.Logger root = java.util.logging.Logger.getLogger("");
        java.util.logging.Handler handler = warningsOfTheConnector(warnings);
        root.addHandler(handler);
        try {
            toServer.close();
            assertTrue(outputClosed.await(10, TimeUnit.SECONDS), "the connector did not close");
            assertEquals(List.of(), warnings, "a clean end of the input was a warning");
        } finally {
            root.removeHandler(handler);
        }
    }

    /**
     * The control of the test above: the same handler does capture the warning of an error on the
     * input, so an empty capture is not a handler that sees nothing.
     */
    @Test
    void anErrorOnTheInputIsLoggedAsAWarning() throws Exception {
        List<java.util.logging.LogRecord> warnings = new CopyOnWriteArrayList<>();
        java.util.logging.Logger root = java.util.logging.Logger.getLogger("");
        java.util.logging.Handler handler = warningsOfTheConnector(warnings);
        root.addHandler(handler);
        try {
            requestPipe.source().close();
            assertTrue(outputClosed.await(10, TimeUnit.SECONDS), "the connector did not close");
            assertEquals(1, warnings.size(), warnings.toString());
        } finally {
            root.removeHandler(handler);
        }
    }

    /** A handler that keeps the warnings and worse of the STDIO connector. */
    private static java.util.logging.Handler warningsOfTheConnector(
            List<java.util.logging.LogRecord> warnings) {
        return new java.util.logging.Handler() {
            @Override
            public void publish(java.util.logging.LogRecord record) {
                if (record.getLevel().intValue() >= java.util.logging.Level.WARNING.intValue()
                        && String.valueOf(record.getMessage()).contains("MCP STDIO")) {
                    warnings.add(record);
                }
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };
    }

    /** An error on the input is a fault: what is in flight is aborted, and gets no answer. */
    @Test
    void anInputErrorAbortsWhatIsInFlight() throws Exception {
        send(request(10, "tools/call", Map.of("name", "gated", "arguments", Map.of()), meta()));
        assertTrue(gateStarted.await(10, TimeUnit.SECONDS), "the tool did not start");

        requestPipe.source().close();

        assertTrue(outputClosed.await(10, TimeUnit.SECONDS), "the connector did not close");
        gate.complete("go");
        assertNull(lines.poll(300, TimeUnit.MILLISECONDS), "answered after the abort");
    }

    /** A listen stream stays open over stdio, carrying changes between other responses. */
    @Test
    void aListenStreamCarriesChanges() throws Exception {
        send(
                request(
                        6,
                        McpSchema.METHOD_SUBSCRIPTIONS_LISTEN,
                        Map.of("notifications", Map.of("toolsListChanged", true)),
                        meta()));
        assertEquals(
                McpSchema.METHOD_NOTIFICATION_SUBSCRIPTIONS_ACKNOWLEDGED, read().get("method"));

        send(
                request(
                        7,
                        "tools/call",
                        Map.of("name", "echo", "arguments", Map.of("text", "beside")),
                        meta()));
        assertEquals("echo:beside", firstText(result(read())));
        adapter.getChanges().broadcast(new ServerChange.ToolsListChanged());
        assertEquals(McpSchema.METHOD_NOTIFICATION_TOOLS_LIST_CHANGED, read().get("method"));
    }

    /**
     * Application notifications reach a listen stream on stdio, beyond the changes a stream may
     * have in flight: each written frame frees its slot.
     */
    @Test
    void aListenStreamCarriesApplicationNotifications() throws Exception {
        send(
                request(
                        10,
                        McpSchema.METHOD_SUBSCRIPTIONS_LISTEN,
                        Map.of("notifications", Map.of("com.example/jobs", true)),
                        meta()));
        Map<String, Object> ack = read();
        assertEquals(McpSchema.METHOD_NOTIFICATION_SUBSCRIPTIONS_ACKNOWLEDGED, ack.get("method"));

        int count = McpStreamGate.MAX_IN_FLIGHT * 3;
        for (int i = 0; i < count; i++) {
            adapter.getChanges()
                    .broadcast(
                            McpNotification.of(
                                    "notifications/jobs",
                                    Map.of("id", "j-" + i),
                                    "com.example/jobs"));
        }
        for (int i = 0; i < count; i++) {
            Map<String, Object> notification = read();
            assertEquals("notifications/jobs", notification.get("method"));
            assertEquals("j-" + i, ((Map<?, ?>) notification.get("params")).get("id"));
        }
    }

    /** A listen stream ends over stdio at its expiry, with its completion result. */
    @Test
    void aListenStreamEndsAtItsExpiry() throws Exception {
        send(
                request(
                        12,
                        McpSchema.METHOD_SUBSCRIPTIONS_LISTEN,
                        Map.of("notifications", Map.of("com.example/jobs", true)),
                        meta()));
        assertEquals(
                McpSchema.METHOD_NOTIFICATION_SUBSCRIPTIONS_ACKNOWLEDGED, read().get("method"));
        Map<String, Object> closing = read();
        assertEquals(12, ((Number) closing.get("id")).intValue(), closing.toString());
        assertEquals("complete", result(closing).get("resultType"));
    }

    /**
     * A listen stream the server ends is followed by a {@code notifications/cancelled} naming the
     * listen request, after its closing result, as MCP 2026-07-28 requires; a stream the client
     * cancels is not told its own cancellation.
     */
    @Test
    void aListenStreamTheServerEndsIsFollowedByACancellation() throws Exception {
        send(
                request(
                        12,
                        McpSchema.METHOD_SUBSCRIPTIONS_LISTEN,
                        Map.of("notifications", Map.of("com.example/jobs", true)),
                        meta()));
        assertEquals(
                McpSchema.METHOD_NOTIFICATION_SUBSCRIPTIONS_ACKNOWLEDGED, read().get("method"));
        Map<String, Object> closing = read();
        assertEquals(12, ((Number) closing.get("id")).intValue(), closing.toString());
        assertEquals("complete", result(closing).get("resultType"));

        Map<String, Object> cancellation = read();
        assertEquals(
                "notifications/cancelled", cancellation.get("method"), cancellation.toString());
        assertTrue(!cancellation.containsKey("id"), "a notification has no id");
        Map<?, ?> params = (Map<?, ?>) cancellation.get("params");
        assertEquals(12, ((Number) params.get("requestId")).intValue(), cancellation.toString());
        assertTrue(params.get("reason") instanceof String, cancellation.toString());
    }

    /**
     * A task stream sends its own notifications after its acknowledgment, then, completed by the
     * application, ends with its completion result, followed by the {@code notifications/cancelled}
     * of a stream the server ends; its end callback runs once.
     */
    @Test
    void aCompletedTaskStreamEndsWithItsResultThenACancellation() throws Exception {
        send(
                request(
                        13,
                        McpSchema.METHOD_SUBSCRIPTIONS_LISTEN,
                        Map.of("notifications", Map.of("taskIds", List.of("t-1", "done"))),
                        meta()));
        Map<String, Object> ack = read();
        assertEquals(McpSchema.METHOD_NOTIFICATION_SUBSCRIPTIONS_ACKNOWLEDGED, ack.get("method"));
        for (String taskId : List.of("t-1", "done")) {
            Map<String, Object> state = read();
            assertEquals("notifications/tasks", state.get("method"), state.toString());
            assertEquals(taskId, ((Map<?, ?>) state.get("params")).get("taskId"));
        }
        Map<String, Object> closing = read();
        assertEquals(13, ((Number) closing.get("id")).intValue(), closing.toString());
        assertEquals("complete", result(closing).get("resultType"));
        Map<?, ?> meta = (Map<?, ?>) result(closing).get("_meta");
        assertEquals(13, ((Number) meta.get(MetaKeys.SUBSCRIPTION_ID)).intValue());
        Map<String, Object> cancellation = read();
        assertEquals("notifications/cancelled", cancellation.get("method"));
        assertEquals(
                13,
                ((Number) ((Map<?, ?>) cancellation.get("params")).get("requestId")).intValue());
        assertEquals("t-1", taskStreamsEnded.poll(10, TimeUnit.SECONDS));
        assertNull(taskStreamsEnded.poll(200, TimeUnit.MILLISECONDS));
    }

    /**
     * A task stream the client cancels, or one still open at the end of the input, runs its end
     * callback once, and is not told a cancellation.
     */
    @Test
    void aTaskStreamsEndCallbackRunsOnACancelAndAtTheEndOfInput() throws Exception {
        send(
                request(
                        14,
                        McpSchema.METHOD_SUBSCRIPTIONS_LISTEN,
                        Map.of("notifications", Map.of("taskIds", List.of("t-1"))),
                        meta()));
        assertEquals(
                McpSchema.METHOD_NOTIFICATION_SUBSCRIPTIONS_ACKNOWLEDGED, read().get("method"));
        assertEquals("notifications/tasks", read().get("method"));
        Map<String, Object> cancel = new LinkedHashMap<>();
        cancel.put("jsonrpc", "2.0");
        cancel.put("method", "notifications/cancelled");
        cancel.put("params", Map.of("requestId", 14));
        send(cancel);
        assertEquals("t-1", taskStreamsEnded.poll(10, TimeUnit.SECONDS));

        send(
                request(
                        15,
                        McpSchema.METHOD_SUBSCRIPTIONS_LISTEN,
                        Map.of("notifications", Map.of("taskIds", List.of("t-2"))),
                        meta()));
        assertEquals(
                McpSchema.METHOD_NOTIFICATION_SUBSCRIPTIONS_ACKNOWLEDGED, read().get("method"));
        assertEquals("notifications/tasks", read().get("method"));
        toServer.close();
        assertEquals("t-2", taskStreamsEnded.poll(10, TimeUnit.SECONDS));
        assertTrue(outputClosed.await(10, TimeUnit.SECONDS), "the connector did not close");
        assertNull(lines.poll(), "a frame followed the cancelled streams");
        assertNull(taskStreamsEnded.poll(200, TimeUnit.MILLISECONDS));
    }

    /**
     * An events/stream runs over stdio: confirmed, tagged with its string request id, fed live
     * events, and ended without a response by a cancellation, while other requests are answered.
     */
    @Test
    void anEventStreamRunsUntilCancelled() throws Exception {
        Map<String, Object> open =
                request(0, "events/stream", Map.of("name", "order.created"), meta());
        open.put("id", "s-1");
        send(open);
        Map<String, Object> active = read();
        assertEquals("notifications/events/active", active.get("method"), active.toString());
        Map<?, ?> params = (Map<?, ?>) active.get("params");
        assertEquals("s-1", ((Map<?, ?>) params.get("_meta")).get(McpEvents.SUBSCRIPTION_ID_META));

        adapter.getEvents().emit("order.created", Map.of("n", 1));
        Map<String, Object> event = read();
        assertEquals("notifications/events/event", event.get("method"), event.toString());
        assertEquals(Map.of("n", 1), ((Map<?, ?>) event.get("params")).get("data"));

        send(request(16, "server/discover", Map.of(), meta()));
        assertEquals(16, ((Number) read().get("id")).intValue());

        Map<String, Object> cancel = new LinkedHashMap<>();
        cancel.put("jsonrpc", "2.0");
        cancel.put("method", "notifications/cancelled");
        cancel.put("params", Map.of("requestId", "s-1"));
        send(cancel);
        send(request(17, "server/discover", Map.of(), meta()));
        Map<String, Object> reply = read();
        assertEquals(17, ((Number) reply.get("id")).intValue(), reply.toString());
        adapter.getEvents().emit("order.created", Map.of("n", 2));
        assertNull(lines.poll(300, TimeUnit.MILLISECONDS), "the cancelled stream went on");
    }

    /** A request naming the cancellation method is answered, and cancels nothing. */
    @Test
    void aRequestNamedCancelledIsAnsweredAndCancelsNothing() throws Exception {
        Map<String, Object> meta = meta();
        meta.put(MetaKeys.PROGRESS_TOKEN, "p3");
        send(request(8, "tools/call", Map.of("name", "endless", "arguments", Map.of()), meta));
        assertEquals("notifications/progress", read().get("method"));

        send(request(9, "notifications/cancelled", Map.of("requestId", 8), meta()));
        Map<String, Object> reply = read();

        assertEquals(9, ((Number) reply.get("id")).intValue(), reply.toString());
        assertTrue(reply.containsKey("error"), reply.toString());
        assertEquals(1, cancelled.getCount(), "the call was cancelled");
    }

    /** The adapter's listen limit applies over stdio, above the default too. */
    @Test
    void theAdapterListenLimitAppliesOverStdio() throws Exception {
        for (int id = 100; id < 100 + LISTENS; id++) {
            send(
                    request(
                            id,
                            McpSchema.METHOD_SUBSCRIPTIONS_LISTEN,
                            Map.of("notifications", Map.of("toolsListChanged", true)),
                            meta()));
        }
        for (int i = 0; i < LISTENS; i++) {
            Map<String, Object> ack = read();
            assertEquals(
                    McpSchema.METHOD_NOTIFICATION_SUBSCRIPTIONS_ACKNOWLEDGED,
                    ack.get("method"),
                    ack.toString());
        }

        send(
                request(
                        200,
                        McpSchema.METHOD_SUBSCRIPTIONS_LISTEN,
                        Map.of("notifications", Map.of("toolsListChanged", true)),
                        meta()));
        Map<String, Object> refused = read();
        assertEquals(200, ((Number) refused.get("id")).intValue(), refused.toString());
        assertTrue(refused.containsKey("error"), refused.toString());
    }

    /** A request whose id is neither a string nor a number is answered with a null id. */
    @Test
    void anInvalidIdIsNotEchoed() throws Exception {
        Map<String, Object> envelope = request(0, "tools/list", Map.of(), meta());
        envelope.put("id", Map.of("not", "an id"));
        send(envelope);
        Map<String, Object> reply = read();

        assertTrue(reply.containsKey("id"), reply.toString());
        assertEquals(null, reply.get("id"), reply.toString());
        assertTrue(reply.containsKey("error"), reply.toString());
    }

    /** A cancellation naming an id beyond the long range does not match the largest long. */
    @Test
    void anOutOfRangeIdCancelsNothing() throws Exception {
        Map<String, Object> meta = meta();
        meta.put(MetaKeys.PROGRESS_TOKEN, "p4");
        Map<String, Object> call =
                request(0, "tools/call", Map.of("name", "endless", "arguments", Map.of()), meta);
        call.put("id", Long.MAX_VALUE);
        send(call);
        assertEquals("notifications/progress", read().get("method"));

        sendRaw(
                "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\","
                        + "\"params\":{\"requestId\":9223372036854775808.0}}");
        send(
                request(
                        10,
                        "tools/call",
                        Map.of("name", "echo", "arguments", Map.of("text", "still")),
                        meta()));
        assertEquals("echo:still", firstText(result(read())));
        assertEquals(1, cancelled.getCount(), "another request was cancelled");

        sendRaw(
                "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\","
                        + "\"params\":{\"requestId\":9223372036854775807}}");
        assertTrue(cancelled.await(10, TimeUnit.SECONDS), "the request was not cancelled");
    }

    /** A cancellation naming an integral floating-point id matches its exact value. */
    @Test
    void anExactFloatingPointIdCancelsItsRequest() throws Exception {
        Map<String, Object> meta = meta();
        meta.put(MetaKeys.PROGRESS_TOKEN, "p5");
        Map<String, Object> call =
                request(0, "tools/call", Map.of("name", "endless", "arguments", Map.of()), meta);
        call.put("id", 1000000000000000128L);
        send(call);
        assertEquals("notifications/progress", read().get("method"));

        sendRaw(
                "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\","
                        + "\"params\":{\"requestId\":1000000000000000128.0}}");

        assertTrue(cancelled.await(10, TimeUnit.SECONDS), "the request was not cancelled");
    }

    /**
     * A _meta version neither era speaks is answered with -32022 listing both, as over HTTP, cut
     * when long; a notification naming one is dropped, and the session goes on.
     */
    @Test
    void anUnsupportedMetaVersionIsToldTheSupportedOnes() throws Exception {
        String lengthy = "2027-" + "x".repeat(900);
        List<Object> versions = List.of("2027-03-15", "garbage", "2025-06-18", 20270315, lengthy);
        int id = 300;
        for (Object version : versions) {
            Map<String, Object> meta = meta();
            meta.put(MetaKeys.PROTOCOL_VERSION, version);
            Map<String, Object> notification =
                    request(0, "notifications/initialized", Map.of(), meta);
            notification.remove("id");
            send(notification);
            send(request(++id, "tools/list", Map.of(), meta));
            Map<String, Object> reply = read();

            assertEquals(id, ((Number) reply.get("id")).intValue(), reply.toString());
            Map<?, ?> error = (Map<?, ?>) reply.get("error");
            assertEquals(
                    McpProtocol.UNSUPPORTED_PROTOCOL_VERSION,
                    ((Number) error.get("code")).intValue(),
                    reply.toString());
            assertEquals("Unsupported protocol version", error.get("message"));
            Map<?, ?> data = (Map<?, ?>) error.get("data");
            assertEquals(
                    List.of(McpProtocol.MODERN_VERSION, McpProtocol.VERSION),
                    data.get("supported"));
            String requested = String.valueOf(version);
            assertEquals(
                    requested.substring(0, Math.min(64, requested.length())),
                    data.get("requested"));
        }

        send(
                request(
                        ++id,
                        "tools/call",
                        Map.of("name", "echo", "arguments", Map.of("text", "after")),
                        meta()));
        assertEquals("echo:after", firstText(result(read())));
    }

    /** A _meta naming 2025-11-25 still goes to the 2025-11-25 edge. */
    @Test
    void aLegacyMetaVersionIsServed() throws Exception {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put(MetaKeys.PROTOCOL_VERSION, McpProtocol.VERSION);
        send(request(400, "tools/list", Map.of(), meta));
        Map<String, Object> reply = read();

        assertEquals(400, ((Number) reply.get("id")).intValue(), reply.toString());
        assertTrue(reply.containsKey("result"), reply.toString());
    }

    private static Map<String, Object> request(
            int id, String method, Map<String, Object> params, Map<String, Object> meta) {
        Map<String, Object> withMeta = new LinkedHashMap<>(params);
        withMeta.put("_meta", meta);
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("jsonrpc", "2.0");
        envelope.put("id", id);
        envelope.put("method", method);
        envelope.put("params", withMeta);
        return envelope;
    }

    private static Map<String, Object> meta() {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put(MetaKeys.PROTOCOL_VERSION, McpProtocol.MODERN_VERSION);
        meta.put(MetaKeys.CLIENT_CAPABILITIES, Map.of());
        return meta;
    }

    private void send(Map<String, Object> message) throws IOException {
        toServer.write(
                (MAPPER.writeValueAsString(message) + "\n").getBytes(StandardCharsets.UTF_8));
        toServer.flush();
    }

    private void sendRaw(String line) throws IOException {
        toServer.write((line + "\n").getBytes(StandardCharsets.UTF_8));
        toServer.flush();
    }

    private Map<String, Object> read() throws Exception {
        String line = lines.poll(10, TimeUnit.SECONDS);
        assertNotNull(line, "no server output");
        return MAPPER.readValue(line, new TypeRef<Map<String, Object>>() {});
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> result(Map<String, Object> envelope) {
        assertTrue(envelope.containsKey("result"), envelope.toString());
        return (Map<String, Object>) envelope.get("result");
    }

    private static String firstText(Map<String, Object> result) {
        return (String) ((Map<?, ?>) ((List<?>) result.get("content")).get(0)).get("text");
    }

    private static CallToolResult text(String text) {
        return CallToolResult.builder().addContent(TextContent.builder(text).build()).build();
    }
}
