/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp.internal;

import io.modelcontextprotocol.modern.JsonRpc;
import io.modelcontextprotocol.modern.McpException;

/**
 * A JSON-RPC error answering {@code server/discover} with an HTTP client error that refuses the
 * client rather than the request, such as 401, 403, 407 or 429: any {@code 4xx} but those {@link
 * McpHttpStatusException#isUnsupportedRequest(int)} names. It keeps the error for the caller, and
 * the status for a dual-era client, which never takes such a refusal for a legacy server. The
 * errors the SDK's client acts on by their code, such as an unsupported version, are left to it.
 */
public final class McpClientRefusedException extends McpException {
    private static final long serialVersionUID = 1L;

    private final int status;

    /**
     * @param error The JSON-RPC error.
     * @param status The HTTP status code.
     */
    public McpClientRefusedException(JsonRpc.JSONRPCResponse.JSONRPCError error, int status) {
        super(error);
        this.status = status;
    }

    /**
     * The HTTP status code.
     *
     * @return The code.
     */
    public int getStatus() {
        return status;
    }
}
