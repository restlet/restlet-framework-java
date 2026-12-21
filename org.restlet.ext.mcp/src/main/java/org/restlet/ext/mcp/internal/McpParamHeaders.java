/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp.internal;

import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.McpHttp.Headers;
import io.modelcontextprotocol.modern.McpSchema.ErrorCodes;
import io.modelcontextprotocol.modern.McpSchema.Tool;
import io.modelcontextprotocol.modern.ToolParamHeaderAnnotations;
import io.modelcontextprotocol.modern.ToolParamHeaderAnnotations.Annotation;
import io.modelcontextprotocol.modern.ToolParamHeaderAnnotations.InvalidAnnotation;
import io.modelcontextprotocol.modern.ToolParamHeaderAnnotations.Type;
import io.modelcontextprotocol.modern.server.McpHeader;
import io.modelcontextprotocol.modern.server.McpHeaders;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Checks the {@code Mcp-Param-{Name}} headers of a request against the arguments its input schema
 * annotates with {@code x-mcp-header}, by the Streamable HTTP transport's server validation rules,
 * as the SDK's tools feature checks a {@code tools/call}: for requests outside the core
 * specification whose arguments carry the same annotations, such as the {@code events/*} requests
 * of the MCP Events extension (SEP-3415). The SDK keeps its own validator package-private.
 */
public final class McpParamHeaders {
    private static final Logger LOGGER = Logger.getLogger(McpParamHeaders.class.getName());

    private static final Pattern DECIMAL = Pattern.compile("-?\\d+(\\.\\d+)?");

    private McpParamHeaders() {}

    /**
     * The first {@code Mcp-Param-*} header that doesn't mirror its argument. Annotations that
     * violate the transport's constraints are logged and not enforced, as compliant clients leave
     * such a schema out of their listing; headers no annotation declares are ignored.
     *
     * @param subject What the schema describes, for the log, such as {@code event
     *     incident.created}.
     * @param inputSchema The JSON Schema of the arguments.
     * @param arguments The arguments of the request, empty when it has none.
     * @param headers What the transport context holds under {@link
     *     McpHeaders#TRANSPORT_CONTEXT_KEY}: the request's {@link McpHeaders}, or {@link
     *     McpHeaders#NOT_MIRRORED} over a transport without headers, which skips the check.
     * @return The problem, naming the header and the argument but never their values, or null when
     *     every annotated header agrees with its argument.
     * @throws McpException An internal error when the schema annotates arguments but the transport
     *     gave no headers, so that a transport forgetting them can't silently disable the check.
     */
    public static String mismatch(
            String subject,
            Map<String, Object> inputSchema,
            Map<String, Object> arguments,
            Object headers) {
        if (headers == McpHeaders.NOT_MIRRORED) {
            return null;
        }
        // Parsed on every request, as the SDK does for tools: cheap next to the request.
        ToolParamHeaderAnnotations annotations =
                ToolParamHeaderAnnotations.parse(Tool.builder("schema", inputSchema).build());
        if (!annotations.isValid() && LOGGER.isLoggable(Level.WARNING)) {
            LOGGER.warning(
                    "The MCP "
                            + subject
                            + " has invalid "
                            + ToolParamHeaderAnnotations.KEYWORD
                            + " annotations, which are not enforced: "
                            + annotations.invalid().stream()
                                    .map(InvalidAnnotation::describe)
                                    .collect(Collectors.joining("; ")));
        }
        if (annotations.valid().isEmpty()) {
            return null;
        }
        if (!(headers instanceof McpHeaders mcpHeaders)) {
            LOGGER.warning(
                    () ->
                            "Cannot validate the Mcp-Param headers of the MCP "
                                    + subject
                                    + ": the transport context has no McpHeaders");
            throw new McpException(ErrorCodes.INTERNAL_ERROR, "Internal error");
        }
        for (Annotation annotation : annotations.valid()) {
            String problem = check(annotation, resolve(arguments, annotation.path()), mcpHeaders);
            if (problem != null) {
                return problem;
            }
        }
        return null;
    }

    /** Null when the header agrees with the argument. */
    private static String check(Annotation annotation, Object argument, McpHeaders headers) {
        McpHeader header = headers.param(annotation.name());
        boolean present = header != null;
        String name = Headers.MCP_PARAM_PREFIX + annotation.name();
        String mismatch = name + " header does not match argument '" + annotation.argument() + "'";
        if (argument == null) {
            return present
                    ? name
                            + " header present but argument '"
                            + annotation.argument()
                            + "' is absent"
                    : null;
        }
        if (argument instanceof Map<?, ?> || argument instanceof List<?>) {
            // Can't be mirrored: a header is a mismatch, and without one the input schema
            // validation reports the wrong type.
            return present ? mismatch : null;
        }
        if (!present) {
            return "Missing required header: " + name;
        }
        if (header.isMalformed()) {
            return name + " header is malformed";
        }
        return matches(annotation.type(), argument, header.value()) ? null : mismatch;
    }

    private static Object resolve(Map<String, Object> arguments, List<String> path) {
        Object value = arguments;
        for (String key : path) {
            if (!(value instanceof Map<?, ?> object)) {
                return null;
            }
            value = object.get(key);
        }
        return value;
    }

    /** Integers compare numerically, so that 42, 42.0 and 4.2e1 agree. */
    private static boolean matches(Type type, Object argument, String header) {
        if (type == Type.INTEGER && argument instanceof Number number) {
            BigDecimal value = decimal(number);
            return value != null
                    && DECIMAL.matcher(header).matches()
                    && value.compareTo(new BigDecimal(header)) == 0;
        }
        return String.valueOf(argument).equals(header);
    }

    /** Null for NaN and infinities. */
    private static BigDecimal decimal(Number number) {
        if (number instanceof BigDecimal decimal) {
            return decimal;
        }
        if (number instanceof BigInteger integer) {
            return new BigDecimal(integer);
        }
        if (number instanceof Double || number instanceof Float) {
            double value = number.doubleValue();
            return Double.isFinite(value) ? BigDecimal.valueOf(value) : null;
        }
        return BigDecimal.valueOf(number.longValue());
    }
}
