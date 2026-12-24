/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp.internal.legacy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.modelcontextprotocol.json.McpJsonDefaults;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.restlet.ext.mcp.McpLegacyHandshake;
import org.restlet.ext.mcp.McpProtocol;

/** What a legacy {@code initialize} result negotiated, on the modern types. */
class McpLegacyHandshakeTestCase {

    @Test
    void convertsTheServersCapabilitiesAndInformation() {
        McpLegacyHandshake handshake =
                RestletMcpClientTransport.handshake(
                        McpJsonDefaults.getMapper(),
                        McpProtocol.VERSION,
                        Map.of("tools", Map.of("listChanged", true)),
                        Map.of("name", "legacy", "version", "1"));

        assertEquals(McpProtocol.VERSION, handshake.protocolVersion());
        assertNotNull(handshake.capabilities().tools());
        assertEquals("legacy", handshake.serverInfo().name());
    }

    /** What the modern types can't hold is left out, not failing the handshake. */
    @Test
    void leavesOutWhatItCantConvert() {
        McpLegacyHandshake handshake =
                RestletMcpClientTransport.handshake(
                        McpJsonDefaults.getMapper(),
                        McpProtocol.VERSION,
                        "no capabilities",
                        "no information");

        assertNull(handshake.capabilities().tools());
        assertNull(handshake.serverInfo());
    }
}
