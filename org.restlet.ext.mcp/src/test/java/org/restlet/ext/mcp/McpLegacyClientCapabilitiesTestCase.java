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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.server.McpAsyncServer;
import io.modelcontextprotocol.server.McpAsyncServerExchange;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.spec.McpSchema;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Client;
import org.restlet.Context;
import org.restlet.Server;
import org.restlet.data.Protocol;
import reactor.core.publisher.Mono;

/**
 * The client capabilities {@link McpClientAdapter} declares to a legacy server, and the handlers
 * answering what that server asks during a call, each with the Reactor context of its call (#1905).
 */
class McpLegacyClientCapabilitiesTestCase {
    private static final Duration WAIT = Duration.ofSeconds(10);
    private static final String CALLER = "caller";

    private static final io.modelcontextprotocol.modern.McpSchema.ClientCapabilities ALL =
            new io.modelcontextprotocol.modern.McpSchema.ClientCapabilities(
                    null,
                    new io.modelcontextprotocol.modern.McpSchema.ClientCapabilities.Roots(),
                    new io.modelcontextprotocol.modern.McpSchema.ClientCapabilities.Sampling(),
                    new io.modelcontextprotocol.modern.McpSchema.ClientCapabilities.Elicitation(
                            new io.modelcontextprotocol.modern.McpSchema.ClientCapabilities
                                    .Elicitation.Form(),
                            new io.modelcontextprotocol.modern.McpSchema.ClientCapabilities
                                    .Elicitation.Url()),
                    null);

    private final List<AutoCloseable> closing = new ArrayList<>();

    /** Counted down once a client's sampling handler runs, for {@code fire}. */
    private final CountDownLatch handling = new CountDownLatch(1);

    private Client connector;
    private McpLegacySessionHost host;
    private String target;

    @BeforeEach
    void setUp() throws Exception {
        Context context = new Context();
        context.getParameters().set("followRedirects", "false");
        connector = new Client(context, Protocol.HTTP);
        connector.start();
        host = new McpLegacySessionHost(Duration.ofMillis(200), WAIT);
        McpAsyncServer sdk =
                McpServer.async(host)
                        .serverInfo("legacy", "1")
                        .capabilities(
                                McpSchema.ServerCapabilities.builder()
                                        .tools(true)
                                        .resources(false, false)
                                        .prompts(false)
                                        .build())
                        .requestTimeout(WAIT)
                        .tools(
                                tool("roots", (exchange, request) -> roots(exchange)),
                                tool("sample", (exchange, request) -> sample(exchange)),
                                tool("ask", (exchange, request) -> ask(exchange)),
                                tool("visit", (exchange, request) -> visit(exchange)),
                                tool("fire", (exchange, request) -> fire(exchange)),
                                tool(
                                        "ping",
                                        (exchange, request) ->
                                                exchange.ping().map(pong -> "pong:" + pong)))
                        .build();
        Server server = new Server(new Context(), Protocol.HTTP, 0, host);
        server.start();
        closing.add(() -> sdk.closeGracefully().onErrorComplete().block(WAIT));
        closing.add(server::stop);
        target = "http://localhost:" + server.getActualPort() + "/mcp";
    }

