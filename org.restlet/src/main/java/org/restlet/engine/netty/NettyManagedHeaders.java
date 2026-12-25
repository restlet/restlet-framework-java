/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.engine.netty;

import java.util.Set;

/**
 * The headers that the Netty connectors manage themselves. The framework lets the user set every
 * header through {@link org.restlet.Message#getHeaders()}, but these ones describe the connection
 * and the length of the message, which the connectors derive from the entity and the protocol: a
 * value set by the user is ignored, with a FINE log.
 */
final class NettyManagedHeaders {

    /** The lower-case names of the connection-specific and length headers. */
    static final Set<String> NAMES =
            Set.of(
                    "content-length",
                    "transfer-encoding",
                    "connection",
                    "keep-alive",
                    "proxy-connection",
                    "upgrade",
                    "te",
                    "trailer");

    private NettyManagedHeaders() {}
}
