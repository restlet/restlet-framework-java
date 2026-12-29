/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.websocket.internal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.Arrays;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import org.junit.jupiter.api.Test;
import org.restlet.engine.ssl.DefaultSslContextFactory;

/**
 * Checks the cipher suites and protocols of the WebSocket client engines for a Restlet context with
 * only disabled ones (#1948). A "TLSv1.2" context has distinct defaults: its server engines also
 * enable TLSv1.3, its clients don't.
 */
class NettyWebSocketConnectorSslTestCase {

    @Test
    void restletContext_keepsTheClientDefaults() throws Exception {
        DefaultSslContextFactory factory = new DefaultSslContextFactory();
        // "NONE" avoids the default ~/.keystore.
        factory.setKeyStorePath("NONE");
        factory.setKeyStorePassword("");
        factory.setProtocol("TLSv1.2");
        factory.setDisabledProtocols(new String[] {"SSLv3"});
        SSLContext context = factory.createSslContext();
        assumeTrue(
                Arrays.asList(context.createSSLEngine().getEnabledProtocols()).contains("TLSv1.3"),
                "The server engines of a TLSv1.2 context don't enable TLSv1.3");

        SSLParameters lists = NettyWebSocketConnector.clientLists(context);

        try (SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket()) {
            assertArrayEquals(socket.getEnabledCipherSuites(), lists.getCipherSuites());
            assertArrayEquals(socket.getEnabledProtocols(), lists.getProtocols());
        }

        assertFalse(Arrays.asList(lists.getProtocols()).contains("TLSv1.3"));
    }

    @Test
    void otherContext_isLeftToNetty() throws Exception {
        assertNull(NettyWebSocketConnector.clientLists(SSLContext.getDefault()));
    }
}
