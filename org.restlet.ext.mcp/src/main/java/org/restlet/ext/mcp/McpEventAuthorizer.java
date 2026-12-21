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
import reactor.core.publisher.Mono;

/**
 * Decides whether a principal may receive an event type with given arguments, for {@link
 * McpEvents#setAuthorizer}. It is asked when a poll is answered, when a stream opens and before
 * each of its reads, when a webhook subscription is made, and before each of its deliveries: a
 * refusal fails the request with {@code Forbidden}, or ends the stream or subscription with a
 * {@code terminated} signal. Experimental.
 */
@FunctionalInterface
public interface McpEventAuthorizer {

    /**
     * Decides.
     *
     * @param type The event type.
     * @param arguments The subscription arguments.
     * @param context Who asks, and how; the request is absent for a background webhook delivery.
     * @return True to allow.
     */
    Mono<Boolean> authorize(
            McpEventType type, Map<String, Object> arguments, McpEventContext context);
}
