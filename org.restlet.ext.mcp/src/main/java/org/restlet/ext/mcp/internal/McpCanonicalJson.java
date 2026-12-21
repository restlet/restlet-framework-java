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
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Canonical JSON for comparing and hashing JSON values: object keys sorted by UTF-16 code unit at
 * every depth, arrays in order, no whitespace, as the TypeScript SDK's {@code canonicalJson}.
 * Internal to the MCP extension.
 */
public final class McpCanonicalJson {

    private McpCanonicalJson() {}

    /**
     * The canonical JSON text of a value.
     *
     * @param mapper The mapper writing scalars.
     * @param value A JSON value: maps, lists, strings, numbers, booleans or null.
     * @return The text.
     */
    public static String of(McpJsonMapper mapper, Object value) {
        try {
            return mapper.writeValueAsString(sorted(value));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The value with every object's keys in canonical order. */
    private static Object sorted(Object value) {
        if (value instanceof Map<?, ?> map) {
            // TreeMap on String orders by UTF-16 code unit, as JavaScript's default sort.
            Map<String, Object> copy = new TreeMap<>();
            map.forEach((key, each) -> copy.put(String.valueOf(key), sorted(each)));
            return copy;
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>(list.size());
            list.forEach(each -> copy.add(sorted(each)));
            return copy;
        }
        return value;
    }
}
