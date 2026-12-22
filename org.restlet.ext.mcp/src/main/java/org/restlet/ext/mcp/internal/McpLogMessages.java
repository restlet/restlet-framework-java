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
import io.modelcontextprotocol.modern.JsonRpc;
import io.modelcontextprotocol.modern.McpSchema;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * The log messages of MCP {@code 2026-07-28} requests: the level a client asks for, in the {@code
 * _meta} of each request, and the {@code notifications/message} a server sends on a request's
 * stream before its response, which the SDK's client drops.
 */
public final class McpLogMessages {
    private static final Logger LOGGER = Logger.getLogger(McpLogMessages.class.getName());

    /**
     * The {@code _meta} key of the log level a request asks for. MCP 2026-07-28 deprecates it, as
     * the SDK's {@code LOG_LEVEL} does, but servers still honor it.
     */
    public static final String LOG_LEVEL = "io.modelcontextprotocol/logLevel";

    private static final String META = "_meta";

    private McpLogMessages() {}

    /**
     * The request with the log level in its {@code _meta}, unless it has one already, such as one
     * its caller set, or its params or its {@code _meta} are not an object.
     *
     * @param rpc The request.
     * @param level The level, or null for none.
     * @return The request, or a copy with the level.
     */
    public static JsonRpc.JSONRPCRequest withLevel(
            JsonRpc.JSONRPCRequest rpc, McpSchema.LoggingLevel level) {
        if (level == null || (rpc.params() != null && !(rpc.params() instanceof Map<?, ?>))) {
            return rpc;
        }
        Map<String, Object> params = copy(rpc.params());
        Object given = params.get(META);
        if (given != null && !(given instanceof Map<?, ?>)) {
            return rpc;
        }
        Map<String, Object> meta = copy(given);
        if (meta.containsKey(LOG_LEVEL)) {
            return rpc;
        }
        meta.put(LOG_LEVEL, level.name().toLowerCase(Locale.ROOT));
        params.put(META, meta);
        return new JsonRpc.JSONRPCRequest(rpc.jsonrpc(), rpc.method(), rpc.id(), params);
    }

    /** A modifiable copy of a JSON object, empty for anything else. */
    private static Map<String, Object> copy(Object value) {
        Map<String, Object> copy = new LinkedHashMap<>();
        if (value instanceof Map<?, ?> map) {
            map.forEach((key, entry) -> copy.put(String.valueOf(key), entry));
        }
        return copy;
    }

    /**
     * Hands each {@code notifications/message} of an exchange to the handler, in order, and passes
     * on the other messages. The handler's {@link Mono} is subscribed with the exchange's Reactor
     * context, and the next message waits for it to complete. A malformed message is skipped, and a
     * handler that fails is logged: neither fails the exchange.
     *
     * @param messages The messages of an exchange.
     * @param mapper The JSON mapper.
     * @param handler The handler, or null to pass every message on.
     * @return The messages, the log messages taken out when there is a handler.
     */
    public static Flux<JsonRpc.JSONRPCMessage> deliver(
            Flux<JsonRpc.JSONRPCMessage> messages,
            McpJsonMapper mapper,
            Function<McpSchema.LoggingMessageParams, Mono<Void>> handler) {
        if (handler == null) {
            return messages;
        }
        // A prefetch of one: while the handler runs, the next messages wait in the transport's
        // bounded queue rather than in another one here.
        return messages.concatMap(message -> deliver(message, mapper, handler), 1);
    }

    private static Mono<JsonRpc.JSONRPCMessage> deliver(
            JsonRpc.JSONRPCMessage message,
            McpJsonMapper mapper,
            Function<McpSchema.LoggingMessageParams, Mono<Void>> handler) {
        if (!(message instanceof JsonRpc.JSONRPCNotification notification)
                || !McpSchema.METHOD_NOTIFICATION_MESSAGE.equals(notification.method())) {
            return Mono.just(message);
        }
        McpSchema.LoggingMessageParams params;
        try {
            params =
                    mapper.convertValue(
                            notification.params(), McpSchema.LoggingMessageParams.class);
        } catch (RuntimeException e) {
            LOGGER.log(Level.FINE, "Ignoring a malformed MCP log message", e);
            return Mono.empty();
        }
        if (params == null) {
            LOGGER.fine("Ignoring an MCP log message without params");
            return Mono.empty();
        }
        return Mono.defer(() -> handler.apply(params))
                .onErrorResume(
                        e -> {
                            LOGGER.log(Level.WARNING, "MCP log handler failed", e);
                            return Mono.empty();
                        })
                .then(Mono.empty());
    }
}
