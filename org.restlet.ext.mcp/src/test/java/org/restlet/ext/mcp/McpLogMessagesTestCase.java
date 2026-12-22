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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.JsonRpc;
import io.modelcontextprotocol.modern.McpSchema;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Client;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.Server;
import org.restlet.data.CharacterSet;
import org.restlet.data.MediaType;
import org.restlet.data.Protocol;
import org.restlet.ext.mcp.internal.McpLogMessages;
import org.restlet.representation.StringRepresentation;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * The log messages of {@link McpClientAdapter}'s {@code 2026-07-28} requests: the level each
 * request asks for, and the {@code notifications/message} a server sends before a response, handed
 * to the log handler instead of being dropped by the SDK's client.
 */
class McpLogMessagesTestCase {
    private static final Duration WAIT = Duration.ofSeconds(10);
    private static final McpJsonMapper MAPPER = McpJsonDefaults.getMapper();

    private static final String WARNING =
            "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/message\","
                    + "\"params\":{\"level\":\"warning\",\"logger\":\"db\",\"data\":\"slow query\"}}";
    private static final String UNKNOWN_LEVEL =
            "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/message\","
                    + "\"params\":{\"level\":\"loud\",\"data\":\"skipped\"}}";
    private static final String PROGRESS =
            "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\","
                    + "\"params\":{\"progressToken\":\"other\",\"progress\":1}}";
    private static final String ERROR =
            "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/message\","
                    + "\"params\":{\"level\":\"error\",\"data\":{\"rows\":3}}}";

    private final List<AutoCloseable> closing = new ArrayList<>();
    private final List<Map<String, Object>> calls = new CopyOnWriteArrayList<>();
    private Client connector;
    private String target;

