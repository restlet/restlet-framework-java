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

import io.netty.buffer.ByteBufAllocator;
import java.util.Arrays;
import java.util.List;
import java.util.logging.Logger;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLSocket;
import org.junit.jupiter.api.Test;
import org.restlet.engine.ssl.DefaultSslContextFactory;

/**
 * Checks the cipher suites and protocols of the WebSocket client engines for a Restlet context
 * (#1948). A "TLSv1.2" context has distinct defaults: its server engines also enable TLSv1.3, its
 * clients don't.
 */
class NettyWebSocketConnectorSslTestCase {

    @Test
    void restletContext_withOnlyDisabledOnes_keepsTheClientDefaults() throws Exception {
        DefaultSslContextFactory factory = newFactory();
        factory.setProtocol("TLSv1.2");
        List<String> defaults =
                Arrays.asList(SSLContext.getDefault().getDefaultSSLParameters().getCipherSuites());
        String disabledSuite = defaults.get(defaults.size() - 1);
        factory.setDisabledCipherSuites(new String[] {disabledSuite});
        factory.setDisabledProtocols(new String[] {"SSLv3"});
        SSLContext context = factory.createSslContext();
        assumeTrue(
                Arrays.asList(context.createSSLEngine().getEnabledProtocols()).contains("TLSv1.3"),
                "The server engines of a TLSv1.2 context don't enable TLSv1.3");

        SSLEngine engine = newEngine(context);

        try (SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket()) {
            assertArrayEquals(socket.getEnabledCipherSuites(), engine.getEnabledCipherSuites());
            assertArrayEquals(socket.getEnabledProtocols(), engine.getEnabledProtocols());
        }

        assertFalse(Arrays.asList(engine.getEnabledProtocols()).contains("TLSv1.3"));
        assertFalse(Arrays.asList(engine.getEnabledCipherSuites()).contains(disabledSuite));
    }

    @Test
    void restletContext_withEnabledSuites_usesThem() throws Exception {
        List<String> defaults =
                Arrays.asList(SSLContext.getDefault().getDefaultSSLParameters().getCipherSuites());
        String[] suites = {defaults.get(1), defaults.get(0)};
        DefaultSslContextFactory factory = newFactory();
        factory.setEnabledCipherSuites(suites);

        SSLEngine engine = newEngine(factory.createSslContext());

        assertArrayEquals(suites, engine.getEnabledCipherSuites());
    }

    @Test
    void restletContext_withADisabledProtocol_dropsIt() throws Exception {
        DefaultSslContextFactory factory = newFactory();
        factory.setDisabledProtocols(new String[] {"TLSv1.2"});

        SSLEngine engine = newEngine(factory.createSslContext());

        assertArrayEquals(new String[] {"TLSv1.3"}, engine.getEnabledProtocols());
    }

    @Test
    void otherContext_isLeftToNetty() throws Exception {
        assertNull(NettyWebSocketConnector.clientLists(SSLContext.getDefault()));
    }

    /** Returns a factory without key of its own ("NONE" avoids the default ~/.keystore). */
    private static DefaultSslContextFactory newFactory() {
        DefaultSslContextFactory result = new DefaultSslContextFactory();
        result.setKeyStorePath("NONE");
        result.setKeyStorePassword("");
        return result;
    }

    /** Returns a client engine of a connector using the given context. */
    private static SSLEngine newEngine(SSLContext context) throws Exception {
        NettyWebSocketConnector connector =
                new NettyWebSocketConnector(
                        null,
                        context,
                        0,
                        0,
                        65536,
                        65536,
                        false,
                        true,
                        null,
                        Logger.getLogger(NettyWebSocketConnectorSslTestCase.class.getName()));

        try {
            return connector.getSslContext().newEngine(ByteBufAllocator.DEFAULT);
        } finally {
            connector.close();
        }
    }
}
