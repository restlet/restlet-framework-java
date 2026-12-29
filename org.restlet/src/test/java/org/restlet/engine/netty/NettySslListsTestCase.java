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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.netty.buffer.ByteBufAllocator;
import io.netty.handler.ssl.ApplicationProtocolConfig;
import io.netty.handler.ssl.ClientAuth;
import java.util.Arrays;
import java.util.List;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import org.junit.jupiter.api.Test;
import org.restlet.engine.ssl.DefaultSslContextFactory;

/**
 * Checks the cipher suites and protocols that {@link NettySsl} passes to Netty for a Restlet
 * context with only disabled ones (#1948). A "TLSv1.2" context has distinct defaults: its server
 * engines also enable TLSv1.3, its clients don't.
 */
class NettySslListsTestCase {

    @Test
    void clientContext_keepsTheClientDefaults() throws Exception {
        SSLContext context = disablingFactory().createSslContext();
        assumeTrue(
                Arrays.asList(context.createSSLEngine().getEnabledProtocols()).contains("TLSv1.3"),
                "The server engines of a TLSv1.2 context don't enable TLSv1.3");
        SSLParameters expected = context.getDefaultSSLParameters();

        SSLEngine engine = newEngine(context, true);

        assertArrayEquals(expected.getCipherSuites(), engine.getEnabledCipherSuites());
        assertArrayEquals(expected.getProtocols(), engine.getEnabledProtocols());
        assertFalse(Arrays.asList(engine.getEnabledProtocols()).contains("TLSv1.3"));
    }

    @Test
    void serverContext_keepsTheServerDefaults() throws Exception {
        SSLContext context = disablingFactory().createSslContext();
        SSLEngine sample = context.createSSLEngine();

        SSLEngine engine = newEngine(context, false);

        assertArrayEquals(sample.getEnabledCipherSuites(), engine.getEnabledCipherSuites());
        assertArrayEquals(sample.getEnabledProtocols(), engine.getEnabledProtocols());
    }

    @Test
    void plainClientContext_usesAClientEngine() throws Exception {
        SSLContext context = SSLContext.getInstance("TLSv1.2");
        context.init(null, null, null);
        SSLEngine sample = context.createSSLEngine();
        sample.setUseClientMode(true);

        SSLParameters actual = NettySsl.enabledLists(context, true);

        assertArrayEquals(sample.getEnabledCipherSuites(), actual.getCipherSuites());
        assertArrayEquals(sample.getEnabledProtocols(), actual.getProtocols());
    }

    private static SSLEngine newEngine(SSLContext context, boolean client) {
        return NettySsl.newContext(
                        context, client, ApplicationProtocolConfig.DISABLED, ClientAuth.NONE)
                .newEngine(ByteBufAllocator.DEFAULT);
    }

    /**
     * Returns a TLSv1.2 factory without key of its own, with only disabled suites and protocols.
     */
    private static DefaultSslContextFactory disablingFactory() throws Exception {
        List<String> defaults =
                Arrays.asList(SSLContext.getDefault().getDefaultSSLParameters().getCipherSuites());
        DefaultSslContextFactory result = new DefaultSslContextFactory();
        // "NONE" avoids the default ~/.keystore.
        result.setKeyStorePath("NONE");
        result.setKeyStorePassword("");
        result.setProtocol("TLSv1.2");
        result.setDisabledCipherSuites(new String[] {defaults.get(defaults.size() - 1)});
        result.setDisabledProtocols(new String[] {"SSLv3"});
        return result;
    }
}