    @BeforeEach
    void setUp() throws Exception {
        McpServerAdapter served = new McpServerAdapter();
        McpServerAdapterTestCase.addEcho(served);
        served.start();
        Server server = new Server(new Context(), Protocol.HTTP, 0, new Logging(served));
        server.start();
        closing.add(served::stop);
        closing.add(server::stop);
        target = "http://localhost:" + server.getActualPort() + "/mcp";
        Context context = new Context();
        context.getParameters().set("followRedirects", "false");
        connector = new Client(context, Protocol.HTTP);
        connector.start();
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
     * Each well-formed log message reaches the handler, in order and with the call's context,
     * before the result; the request asked for the level set.
     */
    @Test
    void handsTheLogMessagesOfACallToTheHandler() {
        List<String> seen = new CopyOnWriteArrayList<>();
        McpClientAdapter client =
                start(
                        McpSchema.LoggingLevel.WARNING,
                        params ->
                                Mono.deferContextual(
                                        context -> {
                                            seen.add(
                                                    context.getOrDefault("call", "none")
                                                            + " "
                                                            + params.level()
                                                            + " "
                                                            + params.logger()
                                                            + " "
                                                            + json(params.data()));
                                            return Mono.empty();
                                        }));

        McpSchema.CallToolResult result = call(client);

        assertEquals("done", text(result));
        assertEquals(List.of("c1 WARNING db \"slow query\"", "c1 ERROR null {\"rows\":3}"), seen);
        assertEquals("warning", logLevel(calls.getLast()));
    }

    /** A handler that fails, or throws, leaves the call to complete. */
    @Test
    void aFailingHandlerDoesNotFailTheCall() {
        McpClientAdapter failing = start(null, params -> Mono.error(new IllegalStateException()));
        assertEquals("done", text(call(failing)));

        McpClientAdapter throwing =
                start(
                        null,
                        params -> {
                            throw new IllegalStateException();
                        });
        assertEquals("done", text(call(throwing)));
    }

    /** Without a level or a handler, nothing changes: no level is asked for. */
    @Test
    void asksForNoLevelByDefault() {
        McpClientAdapter client = start(null, null);

        assertEquals("done", text(call(client)));
        assertNull(client.getLogLevel());
        assertNull(client.getLogHandler());
        assertNull(logLevel(calls.getLast()));
    }

    /**
     * A request's own level is kept, and params or a {@code _meta} that are not an object are left
     * as they are.
     */
    @Test
    void keepsTheLevelARequestSets() {
        JsonRpc.JSONRPCRequest own =
                new JsonRpc.JSONRPCRequest(
                        "tools/call",
                        1L,
                        Map.of("_meta", Map.of(McpLogMessages.LOG_LEVEL, "debug")));
        assertSame(own, McpLogMessages.withLevel(own, McpSchema.LoggingLevel.ERROR));

        JsonRpc.JSONRPCRequest array =
                new JsonRpc.JSONRPCRequest("tools/call", 2L, List.of("not", "an", "object"));
        assertSame(array, McpLogMessages.withLevel(array, McpSchema.LoggingLevel.ERROR));

        JsonRpc.JSONRPCRequest text =
                new JsonRpc.JSONRPCRequest("tools/call", 4L, Map.of("_meta", "not an object"));
        assertSame(text, McpLogMessages.withLevel(text, McpSchema.LoggingLevel.ERROR));

        JsonRpc.JSONRPCRequest none = new JsonRpc.JSONRPCRequest("tools/list", 3L);
        assertSame(none, McpLogMessages.withLevel(none, null));
        Object params = McpLogMessages.withLevel(none, McpSchema.LoggingLevel.ERROR).params();
        assertEquals(Map.of("_meta", Map.of(McpLogMessages.LOG_LEVEL, "error")), params);
    }

    /** Without a handler, the messages pass on, log messages included. */
    @Test
    void passesEveryMessageOnWithoutAHandler() throws Exception {
        JsonRpc.JSONRPCMessage log = JsonRpc.deserializeMessage(MAPPER, WARNING);
        Flux<JsonRpc.JSONRPCMessage> messages = Flux.just(log);

        assertSame(messages, McpLogMessages.deliver(messages, MAPPER, null));
        assertEquals(
                List.of(),
                McpLogMessages.deliver(messages, MAPPER, params -> Mono.empty())
                        .collectList()
                        .block(WAIT));
    }

    /** A log message without params, or with an unknown level, never reaches the handler. */
    @Test
    void skipsMalformedLogMessages() throws Exception {
        List<JsonRpc.JSONRPCMessage> messages = new ArrayList<>();
        for (String message :
                List.of(
                        "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/message\"}",
                        UNKNOWN_LEVEL,
                        WARNING)) {
            messages.add(JsonRpc.deserializeMessage(MAPPER, message));
        }
        List<McpSchema.LoggingMessageParams> seen = new CopyOnWriteArrayList<>();

        McpLogMessages.deliver(
                        Flux.fromIterable(messages),
                        MAPPER,
                        params -> {
                            seen.add(params);
                            return Mono.empty();
                        })
                .collectList()
                .block(WAIT);

        assertEquals(1, seen.size());
        assertEquals(McpSchema.LoggingLevel.WARNING, seen.getFirst().level());
    }

    /** A started modern client with these log settings, before which they can still be set. */
    private McpClientAdapter start(
            McpSchema.LoggingLevel level,
            Function<McpSchema.LoggingMessageParams, Mono<Void>> handler) {
        McpClientAdapter client = new McpClientAdapter(connector, target);
        client.setRequestTimeout(WAIT);
        client.setProtocolVersion(McpProtocol.MODERN_VERSION);
        client.setLogLevel(level);
        client.setLogHandler(handler);
        closing.add(client);
        client.start();
        assertSame(handler, client.getLogHandler());
        return client;
    }

    private static McpSchema.CallToolResult call(McpClientAdapter client) {
        return client.getModernClient()
                .tool("echo")
                .arguments(Map.of("text", "hi"))
                .call()
                .contextWrite(reactor.util.context.Context.of("call", "c1"))
                .block(WAIT);
    }

    private static String json(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String text(McpSchema.CallToolResult result) {
        return ((McpSchema.TextContent) result.content().getFirst()).text();
    }

    @SuppressWarnings("unchecked")
    private static Object logLevel(Map<String, Object> call) {
        Map<String, Object> params = (Map<String, Object>) call.get("params");
        Map<String, Object> meta = (Map<String, Object>) params.get("_meta");
        return meta == null ? null : meta.get(McpLogMessages.LOG_LEVEL);
    }

    /**
     * Answers {@code tools/call} with log messages, an unknown level and another request's progress
     * among them, before the result; passes the other requests to the server.
     */
    private final class Logging extends Restlet {
        private final Restlet next;

        private Logging(Restlet next) {
            this.next = next;
        }

        @Override
        @SuppressWarnings("unchecked")
        public void handle(Request request, Response response) {
            if (!"tools/call".equals(request.getHeaders().getFirstValue("Mcp-Method", true))) {
                next.handle(request, response);
                return;
            }
            Map<String, Object> call;
            try {
                call = MAPPER.readValue(request.getEntityAsText(), Map.class);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            calls.add(call);
            String result =
                    "{\"jsonrpc\":\"2.0\",\"id\":"
                            + json(call.get("id"))
                            + ",\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"done\"}]}}";
            StringBuilder body = new StringBuilder();
            for (String message : List.of(WARNING, UNKNOWN_LEVEL, PROGRESS, ERROR, result)) {
                body.append("data: ").append(message).append("\n\n");
            }
            response.setEntity(
                    new StringRepresentation(
                            body.toString(),
                            MediaType.TEXT_EVENT_STREAM,
                            null,
                            CharacterSet.UTF_8));
        }
    }
}
