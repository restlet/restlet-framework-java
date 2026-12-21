/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp;

import java.util.Map;

/**
 * How the {@link McpEventBuffer} matches and shapes an emitted event for one subscription: the
 * {@code match} and {@code transform} hooks of SEP-3415's broadcast emit. Experimental.
 */
@FunctionalInterface
public interface McpEventFilter {

    /**
     * Matches an event against a subscription's arguments, and shapes it for that subscription.
     *
     * @param event The event as emitted.
     * @param arguments The subscription arguments.
     * @param context Who reads, and how.
     * @return The event as this subscription gets it, or null when the subscription doesn't get it.
     */
    McpEvent apply(McpEvent event, Map<String, Object> arguments, McpEventContext context);
}
