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
 * A delivery mode of the MCP Events extension (SEP-3415), as {@code events/list} advertises it per
 * event type. Experimental.
 */
public enum McpEventMode {
    /** {@code events/poll}: the client asks, the server answers from the client's cursor. */
    POLL("poll"),

    /** {@code events/stream}: a long-lived request the server writes events to as they occur. */
    PUSH("push"),

    /** {@code events/subscribe}: the server POSTs signed events to the client's callback URL. */
    WEBHOOK("webhook");

    private final String wireName;

    McpEventMode(String wireName) {
        this.wireName = wireName;
    }

    /**
     * The name of the mode on the wire, in an event type's {@code delivery}.
     *
     * @return The name, such as {@code poll}.
     */
    public String wireName() {
        return wireName;
    }
}
