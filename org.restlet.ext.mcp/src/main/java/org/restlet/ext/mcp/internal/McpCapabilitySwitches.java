/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp.internal;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.modern.JsonRpc;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.McpSchema.SubscriptionFilter;
import io.modelcontextprotocol.modern.server.SubscriptionRestriction;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import reactor.core.publisher.Mono;

/**
 * What an adapter advertises and honours once the application turned resource subscriptions or list
 * changes off. The SDK advertises {@code listChanged} on every primitive it serves and a {@code
 * subscribe} flag, even false, on resources, as soon as it serves {@code subscriptions/listen}: the
 * {@code server/discover} result is narrowed after it, so that a feature turned off is left out
 * rather than advertised as {@code false}. Internal to the MCP extension.
 *
 * @param resourceSubscriptions Whether the adapter serves resource subscriptions.
 * @param listChanges Whether the adapter serves tools, resources and prompts list changes.
 */
public record McpCapabilitySwitches(boolean resourceSubscriptions, boolean listChanges) {
    private static final TypeRef<Map<String, Object>> MAP = new TypeRef<>() {};

    /** The primitives whose capability carries {@code listChanged}. */
    private static final Set<String> LISTED = Set.of("tools", "resources", "prompts");

    /** The list-changed subscription fields. */
    private static final Set<String> LIST_CHANGED_FIELDS =
            Set.of(
                    SubscriptionFilter.TOOLS_LIST_CHANGED,
                    SubscriptionFilter.RESOURCES_LIST_CHANGED,
                    SubscriptionFilter.PROMPTS_LIST_CHANGED);

    /** Whether everything the SDK advertises is served, so nothing needs narrowing. */
    private boolean isDefault() {
        return resourceSubscriptions && listChanges;
    }

    /**
     * Narrows the response to a request: the {@code capabilities} of a {@code server/discover}
     * result lose {@code resources.subscribe} without resource subscriptions, and {@code
     * listChanged} without list changes. Any other response is returned as it is.
     *
     * @param request The request.
     * @param response The SDK's response, or null.
     * @param mapper The JSON mapper.
     * @return The response to send.
     */
    public JsonRpc.JSONRPCResponse discovered(
            JsonRpc.JSONRPCMessage request,
            JsonRpc.JSONRPCResponse response,
            McpJsonMapper mapper) {
        if (isDefault()
                || response == null
                || response.result() == null
                || !(request instanceof JsonRpc.JSONRPCRequest rpc)
                || !McpSchema.METHOD_SERVER_DISCOVER.equals(rpc.method())) {
            return response;
        }
        Map<String, Object> result =
                new LinkedHashMap<>(mapper.convertValue(response.result(), MAP));
        if (!(result.get("capabilities") instanceof Map<?, ?> advertised)) {
            return response;
        }
        Map<String, Object> capabilities = new LinkedHashMap<>();
        advertised.forEach(
                (name, value) -> capabilities.put(String.valueOf(name), narrowed(name, value)));
        result.put("capabilities", capabilities);
        return JsonRpc.JSONRPCResponse.result(response.id(), result);
    }

    /** The capability of a primitive without the flags of what is off. */
    private Object narrowed(Object name, Object value) {
        if (!LISTED.contains(name) || !(value instanceof Map<?, ?> flags)) {
            return value;
        }
        Map<Object, Object> kept = new LinkedHashMap<>(flags);
        if (!listChanges) {
            kept.remove("listChanged");
        }
        if (!resourceSubscriptions && "resources".equals(name)) {
            kept.remove("subscribe");
        }
        return kept;
    }

    /**
     * The restriction of {@code subscriptions/listen}: without list changes, the list-changed
     * fields are never honoured, and the application's restriction, if any, then narrows what
     * remains. The SDK skips a restriction when it honours nothing, and so does this one once the
     * list-changed fields are left out.
     *
     * @param restriction The application's restriction, or null.
     * @return The restriction to give the SDK, or null for none.
     */
    public SubscriptionRestriction restriction(SubscriptionRestriction restriction) {
        if (listChanges) {
            return restriction;
        }
        return (ctx, requested, honoured) -> {
            SubscriptionFilter remaining = withoutListChanges(honoured);
            if (remaining.isEmpty() || restriction == null) {
                return Mono.just(remaining);
            }
            // Stripped again: the SDK keeps what the restriction returns of its own honoured
            // fields, list-changed ones included.
            return Mono.defer(() -> restriction.restrict(ctx, requested, remaining))
                    .map(McpCapabilitySwitches::withoutListChanges);
        };
    }

    /** The filter without the list-changed fields. */
    private static SubscriptionFilter withoutListChanges(SubscriptionFilter filter) {
        Map<String, Object> kept = new LinkedHashMap<>(filter.fields());
        kept.keySet().removeAll(LIST_CHANGED_FIELDS);
        return SubscriptionFilter.of(kept);
    }
}
