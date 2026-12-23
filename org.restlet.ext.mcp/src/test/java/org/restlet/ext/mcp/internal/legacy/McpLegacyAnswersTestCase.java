/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp.internal.legacy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.spec.McpSchema;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.restlet.ext.mcp.McpClientAdapter;
import org.restlet.ext.mcp.internal.McpLegacyEdge;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.util.context.Context;

/** How the legacy client answers, or refuses, the requests of a legacy server (#1905). */
class McpLegacyAnswersTestCase {
    private static final Duration WAIT = Duration.ofSeconds(5);

    /** The handlers' time limit where they must outlive the polling, however loaded the host. */
    private static final Duration HANDLERS = Duration.ofMinutes(1);

    private static final io.modelcontextprotocol.modern.McpSchema.ClientCapabilities FORM_ONLY =
            new io.modelcontextprotocol.modern.McpSchema.ClientCapabilities(
                    null,
                    null,
                    new io.modelcontextprotocol.modern.McpSchema.ClientCapabilities.Sampling(),
                    new io.modelcontextprotocol.modern.McpSchema.ClientCapabilities.Elicitation(
                            null, null),
                    null);

    /**
     * Nothing declared: every request is refused as not found, handlers or not, but a {@code ping},
     * which gets an empty result (#1926).
     */
    @Test
    void refusesEverythingByDefault() {
        var answers = new McpLegacyAnswers(McpLegacyEdge.Answers.NONE, WAIT, 4);

        for (String method :
                List.of(
                        McpSchema.METHOD_ROOTS_LIST,
                        McpSchema.METHOD_SAMPLING_CREATE_MESSAGE,
                        McpSchema.METHOD_ELICITATION_CREATE,
                        "tools/list")) {
            assertEquals(McpSchema.ErrorCodes.METHOD_NOT_FOUND, code(answers, method, Map.of()));
        }
        McpSchema.JSONRPCResponse pong =
                answers.answer(request(McpSchema.METHOD_PING, null)).block(WAIT);
        assertEquals("s1", pong.id());
        assertNull(pong.error());
        assertEquals(Map.of(), pong.result());
    }

    /**
     * {@code elicitation: {}} means form mode only: a form request, with or without a mode, is
     * answered with the context given, a URL one or an unknown mode refused with invalid params, as
     * the revision {@code 2025-11-25} requires (#1926).
     */
    @Test
    void answersTheDeclaredModeOnly() {
        var answers =
                answers(
                        FORM_ONLY,
                        null,
                        request ->
                                Mono.deferContextual(
                                        context ->
                                                Mono.just(
                                                        io.modelcontextprotocol.modern.McpSchema
                                                                .ElicitResult.accept(
                                                                Map.of(
                                                                        "who",
                                                                        context.get("who"))))));
        Map<String, Object> form =
                Map.of("message", "Which?", "requestedSchema", Map.of("type", "object"));

        for (Map<String, Object> params : List.of(form, with(form, "mode", "form"))) {
            McpSchema.JSONRPCResponse response =
                    answers.answer(request(McpSchema.METHOD_ELICITATION_CREATE, params))
                            .contextWrite(Context.of("who", "alice"))
                            .block(WAIT);
            assertNull(response.error());
            assertEquals(
                    Map.of("action", "accept", "content", Map.of("who", "alice")),
                    response.result());
        }
        assertEquals(
                McpSchema.ErrorCodes.INVALID_PARAMS,
                code(
                        answers,
                        McpSchema.METHOD_ELICITATION_CREATE,
                        Map.of("mode", "url", "message", "Go", "url", "https://example.com")));
        assertEquals(
                McpSchema.ErrorCodes.INVALID_PARAMS,
                code(answers, McpSchema.METHOD_ELICITATION_CREATE, with(form, "mode", "other")));
    }

    /** Params that don't read as the request are invalid; a handler's own error goes back. */
    @Test
    void answersFailuresWithErrors() {
        var invalid = answers(FORM_ONLY, request -> Mono.never(), request -> Mono.never());
        assertEquals(
                McpSchema.ErrorCodes.INVALID_PARAMS,
                code(invalid, McpSchema.METHOD_SAMPLING_CREATE_MESSAGE, Map.of("messages", 1)));

        var rejected =
                answers(
                        FORM_ONLY,
                        request -> Mono.error(new McpException(-1, "User rejected", "why")),
                        null);
        McpSchema.JSONRPCResponse response =
                rejected.answer(request(McpSchema.METHOD_SAMPLING_CREATE_MESSAGE, sampling()))
                        .block(WAIT);
        assertEquals(-1, response.error().code());
        assertEquals("User rejected", response.error().message());
        assertEquals("why", response.error().data());
        // A form elicitation declared without its handler is refused.
        assertEquals(
                McpSchema.ErrorCodes.METHOD_NOT_FOUND,
                code(
                        rejected,
                        McpSchema.METHOD_ELICITATION_CREATE,
                        Map.of("message", "Which?", "requestedSchema", Map.of())));
    }

