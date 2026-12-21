/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * Who reads events, and how, for an {@link McpEventSource}, an {@link McpEventFilter} or an {@link
 * McpEvents#setAuthorizer authorizer}. Experimental.
 *
 * @param mode The delivery mode the events are read for.
 * @param principal The authenticated subject, as {@link McpEvents#setPrincipalResolver} resolves
 *     it, or null when unauthenticated.
 * @param notBefore The oldest event time the client wants replayed, from its {@code maxAgeMs}, or
 *     null for no bound. A source that can seek by time should start there; the adapter drops older
 *     events anyway and marks the page truncated.
 * @param request The request reading them, or null when a webhook subscription is served in the
 *     background.
 */
public record McpEventContext(
        McpEventMode mode, String principal, Instant notBefore, McpRequestContext request) {

    /** Creates a context. */
    public McpEventContext {
        Objects.requireNonNull(mode, "mode");
    }

    /**
     * The request reading the events.
     *
     * @return The request, or empty in the background.
     */
    public Optional<McpRequestContext> requestContext() {
        return Optional.ofNullable(request);
    }
}
