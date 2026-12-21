/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp;

import io.modelcontextprotocol.modern.McpException;

/**
 * What an {@code events/stream} tells its client, as {@link McpEventsClient#stream} reads it.
 * Experimental.
 */
public sealed interface McpEventNotice {

    /**
     * The stream is confirmed, or confirmed again after a gap or a reconnection.
     *
     * @param cursor Where the stream reads from: resuming from it replays what follows.
     * @param truncated Whether events were skipped before this point.
     * @param heartbeatMs The heartbeat interval the server granted.
     */
    record Active(String cursor, boolean truncated, long heartbeatMs) implements McpEventNotice {}

    /**
     * An event.
     *
     * @param name The event name.
     * @param event The event, its cursor the position after it.
     */
    record Event(String name, McpEvent event) implements McpEventNotice {}

    /**
     * Nothing happened for a while.
     *
     * @param cursor The current position.
     */
    record Heartbeat(String cursor) implements McpEventNotice {}

    /**
     * A transient failure of the server's source; the stream goes on.
     *
     * @param error The error.
     */
    record Failure(McpException error) implements McpEventNotice {}

    /**
     * The server ended the subscription for good, such as when its type was removed or the access
     * revoked; the stream completes after it.
     *
     * @param error Why.
     */
    record Terminated(McpException error) implements McpEventNotice {}
}
