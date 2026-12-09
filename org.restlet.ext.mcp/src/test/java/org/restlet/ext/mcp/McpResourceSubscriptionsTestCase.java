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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.McpSchema.MetaKeys;
import io.modelcontextprotocol.modern.server.feature.McpAsyncResource;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.representation.StringRepresentation;
import reactor.core.publisher.Mono;

/** Whether an adapter advertises and serves resource subscriptions and list changes. */
class McpResourceSubscriptionsTestCase {
    private static final McpJsonMapper MAPPER = McpJsonDefaults.getMapper();
    private static final String MODERN = McpProtocol.MODERN_VERSION;

    private final List<McpServerAdapter> adapters = new ArrayList<>();

    @AfterEach
    void cleanup() throws Exception {
        for (McpServerAdapter adapter : adapters) {
            adapter.stop();
        }
    }

    /** Resource subscriptions are advertised by default. */
    @Test
    void advertisedByDefault() throws Exception {
        McpServerAdapter adapter = adapter();
        adapter.start();

        assertEquals(Boolean.TRUE, resources(adapter).get("subscribe"));
    }

    /**
     * An application turning them off advertises resources without subscribe, rather than with
     * {@code subscribe: false}, still with their list changes.
     */
    @Test
    void notAdvertisedWhenTurnedOff() throws Exception {
        McpServerAdapter adapter = adapter();
        adapter.setResourceSubscriptions(false);
        adapter.start();

        assertEquals(Map.of("listChanged", true), resources(adapter));
    }

    /** List changes are advertised on tools, resources and prompts by default. */
    @Test
    void listChangesAdvertisedByDefault() throws Exception {
        McpServerAdapter adapter = adapter();
        adapter.start();

        Map<?, ?> capabilities = capabilities(adapter);
        assertEquals(Map.of("listChanged", true), capabilities.get("tools"));
        assertEquals(Map.of("subscribe", true, "listChanged", true), capabilities.get("resources"));
        assertEquals(Map.of("listChanged", true), capabilities.get("prompts"));
    }

    /** An application turning list changes off advertises no listChanged at all. */
    @Test
    void listChangesNotAdvertisedWhenTurnedOff() throws Exception {
        McpServerAdapter adapter = adapter();
        adapter.setListChanges(false);
        adapter.start();

        Map<?, ?> capabilities = capabilities(adapter);
        assertEquals(Map.of(), capabilities.get("tools"));
        assertEquals(Map.of("subscribe", true), capabilities.get("resources"));
        assertEquals(Map.of(), capabilities.get("prompts"));
    }

    /**
     * With both off, the primitives are still advertised, without flags, and interceptors see the
     * narrowed result.
     */
    @Test
    void bothOffLeaveThePrimitivesBare() throws Exception {
        McpServerAdapter adapter = adapter();
        var seen = new AtomicReference<Object>();
        adapter.getInterceptors()
                .add(
                        (message, context, chain) ->
                                chain.proceed(message, context)
                                        .doOnNext(response -> seen.set(response.result())));
        adapter.setResourceSubscriptions(false);
        adapter.setListChanges(false);
        adapter.start();

        Map<?, ?> capabilities = capabilities(adapter);
        assertEquals(Map.of(), capabilities.get("tools"));
        assertEquals(Map.of(), capabilities.get("resources"));
        assertEquals(Map.of(), capabilities.get("prompts"));
        assertEquals(
                Map.of("tools", Map.of(), "resources", Map.of(), "prompts", Map.of()),
                ((Map<?, ?>) seen.get()).get("capabilities"));
    }

    /** A legacy initialize advertises what it always did, whatever the settings. */
    @Test
    void legacyInitializeUnchanged() throws Exception {
        McpServerAdapter adapter = adapter();
        adapter.setResourceSubscriptions(false);
        adapter.setListChanges(false);
        adapter.start();

        Response response =
                adapter.handle(
                        McpServerAdapterTestCase.request(
                                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\","
                                        + "\"params\":{\"protocolVersion\":\"2025-11-25\","
                                        + "\"capabilities\":{},"
                                        + "\"clientInfo\":{\"name\":\"test\",\"version\":\"1\"}}}"));
        assertEquals(
                Map.of(
                        "tools", Map.of("listChanged", false),
                        "resources", Map.of("subscribe", false, "listChanged", false),
                        "prompts", Map.of("listChanged", false)),
                ((Map<?, ?>) result(response)).get("capabilities"));
    }

    /** The settings can't change once the adapter runs. */
    @Test
    void fixedOnceStarted() throws Exception {
        McpServerAdapter adapter = adapter();
        adapter.start();

        assertThrows(IllegalStateException.class, () -> adapter.setResourceSubscriptions(false));
        assertThrows(IllegalStateException.class, () -> adapter.setListChanges(false));
        assertTrue(adapter.isResourceSubscriptions());
        assertTrue(adapter.isListChanges());
    }

    private McpServerAdapter adapter() {
        McpServerAdapter adapter = new McpServerAdapter();
        McpServerAdapterTestCase.addEcho(adapter);
        adapter.getResources()
                .add(
                        new McpResource(
                                McpSchema.Resource.builder("test://one", "one").build(),
                                McpAsyncResource.of(
                                        (ctx, request) ->
                                                Mono.error(new IllegalStateException()))));
        adapter.getPrompts().add(McpTestFeatures.prompt("greet", "greeting", "hello"));
        adapters.add(adapter);
        return adapter;
    }

    private static Map<?, ?> capabilities(McpServerAdapter adapter) throws Exception {
        Map<String, Object> discover = result(call(adapter, "server/discover", Map.of(), null));
        return (Map<?, ?>) discover.get("capabilities");
    }

    private static Map<?, ?> resources(McpServerAdapter adapter) throws Exception {
        return (Map<?, ?>) capabilities(adapter).get("resources");
    }

    private static Response call(
            McpServerAdapter adapter, String method, Map<String, Object> params, String name) {
        return adapter.handle(modern(method, params, name));
    }

    private static Request modern(String method, Map<String, Object> params, String name) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put(MetaKeys.PROTOCOL_VERSION, MODERN);
        meta.put(MetaKeys.CLIENT_CAPABILITIES, Map.of());
        Map<String, Object> withMeta = new LinkedHashMap<>(params);
        withMeta.put("_meta", meta);
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("jsonrpc", "2.0");
        envelope.put("id", 1);
        envelope.put("method", method);
        envelope.put("params", withMeta);
        String body;
        try {
            body = MAPPER.writeValueAsString(envelope);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
        Request request =
                new Request(
                        Method.POST,
                        "http://localhost/mcp",
                        new StringRepresentation(body, MediaType.APPLICATION_JSON));
        request.getHeaders().set(McpProtocol.VERSION_HEADER, MODERN);
        request.getHeaders().set("Accept", "application/json, text/event-stream");
        request.getHeaders().set("Mcp-Method", method);
        if (name != null) {
            request.getHeaders().set("Mcp-Name", name);
        }
        return request;
    }

    private static Map<String, Object> envelope(Response response) throws Exception {
        var bytes = new ByteArrayOutputStream();
        if (response.getEntity() != null) {
            response.getEntity().write(bytes);
        }
        return MAPPER.readValue(
                bytes.toString(StandardCharsets.UTF_8), new TypeRef<Map<String, Object>>() {});
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> result(Response response) throws Exception {
        Map<String, Object> envelope = envelope(response);
        assertTrue(envelope.containsKey("result"), envelope.toString());
        return (Map<String, Object>) envelope.get("result");
    }
}
