/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.engine.ssl;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import org.junit.jupiter.api.Test;
import org.restlet.data.Form;

/**
 * Checks that {@link DefaultSslContextFactory} keeps the order of the enabled cipher suites and
 * protocols (#1910).
 */
class SslSelectionOrderTestCase {

    private static final String[] SUPPORTED = {"S1", "S2", "S3", "S4", "S5"};

    // Selection

    @Test
    void selectedCipherSuites_followTheEnabledOrder() {
        DefaultSslContextFactory factory = new DefaultSslContextFactory();
        factory.setEnabledCipherSuites(new String[] {"S4", "S1", "S3"});

        assertArrayEquals(
                new String[] {"S4", "S1", "S3"}, factory.getSelectedCipherSuites(SUPPORTED));
    }

    @Test
    void selectedCipherSuites_dropUnsupportedDisabledAndRepeatedOnes() {
        DefaultSslContextFactory factory = new DefaultSslContextFactory();
        factory.setEnabledCipherSuites(new String[] {"S5", "X1", "S2", "S5", "S3", "S1"});
        factory.setDisabledCipherSuites(new String[] {"S3", "X2"});

        assertArrayEquals(
                new String[] {"S5", "S2", "S1"}, factory.getSelectedCipherSuites(SUPPORTED));
    }

    @Test
    void selectedCipherSuites_withoutEnabledOnes_keepTheSupportedOrder() {
        DefaultSslContextFactory factory = new DefaultSslContextFactory();
        factory.setDisabledCipherSuites(new String[] {"S2", "S4"});

        assertArrayEquals(
                new String[] {"S1", "S3", "S5"}, factory.getSelectedCipherSuites(SUPPORTED));
    }

    @Test
    void selectedCipherSuites_withoutSupportedOnes_areEmpty() {
        DefaultSslContextFactory factory = new DefaultSslContextFactory();
        factory.setEnabledCipherSuites(new String[] {"S1"});

        assertArrayEquals(new String[0], factory.getSelectedCipherSuites(null));
    }

    @Test
    void selectedProtocols_followTheEnabledOrder() {
        DefaultSslContextFactory factory = new DefaultSslContextFactory();
        factory.setEnabledProtocols(new String[] {"TLSv1.2", "TLSv1.3", "TLSv1.2", "SSLv3"});
        factory.setDisabledProtocols(new String[] {"SSLv3"});

        assertArrayEquals(
                new String[] {"TLSv1.2", "TLSv1.3"},
                factory.getSelectedSslProtocols(
                        new String[] {"SSLv3", "TLSv1", "TLSv1.1", "TLSv1.3", "TLSv1.2"}));
    }

    @Test
    void selectedProtocols_withoutEnabledOnes_keepTheSupportedOrder() {
        DefaultSslContextFactory factory = new DefaultSslContextFactory();
        factory.setDisabledProtocols(new String[] {"TLSv1"});

        assertArrayEquals(
                new String[] {"TLSv1.3", "TLSv1.2"},
                factory.getSelectedSslProtocols(new String[] {"TLSv1.3", "TLSv1", "TLSv1.2"}));
    }

    // Parameters

    @Test
    void init_keepsTheOrderOfTheParameters() {
        Form parameters = new Form();
        parameters.add("enabledCipherSuites", " S5  S2\tS4 ");
        parameters.add("enabledCipherSuites", "S1 S2");
        parameters.add("enabledProtocols", "TLSv1.2 TLSv1.3");
        parameters.add("disabledCipherSuites", "S3 S1");
        parameters.add("disabledProtocols", "TLSv1.1 TLSv1");
        DefaultSslContextFactory factory = new DefaultSslContextFactory();

        factory.init(parameters);

        assertArrayEquals(new String[] {"S5", "S2", "S4", "S1"}, factory.getEnabledCipherSuites());
        assertArrayEquals(new String[] {"TLSv1.2", "TLSv1.3"}, factory.getEnabledProtocols());
        assertArrayEquals(new String[] {"S3", "S1"}, factory.getDisabledCipherSuites());
        assertArrayEquals(new String[] {"TLSv1.1", "TLSv1"}, factory.getDisabledProtocols());
        assertArrayEquals(
                new String[] {"S5", "S2", "S4"}, factory.getSelectedCipherSuites(SUPPORTED));
    }

    @Test
    void init_withoutListsOrWithBlankOnes_leavesThemUnset() {
        Form parameters = new Form();
        parameters.add("enabledCipherSuites", "  ");
        DefaultSslContextFactory factory = new DefaultSslContextFactory();
        factory.setEnabledCipherSuites(new String[] {"S1"});
        factory.setEnabledProtocols(new String[] {"TLSv1.3"});

        factory.init(parameters);

        assertNull(factory.getEnabledCipherSuites());
        assertNull(factory.getEnabledProtocols());
        assertNull(factory.getDisabledCipherSuites());
        assertNull(factory.getDisabledProtocols());
    }

    // JSSE engines and sockets

    @Test
    void engineAndSockets_useTheEnabledOrder() throws Exception {
        DefaultSslContextFactory factory = new DefaultSslContextFactory();
        // No key of its own: "NONE" avoids the default ~/.keystore.
        factory.setKeyStorePath("NONE");
        factory.setKeyStorePassword("");

        List<String> suites = reversedDefaultSuites();
        factory.setEnabledCipherSuites(suites.toArray(new String[0]));
        factory.setEnabledProtocols(new String[] {"TLSv1.2", "TLSv1.3"});
        String[] expectedSuites = suites.toArray(new String[0]);
        String[] expectedProtocols = {"TLSv1.2", "TLSv1.3"};

        SSLContext context = factory.createSslContext();

        SSLEngine engine = context.createSSLEngine();
        assertArrayEquals(expectedSuites, engine.getEnabledCipherSuites());
        assertArrayEquals(expectedProtocols, engine.getEnabledProtocols());

        try (SSLServerSocket serverSocket =
                (SSLServerSocket)
                        context.getServerSocketFactory()
                                .createServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            assertArrayEquals(expectedSuites, serverSocket.getEnabledCipherSuites());
            assertArrayEquals(expectedProtocols, serverSocket.getEnabledProtocols());
        }

        try (SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket()) {
            assertArrayEquals(expectedSuites, socket.getEnabledCipherSuites());
            assertArrayEquals(expectedProtocols, socket.getEnabledProtocols());
        }
    }

    /**
     * Returns the cipher suites that the JVM enables by default for TLS 1.2 and 1.3, in reverse
     * order, so that the expected order can't be the default one.
     */
    private static List<String> reversedDefaultSuites() throws Exception {
        List<String> result = new ArrayList<>();

        for (String suite : SSLContext.getDefault().createSSLEngine().getEnabledCipherSuites()) {
            if (suite.startsWith("TLS_") && !suite.equals("TLS_EMPTY_RENEGOTIATION_INFO_SCSV")) {
                result.add(suite);
            }
        }

        assertTrue(result.size() > 2, "Too few default cipher suites: " + result);
        Collections.reverse(result);
        return result;
    }
}