    @AfterEach
    void cleanup() throws Exception {
        Exception failure = null;
        List<AutoCloseable> order = new ArrayList<>();
        closing.reversed().stream().filter(McpClientAdapter.class::isInstance).forEach(order::add);
        order.add(connector::stop);
        closing.reversed().stream()
                .filter(resource -> !(resource instanceof McpClientAdapter))
                .forEach(order::add);
        for (AutoCloseable resource : order) {
            try {
                resource.close();
            } catch (Exception e) {
                failure = failure == null ? e : failure;
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    /**
     * A handler may call another client with the context of the call it answers for, whether that
     * client sends its requests again on an expired session or not (#1966).
     */
    @Test
    void aHandlerCallsAnotherClientWithItsContext() {
        for (boolean retry : new boolean[] {false, true}) {
            McpClientAdapter nested = client(adapter -> adapter.setLegacyRetryOnExpiry(retry));
            McpClientAdapter client =
                    client(
                            adapter -> {
                                answering(adapter);
                                adapter.setLegacyRoots(
                                        () ->
                                                Mono.deferContextual(
                                                                context ->
                                                                        Mono.fromCallable(
                                                                                () ->
                                                                                        roots(
                                                                                                text(
                                                                                                        nested
                                                                                                                .callTool(
                                                                                                                        "roots",
                                                                                                                        Map
                                                                                                                                .of(),
                                                                                                                        context)))))
                                                        .subscribeOn(
                                                                reactor.core.scheduler.Schedulers
                                                                        .boundedElastic()));
                            });

            assertEquals("file:///refused:-32601", text(client.callTool("roots", Map.of())));
            if (retry) {
                host.expire(nested.getLegacySessionId());
                assertEquals("file:///refused:-32601", text(client.callTool("roots", Map.of())));
            }
        }
    }

    /** By default, nothing is declared, and what the server asks is refused. */
    @Test
    void declaresNothingByDefault() {
        McpClientAdapter client = client(adapter -> {});

        assertEquals(
                io.modelcontextprotocol.modern.McpSchema.ClientCapabilities.NONE,
                client.getLegacyCapabilities());
        assertEquals(List.of(Map.of()), host.capabilities);
        assertEquals("refused:-32601", text(client.callTool("roots", Map.of())));
    }

    /**
     * Each declared capability is sent in {@code initialize}, and its requests during a tool call
     * are answered by its handler, with the context of the call.
     */
    @Test
    void answersEachDeclaredRequestWithTheContextOfItsCall() {
        McpClientAdapter client = client(McpLegacyClientCapabilitiesTestCase::answering);

        assertEquals(
                List.of(
                        Map.of(
                                "roots",
                                Map.of(),
                                "sampling",
                                Map.of(),
                                "elicitation",
                                Map.of("form", Map.of(), "url", Map.of()))),
                host.capabilities);
        reactor.util.context.Context alice = reactor.util.context.Context.of(CALLER, "alice");
        assertEquals("file:///alice", text(client.callTool("roots", Map.of(), alice)));
        assertEquals("alice:Hello", text(client.callTool("sample", Map.of(), alice)));
        assertEquals("accept:alice", text(client.callTool("ask", Map.of(), alice)));
        assertEquals("accept", text(client.callTool("visit", Map.of(), alice)));
        assertEquals("decline", text(client.callTool("visit", Map.of())));
        assertEquals("file:///nobody", text(client.callTool("roots", Map.of())));
    }

    /**
     * What the server asks on the response stream of a listing is answered with the context of that
     * listing, or an empty one without (#1925).
     */
    @Test
    @SuppressWarnings("deprecation") // Roots are deprecated, still served to legacy clients.
    void answersWhatTheServerAsksDuringAListingWithItsContext() {
        List<String> asked = new CopyOnWriteArrayList<>();
        for (String method :
                List.of(
                        McpSchema.METHOD_TOOLS_LIST,
                        McpSchema.METHOD_RESOURCES_LIST,
                        McpSchema.METHOD_RESOURCES_TEMPLATES_LIST,
                        McpSchema.METHOD_PROMPT_LIST)) {
            host.before.put(
                    method,
                    stream ->
                            stream.sendRequest(
                                            McpSchema.METHOD_ROOTS_LIST,
                                            null,
                                            new TypeRef<McpSchema.ListRootsResult>() {})
                                    .doOnNext(
                                            result ->
                                                    asked.add(
                                                            method
                                                                    + " "
                                                                    + result.roots()
                                                                            .getFirst()
                                                                            .uri())));
        }
        McpClientAdapter client = client(McpLegacyClientCapabilitiesTestCase::answering);

        assertEquals(6, client.listTools(null, caller("alice")).tools().size());
        client.listResources(null, caller("bob"));
        client.listResourceTemplates(null, caller("carol"));
        client.listPrompts(null, caller("dave"));
        client.listTools(null);

        assertEquals(
                List.of(
                        "tools/list file:///alice",
                        "resources/list file:///bob",
                        "resources/templates/list file:///carol",
                        "prompts/list file:///dave",
                        "tools/list file:///nobody"),
                asked);
    }

    /** One adapter serves concurrent calls: each request is answered for its own caller. */
    @Test
    void answersConcurrentCallsEachForItsCaller() throws Exception {
        CountDownLatch both = new CountDownLatch(2);
        McpClientAdapter client =
                client(
                        adapter -> {
                            adapter.setLegacyCapabilities(ALL);
                            adapter.setLegacyRoots(
                                    () ->
                                            Mono.deferContextual(
                                                    context -> {
                                                        // Both calls are in flight at once.
                                                        both.countDown();
                                                        try {
                                                            assertTrue(
                                                                    both.await(
                                                                            5, TimeUnit.SECONDS));
                                                        } catch (InterruptedException e) {
                                                            Thread.currentThread().interrupt();
                                                        }
                                                        return Mono.just(roots(caller(context)));
                                                    }));
                            adapter.setLegacySampling(request -> Mono.never());
                            adapter.setFormElicitation(request -> Mono.never());
                            adapter.setUrlElicitation(request -> Mono.never());
                        });

        CompletableFuture<String> alice = call(client, "alice");
        CompletableFuture<String> bob = call(client, "bob");

        assertEquals("file:///alice", alice.get(WAIT.toSeconds(), TimeUnit.SECONDS));
        assertEquals("file:///bob", bob.get(WAIT.toSeconds(), TimeUnit.SECONDS));
        assertEquals(1, host.sessions.size());
    }

    /**
     * A capability not declared is refused, even with its handler, and the others are still
     * answered; a handler's own JSON-RPC error reaches the server.
     */
    @Test
    void refusesWhatWasNotDeclared() {
        McpClientAdapter client =
                client(
                        adapter -> {
                            adapter.setLegacyCapabilities(
                                    new io.modelcontextprotocol.modern.McpSchema.ClientCapabilities(
                                            null,
                                            null,
                                            new io.modelcontextprotocol.modern.McpSchema
                                                    .ClientCapabilities.Sampling(),
                                            null,
                                            null));
                            adapter.setLegacyRoots(() -> Mono.just(roots("unasked")));
                            adapter.setLegacySampling(
                                    request ->
                                            Mono.error(
                                                    new io.modelcontextprotocol.modern.McpException(
                                                            -1, "User rejected sampling")));
                        });

        assertEquals(List.of(Map.of("sampling", Map.of())), host.capabilities);
        assertEquals("refused:-32601", text(client.callTool("roots", Map.of())));
        assertEquals("refused:-1", text(client.callTool("sample", Map.of())));
        // The server's SDK sends no elicitation the client didn't declare.
        assertEquals("refused", text(client.callTool("ask", Map.of())));
        assertFalse(host.replies.get("ask").contains("request"));
    }

    /**
     * An answer still running when its call ends is cancelled with its handler, and frees its
     * place: with one call at a time, the next call's request is answered.
     */
    @Test
    void cancelsAnAnswerWhenItsCallEnds() throws Exception {
        CountDownLatch cancelled = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger asked =
                new java.util.concurrent.atomic.AtomicInteger();
        McpClientAdapter client =
                client(
                        adapter -> {
                            answering(adapter);
                            adapter.setMaxConcurrentCalls(1);
                            var answer = adapter.getLegacySampling();
                            adapter.setLegacySampling(
                                    request ->
                                            asked.getAndIncrement() == 0
                                                    ? Mono
                                                            .<io.modelcontextprotocol.modern
                                                                            .McpSchema
                                                                            .CreateMessageResult>
                                                                    never()
                                                            .doOnSubscribe(
                                                                    subscription ->
                                                                            handling.countDown())
                                                            .doOnCancel(cancelled::countDown)
                                                    : answer.apply(request));
                        });

        assertEquals("fired", text(client.callTool("fire", Map.of())));
        assertTrue(cancelled.await(WAIT.toSeconds(), TimeUnit.SECONDS));
        assertEquals(
                "bob:Hello",
                text(
                        client.callTool(
                                "sample",
                                Map.of(),
                                reactor.util.context.Context.of(CALLER, "bob"))));
    }

    /**
     * A {@code ping} from the server is answered with an empty result, nothing declared, and
     * without waiting for the call slot: with one call at a time, the call carrying it holds the
     * only one (#1926).
     */
    @Test
    void answersAPing() {
        McpClientAdapter client = client(adapter -> adapter.setMaxConcurrentCalls(1));

        assertEquals("pong:{}", text(client.callTool("ping", Map.of())));
        assertEquals(List.of("request", "response"), host.replies.get("ping"));
        assertEquals("pong:{}", text(client.callTool("ping", Map.of())));
    }

    /**
     * A sampling request offering tools is refused with invalid params, its handler never called:
     * the client can't carry tools to it, nor tool use back, and declares no {@code sampling.tools}
     * (#1926).
     */
    @Test
    void refusesSamplingWithTools() {
        java.util.concurrent.atomic.AtomicInteger sampled =
                new java.util.concurrent.atomic.AtomicInteger();
        McpClientAdapter client =
                client(
                        adapter -> {
                            answering(adapter);
                            var answer = adapter.getLegacySampling();
                            adapter.setLegacySampling(
                                    request -> {
                                        sampled.incrementAndGet();
                                        return answer.apply(request);
                                    });
                        });

        // No sampling.tools
        assertEquals(Map.of(), ((Map<?, ?>) host.capabilities.getFirst()).get("sampling"));
        host.samplingExtras =
                Map.of(
                        "tools",
                        List.of(
                                Map.of(
                                        "name",
                                        "get_weather",
                                        "inputSchema",
                                        Map.of("type", "object"))));
        assertEquals("refused:-32602", text(client.callTool("sample", Map.of())));
        host.samplingExtras = Map.of("toolChoice", Map.of("mode", "none"));
        assertEquals("refused:-32602", text(client.callTool("sample", Map.of())));
        assertEquals(0, sampled.get());

        host.samplingExtras = null;
        assertEquals("nobody:Hello", text(client.callTool("sample", Map.of())));
        assertEquals(1, sampled.get());
    }

    /**
     * A URL elicitation's handler finds the server's {@code elicitationId} in the request's {@code
     * _meta}, and the server's {@code notifications/elicitation/complete} hands that id to the
     * consumer set (#1926).
     */
    @Test
    void keepsTheElicitationIdForItsCompletion() throws Exception {
        List<Object> asked = new java.util.concurrent.CopyOnWriteArrayList<>();
        java.util.concurrent.BlockingQueue<String> completed =
                new java.util.concurrent.LinkedBlockingQueue<>();
        McpClientAdapter client =
                client(
                        adapter -> {
                            answering(adapter);
                            adapter.setUrlElicitation(
                                    request -> {
                                        asked.add(
                                                request.meta()
                                                        .get(
                                                                McpClientAdapter
                                                                        .LEGACY_ELICITATION_ID));
                                        return Mono.just(
                                                io.modelcontextprotocol.modern.McpSchema
                                                        .ElicitResult.accept(null));
                                    });
                            adapter.setLegacyElicitationComplete(completed::add);
                        });
        host.completeElicitations = true;

        assertEquals("accept", text(client.callTool("visit", Map.of())));

        assertEquals(List.of("e1"), asked);
        assertEquals("e1", completed.poll(WAIT.toSeconds(), TimeUnit.SECONDS));
        assertEquals(List.of("request", "notification", "response"), host.replies.get("visit"));
        // A blank or missing id is ignored.
        host.completion = Map.of("elicitationId", "");
        assertEquals("accept", text(client.callTool("visit", Map.of())));
        host.completion = Map.of();
        assertEquals("accept", text(client.callTool("visit", Map.of())));
        assertEquals(List.of("e1", "e1", "e1"), asked);
        assertTrue(completed.isEmpty());
        assertThrows(IllegalStateException.class, () -> client.setLegacyElicitationComplete(null));
    }

    /** A completion consumer failing ends neither the call nor the session. */
    @Test
    void aFailingCompletionConsumerEndsNothing() {
        List<String> completed = new java.util.concurrent.CopyOnWriteArrayList<>();
        McpClientAdapter failing =
                client(
                        adapter -> {
                            answering(adapter);
                            adapter.setLegacyElicitationComplete(
                                    id -> {
                                        completed.add(id);
                                        throw new IllegalStateException("unexpected");
                                    });
                        });
        host.completeElicitations = true;

        assertEquals("decline", text(failing.callTool("visit", Map.of())));
        assertEquals("decline", text(failing.callTool("visit", Map.of())));
        assertEquals(List.of("e1", "e1"), completed);
    }

    /** A declared capability needs its handler; only the three capabilities can be declared. */
    @Test
    void checksTheDeclaredCapabilities() {
        McpClientAdapter client = new McpClientAdapter(connector, target);
        closing.add(client);
        client.setRequestTimeout(WAIT);
        client.setLegacySessions(true);
        client.setLegacyCapabilities(ALL);
        client.setLegacyRoots(() -> Mono.just(roots("x")));
        client.setLegacySampling(request -> Mono.never());
        client.setFormElicitation(request -> Mono.never());

        assertThrows(IllegalStateException.class, client::start);
        assertFalse(client.isStarted());
        assertTrue(host.capabilities.isEmpty());

        client.setUrlElicitation(request -> Mono.never());
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        client.setLegacyCapabilities(
                                new io.modelcontextprotocol.modern.McpSchema.ClientCapabilities(
                                        Map.of("x", Map.of()), null, null, null, null)));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        client.setLegacyCapabilities(
                                new io.modelcontextprotocol.modern.McpSchema.ClientCapabilities(
                                        null, null, null, null, Map.of("x", Map.of()))));
        client.setLegacyCapabilities(null);
        assertSame(
                io.modelcontextprotocol.modern.McpSchema.ClientCapabilities.NONE,
                client.getLegacyCapabilities());
        client.setLegacyCapabilities(ALL);
        client.start();
        assertEquals(1, host.capabilities.size());
        assertThrows(IllegalStateException.class, () -> client.setLegacyCapabilities(null));
        assertThrows(IllegalStateException.class, () -> client.setLegacyRoots(null));
        assertThrows(IllegalStateException.class, () -> client.setLegacySampling(null));
    }

    /** Declares all three, answered by handlers naming the call's caller. */
    private static void answering(McpClientAdapter adapter) {
        adapter.setLegacyCapabilities(ALL);
        adapter.setLegacyRoots(
                () -> Mono.deferContextual(context -> Mono.just(roots(caller(context)))));
        adapter.setLegacySampling(
                request ->
                        Mono.deferContextual(
                                context ->
                                        Mono.just(
                                                new io.modelcontextprotocol.modern.McpSchema
                                                        .CreateMessageResult(
                                                        io.modelcontextprotocol.modern.McpSchema
                                                                .Role.ASSISTANT,
                                                        new io.modelcontextprotocol.modern.McpSchema
                                                                .TextContent(
                                                                null,
                                                                caller(context)
                                                                        + ":"
                                                                        + text(request),
                                                                null),
                                                        "model",
                                                        null,
                                                        null))));
        adapter.setFormElicitation(
                request ->
                        Mono.deferContextual(
                                context ->
                                        Mono.just(
                                                io.modelcontextprotocol.modern.McpSchema
                                                        .ElicitResult.accept(
                                                        Map.of("region", caller(context))))));
        // Only Alice signs in.
        adapter.setUrlElicitation(
                request ->
                        Mono.deferContextual(
                                context ->
                                        Mono.just(
                                                "alice".equals(caller(context))
                                                        ? io.modelcontextprotocol.modern.McpSchema
                                                                .ElicitResult.accept(null)
                                                        : io.modelcontextprotocol.modern.McpSchema
                                                                .ElicitResult.decline())));
    }

    private McpClientAdapter client(Consumer<McpClientAdapter> set) {
        McpClientAdapter client = new McpClientAdapter(connector, target);
        closing.add(client);
        client.setRequestTimeout(WAIT);
        client.setLegacySessions(true);
        set.accept(client);
        client.start();
        return client;
    }

    private static CompletableFuture<String> call(McpClientAdapter client, String caller) {
        return CompletableFuture.supplyAsync(
                () ->
                        text(
                                client.callTool(
                                        "roots",
                                        Map.of(),
                                        reactor.util.context.Context.of(CALLER, caller))),
                runnable -> Thread.ofVirtual().start(runnable));
    }

    private static reactor.util.context.Context caller(String name) {
        return reactor.util.context.Context.of(CALLER, name);
    }

    private static String caller(reactor.util.context.ContextView context) {
        return context.getOrDefault(CALLER, "nobody");
    }

    private static io.modelcontextprotocol.modern.McpSchema.ListRootsResult roots(String caller) {
        return io.modelcontextprotocol.modern.McpSchema.ListRootsResult.of(
                List.of(
                        new io.modelcontextprotocol.modern.McpSchema.Root(
                                "file:///" + caller, null, null)));
    }

    private static String text(
            io.modelcontextprotocol.modern.McpSchema.CreateMessageRequest request) {
        return ((io.modelcontextprotocol.modern.McpSchema.TextContent)
                        request.messages().getFirst().content())
                .text();
    }

    private static McpServerFeatures.AsyncToolSpecification tool(
            String name,
            BiFunction<McpAsyncServerExchange, McpSchema.CallToolRequest, Mono<String>> call) {
        return McpServerFeatures.AsyncToolSpecification.builder()
                .tool(McpSchema.Tool.builder(name, Map.of("type", "object")).build())
                .callHandler(
                        (exchange, request) ->
                                Mono.defer(() -> call.apply(exchange, request))
                                        .onErrorResume(
                                                error ->
                                                        Mono.just(
                                                                error instanceof McpError mcp
                                                                                && mcp
                                                                                                .getJsonRpcError()
                                                                                        != null
                                                                        ? "refused:"
                                                                                + mcp.getJsonRpcError()
                                                                                        .code()
                                                                        : "refused"))
                                        .map(
                                                text ->
                                                        McpSchema.CallToolResult.builder()
                                                                .addTextContent(text)
                                                                .build()))
                .build();
    }

    /** Roots and sampling are deprecated, still served to legacy clients. */
    @SuppressWarnings("deprecation")
    private static Mono<String> roots(McpAsyncServerExchange exchange) {
        return exchange.listRoots()
                .map(
                        result ->
                                result.roots().stream()
                                        .map(McpSchema.Root::uri)
                                        .collect(Collectors.joining(",")));
    }

    /** Roots and sampling are deprecated, still served to legacy clients. */
    @SuppressWarnings("deprecation")
    private static Mono<String> sample(McpAsyncServerExchange exchange) {
        return exchange.createMessage(
                        McpSchema.CreateMessageRequest.builder(
                                        List.of(
                                                new McpSchema.SamplingMessage(
                                                        McpSchema.Role.USER,
                                                        McpSchema.TextContent.builder("Hello")
                                                                .build())),
                                        10)
                                .build())
                .map(result -> ((McpSchema.TextContent) result.content()).text());
    }

    /**
     * Asks for a sample, and ends the call without waiting for it, once the client's handler runs.
     */
    private Mono<String> fire(McpAsyncServerExchange exchange) {
        return Mono.fromRunnable(() -> sample(exchange).subscribe(null, error -> {}))
                .then(
                        Mono.fromCallable(() -> handling.await(WAIT.toSeconds(), TimeUnit.SECONDS))
                                .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic()))
                .map(handled -> handled ? "fired" : "unhandled");
    }

    private static Mono<String> ask(McpAsyncServerExchange exchange) {
        return exchange.createElicitation(
                        McpSchema.ElicitFormRequest.builder(
                                        "Which region?", Map.of("type", "object"))
                                .build())
                .map(
                        answer ->
                                answer.action().name().toLowerCase(java.util.Locale.ROOT)
                                        + ":"
                                        + (answer.content() == null
                                                ? "none"
                                                : answer.content().get("region")));
    }

    private static Mono<String> visit(McpAsyncServerExchange exchange) {
        return exchange.createElicitation(
                        McpSchema.ElicitUrlRequest.builder(
                                        "Sign in", "https://example.com/sign-in", "e1")
                                .build())
                .map(answer -> answer.action().name().toLowerCase(java.util.Locale.ROOT));
    }

    private static String text(io.modelcontextprotocol.modern.McpSchema.CallToolResult result) {
        return ((io.modelcontextprotocol.modern.McpSchema.TextContent) result.content().getFirst())
                .text();
    }
}
