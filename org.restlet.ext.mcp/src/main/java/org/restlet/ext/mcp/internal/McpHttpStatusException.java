/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp.internal;

import java.util.Set;
import org.restlet.data.Status;
import org.restlet.util.UnexpectedResponseException;

/**
 * An MCP HTTP exchange answered without a JSON-RPC response to its request, with the HTTP status
 * code it got. A dual-era client tells a legacy server by a {@code 4xx} of this kind that refuses
 * the request itself, as {@link #isUnsupportedRequest()} tells. As an {@link
 * UnexpectedResponseException}, a {@link org.restlet.util.ReconnectPolicy} doesn't retry a {@code
 * 4xx} other than 408 and 429 by default.
 */
public final class McpHttpStatusException extends UnexpectedResponseException {
    private static final long serialVersionUID = 1L;

    /**
     * The statuses a server answers a method or a message shape it doesn't know with: 400, 404,
     * 405, 406 and 415.
     */
    private static final Set<Integer> UNSUPPORTED_REQUEST = Set.of(400, 404, 405, 406, 415);

    private final int status;

    /**
     * @param message The message.
     * @param status The HTTP status code.
     * @param cause The cause, or null.
     */
    public McpHttpStatusException(String message, int status, Throwable cause) {
        super(message, Status.valueOf(status), null, cause);
        this.status = status;
    }

    /**
     * The HTTP status code.
     *
     * @return The code.
     */
    public int getStatusCode() {
        return status;
    }

    /**
     * Whether the status is one a server answers a method or a message shape it doesn't know with:
     * 400, 404, 405, 406 or 415, as a legacy-only server answers {@code server/discover}, or a
     * modern-only one {@code initialize}. Other client errors, such as 401, 403, 407 or 429, refuse
     * the client or its credentials, or slow it down, whatever the era: they tell nothing of it.
     *
     * @return True if it is.
     */
    public boolean isUnsupportedRequest() {
        return isUnsupportedRequest(status);
    }

    /**
     * Whether a status is one a server answers a method or a message shape it doesn't know with.
     *
     * @param status The HTTP status code.
     * @return True if it is.
     * @see #isUnsupportedRequest()
     */
    public static boolean isUnsupportedRequest(int status) {
        return UNSUPPORTED_REQUEST.contains(status);
    }
}