    /** A failure, an empty answer or a timeout is an internal error that tells no detail. */
    @Test
    void hidesInternalFailures() {
        for (Mono<io.modelcontextprotocol.modern.McpSchema.CreateMessageResult> outcome :
                List.<Mono<io.modelcontextprotocol.modern.McpSchema.CreateMessageResult>>of(
                        Mono.error(new IllegalStateException("secret")),
                        Mono.empty(),
                        Mono.never())) {
            var answers =
                    new McpLegacyAnswers(
                            new McpLegacyEdge.Answers(
                                    FORM_ONLY, null, request -> outcome, null, null, null),
                            Duration.ofMillis(200),
                            4);
            McpSchema.JSONRPCResponse response =
                    answers.answer(request(McpSchema.METHOD_SAMPLING_CREATE_MESSAGE, sampling()))
                            .block(WAIT);
            assertEquals(McpSchema.ErrorCodes.INTERNAL_ERROR, response.error().code());
            assertNotEquals("secret", response.error().message());
            assertNull(response.error().data());
        }
    }

    /**
     * Past the bound, a request is refused at once without running its handler; closing cancels the
     * handlers still running, and a request answered after is dropped.
     */
    @Test
    void boundsAndCancelsTheAnswers() throws Exception {
        AtomicInteger started = new AtomicInteger();
        CountDownLatch cancelled = new CountDownLatch(2);
        var answers =
                new McpLegacyAnswers(
                        new McpLegacyEdge.Answers(
                                FORM_ONLY,
                                null,
                                request ->
                                        Mono
                                                .<io.modelcontextprotocol.modern.McpSchema
                                                                .CreateMessageResult>
                                                        never()
                                                .doOnSubscribe(s -> started.incrementAndGet())
                                                .doOnCancel(cancelled::countDown),
                                null,
                                null,
                                null),
                        HANDLERS,
                        2);
        List<McpSchema.JSONRPCResponse> sent = new CopyOnWriteArrayList<>();
        java.util.function.Function<McpSchema.JSONRPCResponse, Mono<Void>> reply =
                response -> Mono.fromRunnable(() -> sent.add(response));

        for (int i = 0; i < 3; i++) {
            answers.answer(
                    request(McpSchema.METHOD_SAMPLING_CREATE_MESSAGE, sampling()),
                    Context.empty(),
                    reply);
        }

        assertEquals(1, sent.size());
        assertEquals(McpSchema.ErrorCodes.INTERNAL_ERROR, sent.getFirst().error().code());
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (started.get() < 2 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(2, started.get());
        answers.close();
        assertTrue(cancelled.await(5, TimeUnit.SECONDS));
        assertTrue(
                answers.answer(request(McpSchema.METHOD_PING, Map.of()), Context.empty(), reply)
                        .isDisposed());
        assertEquals(1, sent.size());
    }

    /**
     * Refusals are bounded too: past both bounds a request is dropped, and a refusal sent frees its
     * place.
     */
    @Test
    void boundsTheRefusals() {
        var answers =
                new McpLegacyAnswers(
                        new McpLegacyEdge.Answers(
                                FORM_ONLY, null, request -> Mono.never(), null, null, null),
                        HANDLERS,
                        1);
        List<Sinks.Empty<Void>> replies = new CopyOnWriteArrayList<>();
        java.util.function.Function<McpSchema.JSONRPCResponse, Mono<Void>> stalled =
                response -> {
                    Sinks.Empty<Void> sent = Sinks.empty();
                    replies.add(sent);
                    return sent.asMono();
                };
        McpSchema.JSONRPCRequest sample =
                request(McpSchema.METHOD_SAMPLING_CREATE_MESSAGE, sampling());

        answers.answer(sample, Context.empty(), stalled);
        answers.answer(sample, Context.empty(), stalled);
        assertEquals(1, replies.size());
        answers.answer(sample, Context.empty(), stalled);
        assertEquals(1, replies.size());

        replies.getFirst().tryEmitEmpty();
        answers.answer(sample, Context.empty(), stalled);
        assertEquals(2, replies.size());
        answers.close();
    }

    /**
     * The end of the exchange cancels a handler that hasn't answered, and nothing is sent; a reply
     * already being sent goes on, but frees its place.
     */
    @Test
    void anExchangeEndCancelsTheHandlerOnly() throws Exception {
        CountDownLatch cancelled = new CountDownLatch(1);
        Sinks.One<io.modelcontextprotocol.modern.McpSchema.CreateMessageResult> result =
                Sinks.one();
        AtomicInteger calls = new AtomicInteger();
        var answers =
                new McpLegacyAnswers(
                        new McpLegacyEdge.Answers(
                                FORM_ONLY,
                                null,
                                request ->
                                        calls.getAndIncrement() == 0
                                                ? Mono
                                                        .<io.modelcontextprotocol.modern.McpSchema
                                                                        .CreateMessageResult>
                                                                never()
                                                        .doOnCancel(cancelled::countDown)
                                                : result.asMono(),
                                null,
                                null,
                                null),
                        HANDLERS,
                        1);
        List<McpSchema.JSONRPCResponse> sent = new CopyOnWriteArrayList<>();
        Sinks.Empty<Void> sending = Sinks.empty();
        java.util.function.Function<McpSchema.JSONRPCResponse, Mono<Void>> reply =
                response -> {
                    sent.add(response);
                    return sending.asMono();
                };
        McpSchema.JSONRPCRequest sample =
                request(McpSchema.METHOD_SAMPLING_CREATE_MESSAGE, sampling());

        var first = answers.answer(sample, Context.empty(), reply);
        awaitCalls(calls, 1);
        first.dispose();
        assertTrue(cancelled.await(5, TimeUnit.SECONDS));
        assertTrue(sent.isEmpty());

        // The place came back: the next request is answered, and its reply outlives the exchange.
        var second = answers.answer(sample, Context.empty(), reply);
        awaitCalls(calls, 2);
        result.tryEmitValue(
                new io.modelcontextprotocol.modern.McpSchema.CreateMessageResult(
                        io.modelcontextprotocol.modern.McpSchema.Role.ASSISTANT,
                        new io.modelcontextprotocol.modern.McpSchema.TextContent(null, "x", null),
                        "model",
                        null,
                        null));
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (sent.isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(1, sent.size());
        second.dispose();
        // Still sending, but its exchange ended: the place came back, a third request is answered.
        answers.answer(sample, Context.empty(), reply);
        awaitCalls(calls, 3);
        deadline = System.nanoTime() + WAIT.toNanos();
        while (sent.size() < 2 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(2, sent.size());
        assertNull(sent.get(1).error());
        answers.close();
    }

    /**
     * A request no handler answers takes no place: a {@code ping} answered, another refused as not
     * found, even with none left.
     */
    @Test
    void refusesUnansweredRequestsWithoutAPlace() {
        var answers =
                new McpLegacyAnswers(
                        new McpLegacyEdge.Answers(
                                FORM_ONLY, null, request -> Mono.never(), null, null, null),
                        HANDLERS,
                        1);
        List<McpSchema.JSONRPCResponse> sent = new CopyOnWriteArrayList<>();
        java.util.function.Function<McpSchema.JSONRPCResponse, Mono<Void>> reply =
                response -> Mono.fromRunnable(() -> sent.add(response));

        answers.answer(
                request(McpSchema.METHOD_SAMPLING_CREATE_MESSAGE, sampling()),
                Context.empty(),
                reply);
        answers.answer(request(McpSchema.METHOD_PING, Map.of()), Context.empty(), reply);
        answers.answer(request(McpSchema.METHOD_ROOTS_LIST, Map.of()), Context.empty(), reply);

        assertEquals(2, sent.size());
        assertNull(sent.get(0).error());
        assertEquals(Map.of(), sent.get(0).result());
        assertEquals(McpSchema.ErrorCodes.METHOD_NOT_FOUND, sent.get(1).error().code());
        answers.close();
    }

    /**
     * A sampling request offering tools, or a tool choice, is refused with invalid params without
     * calling the handler: the modern types can't carry them, and {@code sampling.tools} is never
     * declared (#1926).
     */
    @Test
    void refusesSamplingWithTools() {
        AtomicInteger calls = new AtomicInteger();
        var answers =
                answers(
                        FORM_ONLY,
                        request -> {
                            calls.incrementAndGet();
                            return Mono.never();
                        },
                        null);
        Map<String, Object> tool =
                Map.of("name", "get_weather", "inputSchema", Map.of("type", "object"));

        assertEquals(
                McpSchema.ErrorCodes.INVALID_PARAMS,
                code(
                        answers,
                        McpSchema.METHOD_SAMPLING_CREATE_MESSAGE,
                        with(sampling(), "tools", List.of(tool))));
        assertEquals(
                McpSchema.ErrorCodes.INVALID_PARAMS,
                code(
                        answers,
                        McpSchema.METHOD_SAMPLING_CREATE_MESSAGE,
                        with(sampling(), "toolChoice", Map.of("mode", "auto"))));
        assertEquals(0, calls.get());
        // Sampling not declared: not found, tools or not.
        assertEquals(
                McpSchema.ErrorCodes.METHOD_NOT_FOUND,
                code(
                        new McpLegacyAnswers(McpLegacyEdge.Answers.NONE, WAIT, 4),
                        McpSchema.METHOD_SAMPLING_CREATE_MESSAGE,
                        with(sampling(), "tools", List.of(tool))));
    }

    /**
     * A URL elicitation keeps the server's {@code elicitationId} in the modern request's {@code
     * _meta}, beside the server's own; one without an id is invalid (#1926).
     */
    @Test
    void keepsTheElicitationId() {
        List<io.modelcontextprotocol.modern.McpSchema.ElicitUrlRequest> asked =
                new CopyOnWriteArrayList<>();
        var answers =
                new McpLegacyAnswers(
                        new McpLegacyEdge.Answers(
                                new io.modelcontextprotocol.modern.McpSchema.ClientCapabilities(
                                        null,
                                        null,
                                        null,
                                        new io.modelcontextprotocol.modern.McpSchema
                                                .ClientCapabilities.Elicitation(
                                                null,
                                                new io.modelcontextprotocol.modern.McpSchema
                                                        .ClientCapabilities.Elicitation.Url()),
                                        null),
                                null,
                                null,
                                null,
                                request -> {
                                    asked.add(request);
                                    return Mono.just(
                                            io.modelcontextprotocol.modern.McpSchema.ElicitResult
                                                    .accept(null));
                                },
                                null),
                        WAIT,
                        4);
        Map<String, Object> url =
                Map.of(
                        "mode",
                        "url",
                        "message",
                        "Sign in",
                        "url",
                        "https://example.com/sign-in",
                        "elicitationId",
                        "e1",
                        "_meta",
                        Map.of("trace", "t1"));

        McpSchema.JSONRPCResponse response =
                answers.answer(request(McpSchema.METHOD_ELICITATION_CREATE, url)).block(WAIT);

        assertNull(response.error());
        assertEquals(1, asked.size());
        assertEquals("https://example.com/sign-in", asked.getFirst().url());
        assertEquals(
                Map.of("trace", "t1", McpClientAdapter.LEGACY_ELICITATION_ID, "e1"),
                asked.getFirst().meta());
        var bare = new java.util.HashMap<>(url);
        bare.remove("_meta");
        answers.answer(request(McpSchema.METHOD_ELICITATION_CREATE, bare)).block(WAIT);
        assertEquals(Map.of(McpClientAdapter.LEGACY_ELICITATION_ID, "e1"), asked.get(1).meta());
        bare.put("elicitationId", " ");
        assertEquals(
                McpSchema.ErrorCodes.INVALID_PARAMS,
                code(answers, McpSchema.METHOD_ELICITATION_CREATE, bare));
        bare.remove("elicitationId");
        assertEquals(
                McpSchema.ErrorCodes.INVALID_PARAMS,
                code(answers, McpSchema.METHOD_ELICITATION_CREATE, bare));
        // Form mode isn't declared.
        assertEquals(
                McpSchema.ErrorCodes.INVALID_PARAMS,
                code(
                        answers,
                        McpSchema.METHOD_ELICITATION_CREATE,
                        Map.of("message", "Which?", "requestedSchema", Map.of())));
        assertEquals(2, asked.size());
    }

    private static void awaitCalls(AtomicInteger calls, int count) throws InterruptedException {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (calls.get() < count && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(count, calls.get());
    }

    private static McpLegacyAnswers answers(
            io.modelcontextprotocol.modern.McpSchema.ClientCapabilities declared,
            java.util.function.Function<
                            io.modelcontextprotocol.modern.McpSchema.CreateMessageRequest,
                            Mono<io.modelcontextprotocol.modern.McpSchema.CreateMessageResult>>
                    sampling,
            io.modelcontextprotocol.modern.client.McpAsyncElicitationHandler<
                            io.modelcontextprotocol.modern.McpSchema.ElicitFormRequest>
                    form) {
        return new McpLegacyAnswers(
                new McpLegacyEdge.Answers(declared, null, sampling, form, null, null), WAIT, 4);
    }

    private static int code(McpLegacyAnswers answers, String method, Map<String, Object> params) {
        return answers.answer(request(method, params)).block(WAIT).error().code();
    }

    private static McpSchema.JSONRPCRequest request(String method, Object params) {
        return new McpSchema.JSONRPCRequest(McpSchema.JSONRPC_VERSION, method, "s1", params);
    }

    private static Map<String, Object> sampling() {
        return Map.of(
                "messages",
                List.of(Map.of("role", "user", "content", Map.of("type", "text", "text", "Hi"))),
                "maxTokens",
                10);
    }

    private static Map<String, Object> with(Map<String, Object> map, String key, Object value) {
        var copy = new java.util.HashMap<>(map);
        copy.put(key, value);
        return copy;
    }
}
