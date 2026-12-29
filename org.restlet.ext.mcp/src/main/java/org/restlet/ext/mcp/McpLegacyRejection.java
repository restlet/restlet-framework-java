/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp;

/**
 * A legacy server's failed answer to a message sent with a session id, such as a request, a
 * notification or a reply to the server's request: its HTTP error status, other than {@code 404},
 * and the JSON-RPC error its body held, if any. {@link
 * McpClientAdapter#setLegacySessionExpiry(java.util.function.Predicate)} tells from it whether the
 * server reported that session unknown or expired.
 *
 * <p><b>Legacy only.</b> MCP 2026-07-28 removed sessions: this type goes away with the legacy edge.
 *
 * @param status The HTTP error status ({@code 4xx} or {@code 5xx}), not {@code 404}.
 * @param code The JSON-RPC error code of a JSON body holding an error response, or null.
 * @param message The JSON-RPC error message of that body, or null.
 * @see McpClientAdapter#setLegacySessionExpiry(java.util.function.Predicate)
 */
public record McpLegacyRejection(int status, Integer code, String message) {}
