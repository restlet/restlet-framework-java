/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp;

import io.modelcontextprotocol.modern.McpSchema;
import java.util.Objects;

/**
 * What the {@code initialize} handshake with a legacy server negotiated: the revision, the server's
 * capabilities, and the server's information. A client keeps it, with the session id, to resume the
 * session later without initializing again.
 *
 * <p><b>Legacy only.</b> MCP 2026-07-28 removed the handshake and sessions: this type goes away
 * with the legacy edge.
 *
 * @param protocolVersion The revision negotiated, one of {@link McpProtocol#LEGACY_VERSIONS}.
 * @param capabilities The server's capabilities, none if null.
 * @param serverInfo The server's information, or null if unknown.
 * @see McpClientAdapter#getLegacyHandshake()
 * @see McpClientAdapter#setLegacyResumedHandshake(McpLegacyHandshake)
 */
public record McpLegacyHandshake(
        String protocolVersion,
        McpSchema.ServerCapabilities capabilities,
        McpSchema.Implementation serverInfo) {

    /**
     * Creates a handshake.
     *
     * @param protocolVersion The revision negotiated, one of {@link McpProtocol#LEGACY_VERSIONS}.
     * @param capabilities The server's capabilities, none if null.
     * @param serverInfo The server's information, or null if unknown.
     */
    public McpLegacyHandshake {
        Objects.requireNonNull(protocolVersion, "protocolVersion");
        if (!McpProtocol.LEGACY_VERSIONS.contains(protocolVersion)) {
            throw new IllegalArgumentException("Not a legacy MCP revision: " + protocolVersion);
        }
        if (capabilities == null) {
            capabilities = McpSchema.ServerCapabilities.builder().build();
        }
    }
}
