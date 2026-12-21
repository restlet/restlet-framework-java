/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp;

import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * An event type of the MCP Events extension, as {@code events/list} describes it. Experimental.
 *
 * @param name The event name, such as {@code incident.created}; the {@code Mcp-Name} header of the
 *     events methods mirrors it.
 * @param description What the event is, or null.
 * @param inputSchema The JSON Schema of the subscription arguments; {@code {"type":"object"}} when
 *     null.
 * @param payloadSchema The JSON Schema of the events' {@code data}; {@code {"type":"object"}} when
 *     null.
 * @param delivery The delivery modes the type offers, at least one. {@code events/list} leaves out
 *     webhook for a caller without a principal, since webhook subscriptions need one.
 * @param meta The {@code _meta} of the descriptor, or null.
 * @param filter How the {@link McpEventBuffer} matches and shapes an emitted event per
 *     subscription, or null to give every subscription every event as emitted. Other sources apply
 *     the arguments themselves.
 */
public record McpEventType(
        String name,
        String description,
        Map<String, Object> inputSchema,
        Map<String, Object> payloadSchema,
        Set<McpEventMode> delivery,
        Map<String, Object> meta,
        McpEventFilter filter) {

    private static final Map<String, Object> OBJECT = Map.of("type", "object");

    /**
     * Creates an event type.
     *
     * @throws IllegalArgumentException If the name is blank, or the delivery modes are empty.
     */
    public McpEventType {
        Objects.requireNonNull(name, "name");
        if (delivery == null) {
            delivery = EnumSet.allOf(McpEventMode.class);
        }
        if (name.isBlank()) {
            throw new IllegalArgumentException("An MCP event name must not be blank");
        }
        if (delivery.isEmpty()) {
            throw new IllegalArgumentException("An MCP event type needs a delivery mode");
        }
        inputSchema = copy(inputSchema == null ? OBJECT : inputSchema);
        payloadSchema = copy(payloadSchema == null ? OBJECT : payloadSchema);
        delivery = Collections.unmodifiableSet(EnumSet.copyOf(delivery));
        meta = meta == null ? null : copy(meta);
    }

    /**
     * Creates an event type without {@code _meta} or filter.
     *
     * @param name The event name.
     * @param description What the event is, or null.
     * @param inputSchema The JSON Schema of the subscription arguments, or null.
     * @param payloadSchema The JSON Schema of the events' data, or null.
     * @param delivery The delivery modes, at least one, or null for all of them.
     * @return The event type.
     */
    public static McpEventType of(
            String name,
            String description,
            Map<String, ?> inputSchema,
            Map<String, ?> payloadSchema,
            Set<McpEventMode> delivery) {
        return new McpEventType(
                name, description, map(inputSchema), map(payloadSchema), delivery, null, null);
    }

    /**
     * Creates an event type offering every delivery mode, without schemas.
     *
     * @param name The event name.
     * @param description What the event is, or null.
     * @return The event type.
     */
    public static McpEventType of(String name, String description) {
        return of(name, description, null, null, EnumSet.allOf(McpEventMode.class));
    }

    /**
     * Returns this type with a descriptor {@code _meta}.
     *
     * @param value The {@code _meta}, or null.
     * @return A copy of this type.
     */
    public McpEventType withMeta(Map<String, ?> value) {
        return new McpEventType(
                name, description, inputSchema, payloadSchema, delivery, map(value), filter);
    }

    /**
     * Returns this type with the filter the {@link McpEventBuffer} applies per subscription.
     *
     * @param value The filter, or null.
     * @return A copy of this type.
     */
    public McpEventType withFilter(McpEventFilter value) {
        return new McpEventType(
                name, description, inputSchema, payloadSchema, delivery, meta, value);
    }

    /**
     * Returns this type with other delivery modes.
     *
     * @param value The modes, at least one.
     * @return A copy of this type.
     */
    public McpEventType withDelivery(Set<McpEventMode> value) {
        return new McpEventType(name, description, inputSchema, payloadSchema, value, meta, filter);
    }

    /**
     * Whether this type offers a delivery mode.
     *
     * @param mode The mode.
     * @return True if offered.
     */
    public boolean offers(McpEventMode mode) {
        return delivery.contains(mode);
    }

    /**
     * Whether another type describes the same event as this one on the wire: same name,
     * description, schemas, delivery modes and {@code _meta}. The filter isn't compared.
     *
     * @param other The other type.
     * @return True when clients see no difference.
     */
    public boolean sameDescriptor(McpEventType other) {
        return other != null
                && name.equals(other.name)
                && Objects.equals(description, other.description)
                && inputSchema.equals(other.inputSchema)
                && payloadSchema.equals(other.payloadSchema)
                && delivery.equals(other.delivery)
                && Objects.equals(meta, other.meta);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Map<String, ?> value) {
        return (Map<String, Object>) value;
    }

    private static Map<String, Object> copy(Map<String, ?> value) {
        return Collections.unmodifiableMap(new LinkedHashMap<>(value));
    }
}
