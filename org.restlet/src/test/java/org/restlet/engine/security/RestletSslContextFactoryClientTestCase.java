/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.engine.security;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.Arrays;
import java.util.List;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLSocket;
import org.junit.jupiter.api.Test;
import org.restlet.engine.ssl.DefaultSslContextFactory;

/**
 * Checks the cipher suites and protocols of the Jetty client engines for a Restlet context with
 * only disabled ones (#1948). A "TLSv1.2" context has distinct defaults: its server engines also
 * enable TLSv1.3, its clients don't.
 */
class RestletSslContextFactoryClientTestCase {

    @Test
    void engines_keepTheClientDefaults() throws Exception {
        DefaultSslContextFactory factory = new DefaultSslContextFactory();
        // "NONE" avoids the default ~/.keystore.
        factory.setKeyStorePath("NONE");
        factory.setKeyStorePassword("");
        factory.setProtocol("TLSv1.2");
        factory.setDisabledProtocols(new String[] {"SSLv3"});
        RestletSslContextFactoryClient jettyFactory = new RestletSslContextFactoryClient(factory);
        SSLContext context = jettyFactory.getSslContext();
        assumeTrue(
                Arrays.asList(context.createSSLEngine().getEnabledProtocols()).contains("TLSv1.3"),
                "The server engines of a TLSv1.2 context don't enable TLSv1.3");

        for (SSLEngine engine :
                new SSLEngine[] {
                    jettyFactory.newSSLEngine(), jettyFactory.newSSLEngine("localhost", 443)
                }) {
            engine.setUseClientMode(true);

            try (SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket()) {
                assertArrayEquals(socket.getEnabledCipherSuites(), engine.getEnabledCipherSuites());
                assertArrayEquals(socket.getEnabledProtocols(), engine.getEnabledProtocols());
            }

            assertFalse(Arrays.asList(engine.getEnabledProtocols()).contains("TLSv1.3"));
        }
    }

    /** The lists follow the factory, as those of the server engines do. */
    @Test
    void engines_followALaterChangeOfTheFactory() throws Exception {
        DefaultSslContextFactory factory = new DefaultSslContextFactory();
        factory.setKeyStorePath("NONE");
        factory.setKeyStorePassword("");
        RestletSslContextFactoryClient jettyFactory = new RestletSslContextFactoryClient(factory);
        List<String> before = Arrays.asList(jettyFactory.newSSLEngine().getEnabledProtocols());
        String disabled = before.get(before.size() - 1);

        factory.setDisabledProtocols(new String[] {disabled});

        assertFalse(
                Arrays.asList(jettyFactory.newSSLEngine().getEnabledProtocols())
                        .contains(disabled));
    }
}
