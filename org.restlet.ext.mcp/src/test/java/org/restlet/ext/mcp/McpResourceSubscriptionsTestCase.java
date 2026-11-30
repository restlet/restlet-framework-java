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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.representation.StringRepresentation;
import reactor.core.publisher.Mono;

/** Whether an adapter advertises and serves resource subscriptions. */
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

    /** An application turning them off advertises resources without subscribe. */
    @Test
    void notAdvertisedWhenTurnedOff() throws Exception {
        McpServerAdapter adapter = adapter();
        adapter.setResourceSubscriptions(false);
        adapter.start();

        Map<?, ?> resources = resources(adapter);
        assertNotNull(resources, "resources are still advertised");
        assertNotEquals(Boolean.TRUE, resources.get("subscribe"), resources.toString());
    }

    /** The setting can't change once the adapter runs. */
    @Test
    void fixedOnceStarted() throws Exception {
        McpServerAdapter adapter = adapter();
        adapter.start();

        assertThrows(IllegalStateException.class, () -> adapter.setResourceSubscriptions(false));
    }

    private McpServerAdapter adapter() {
        McpServerAdapter adapter = new McpServerAdapter();
        adapter.getResources()
                .add(
                        new McpResource(
                                McpSchema.Resource.builder("test://one", "one").build(),
                                McpAsyncResource.of(
                                        (ctx, request) ->
                                                Mono.error(new IllegalStateException()))));
        adapters.add(adapter);
        return adapter;
    }

    private static Map<?, ?> resources(McpServerAdapter adapter) throws Exception {
        Map<String, Object> discover = result(call(adapter, "server/discover", Map.of(), null));
        return (Map<?, ?>) ((Map<?, ?>) discover.get("capabilities")).get("resources");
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
