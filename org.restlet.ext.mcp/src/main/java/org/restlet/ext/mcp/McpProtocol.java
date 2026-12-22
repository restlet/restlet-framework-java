/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp;

import java.util.List;

/**
 * The explicitly supported, sessionless MCP profile. No Ikanos compatibility profile is implied.
 */
public final class McpProtocol {
    /**
     * The legacy revision a {@link McpClientAdapter} offers in its {@code initialize}, by default:
     * it accepts any of {@link #LEGACY_VERSIONS} that the server answers with. The revision {@link
     * McpServerAdapter} answers a legacy client with.
     */
    public static final String VERSION = "2025-11-25";

    /**
     * The stateless revision also served, experimentally, by {@link McpServerAdapter}: requests
     * whose {@link #VERSION_HEADER} names it go to the MCP SDK's modern server.
     */
    public static final String MODERN_VERSION = "2026-07-28";

    /**
     * Makes {@link McpClientAdapter} speak whichever revision the server does, experimentally, over
     * HTTP or stdio: {@link #MODERN_VERSION} when the server answers {@code server/discover}, else
     * one of {@link #LEGACY_VERSIONS} through an {@code initialize} handshake.
     */
    public static final String AUTO = "auto";

    /**
     * The handshake-based revisions a {@link McpClientAdapter} accepts from a legacy server, newest
     * first, whether set to {@link #VERSION} or {@link #AUTO}. Over HTTP, the client speaks the
     * Streamable HTTP transport only, not the HTTP+SSE transport of {@code 2024-11-05}, and reads
     * no JSON-RPC batch, which a {@code 2025-03-26} server may send.
     */
    public static final List<String> LEGACY_VERSIONS =
            List.of(VERSION, "2025-06-18", "2025-03-26", "2024-11-05");

    /** The JSON-RPC error code of {@code UnsupportedProtocolVersionError}, from 2026-07-28. */
    public static final int UNSUPPORTED_PROTOCOL_VERSION = -32022;

    public static final String VERSION_HEADER = "MCP-Protocol-Version";
    public static final String SESSION_HEADER = "Mcp-Session-Id";
    public static final String CONTEXT_KEY = "org.restlet.ext.mcp.requestContext";
    public static final String STREAM_TRANSPORT_ATTRIBUTE = "org.restlet.ext.mcp.streamTransport";
    public static final int DEFAULT_MAX_MESSAGE_BYTES = 1024 * 1024;
    public static final int DEFAULT_MAX_CONCURRENT_CALLS = 128;

    /** The default number of open MCP 2026-07-28 {@code subscriptions/listen} streams. */
    public static final int DEFAULT_MAX_LISTEN_STREAMS = 64;

    private McpProtocol() {}
}
