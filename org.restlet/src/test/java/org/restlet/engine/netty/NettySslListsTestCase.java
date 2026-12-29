/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.engine.netty;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

import io.netty.buffer.ByteBufAllocator;
import io.netty.handler.ssl.ApplicationProtocolConfig;
import io.netty.handler.ssl.ClientAuth;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import org.junit.jupiter.api.Test;
import org.restlet.engine.ssl.DefaultSslContextFactory;

/**
 * Checks the cipher suites and protocols that {@link NettySsl} passes to Netty for a Restlet
 * context with only disabled ones (#1948).
 */
class NettySslListsTestCase {

    @Test
    void clientContext_usesTheDefaultParametersOfTheContext() throws Exception {
        SSLContext context = disablingFactory().createSslContext();
        SSLParameters expected = context.getDefaultSSLParameters();

        SSLEngine engine =
                NettySsl.newContext(
                                context, true, ApplicationProtocolConfig.DISABLED, ClientAuth.NONE)
                        .newEngine(ByteBufAllocator.DEFAULT);

        assertArrayEquals(expected.getCipherSuites(), engine.getEnabledCipherSuites());
        assertArrayEquals(expected.getProtocols(), engine.getEnabledProtocols());
    }

    @Test
    void serverContext_usesTheListsOfAServerEngine() throws Exception {
        SSLContext context = disablingFactory().createSslContext();
        SSLEngine sample = context.createSSLEngine();

        SSLEngine engine =
                NettySsl.newContext(
                                context, false, ApplicationProtocolConfig.DISABLED, ClientAuth.NONE)
                        .newEngine(ByteBufAllocator.DEFAULT);

        assertArrayEquals(sample.getEnabledCipherSuites(), engine.getEnabledCipherSuites());
        assertArrayEquals(sample.getEnabledProtocols(), engine.getEnabledProtocols());
    }

    /** Returns a factory without key of its own, with only disabled suites and protocols. */
    private static DefaultSslContextFactory disablingFactory() throws Exception {
        String[] defaults = SSLContext.getDefault().getDefaultSSLParameters().getCipherSuites();
        DefaultSslContextFactory result = new DefaultSslContextFactory();
        // "NONE" avoids the default ~/.keystore.
        result.setKeyStorePath("NONE");
        result.setKeyStorePassword("");
        result.setDisabledCipherSuites(new String[] {defaults[0]});
        result.setDisabledProtocols(new String[] {"TLSv1.1"});
        return result;
    }
}
