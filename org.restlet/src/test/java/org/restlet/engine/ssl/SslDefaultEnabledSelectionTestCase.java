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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import org.junit.jupiter.api.Test;

/**
 * Checks that {@link DefaultSslContextFactory} selects among the cipher suites and protocols that
 * the SSL engines and sockets enable by default when it has only disabled ones, and among the
 * supported ones when it has enabled ones (#1948).
 */
class SslDefaultEnabledSelectionTestCase {

    /** Cipher suites and protocols of an SSL engine or socket. */
    private static final class Names {

        private final String[] cipherSuites;

        private final String[] protocols;

        Names(String[] cipherSuites, String[] protocols) {
            this.cipherSuites = cipherSuites;
            this.protocols = protocols;
        }

        String[] cipherSuites() {
            return cipherSuites;
        }

        String[] protocols() {
            return protocols;
        }
    }

    @Test
    void engine_withOnlyDisabledOnes_keepsTheDefaultEnabledOnes() throws Exception {
        Names defaults = engineEnabled(newFactory().createSslContext());
        String[] disabledSuites = {defaults.cipherSuites()[0]};
        String[] unenabledProtocols = unenabledProtocols(defaults, engineSupported());
        assumeTrue(unenabledProtocols.length > 0, "No supported protocol left disabled by default");
        String[] disabledProtocols = {unenabledProtocols[0]};
        DefaultSslContextFactory factory = newFactory();
        factory.setDisabledCipherSuites(disabledSuites);
        factory.setDisabledProtocols(disabledProtocols);

        Names actual = engineEnabled(factory.createSslContext());

        assertArrayEquals(minus(defaults.cipherSuites(), disabledSuites), actual.cipherSuites());
        assertArrayEquals(defaults.protocols(), actual.protocols());
    }

    @Test
    void socket_withOnlyDisabledOnes_keepsTheDefaultEnabledOnes() throws Exception {
        Names defaults = socketEnabled(newFactory().createSslContext());
        String[] disabledSuites = {defaults.cipherSuites()[0]};
        DefaultSslContextFactory factory = newFactory();
        factory.setDisabledCipherSuites(disabledSuites);
        factory.setDisabledProtocols(new String[] {defaults.protocols()[0]});

        Names actual = socketEnabled(factory.createSslContext());

        assertArrayEquals(minus(defaults.cipherSuites(), disabledSuites), actual.cipherSuites());
        assertArrayEquals(
                minus(defaults.protocols(), new String[] {defaults.protocols()[0]}),
                actual.protocols());
    }

    @Test
    void serverSocket_withOnlyDisabledOnes_keepsTheDefaultEnabledOnes() throws Exception {
        Names defaults = serverSocketEnabled(newFactory().createSslContext());
        String[] disabledSuites = {defaults.cipherSuites()[defaults.cipherSuites().length - 1]};
        DefaultSslContextFactory factory = newFactory();
        factory.setDisabledCipherSuites(disabledSuites);
        factory.setDisabledProtocols(new String[] {"SSLv2Hello"});

        Names actual = serverSocketEnabled(factory.createSslContext());

        assertArrayEquals(minus(defaults.cipherSuites(), disabledSuites), actual.cipherSuites());
        assertArrayEquals(
                minus(defaults.protocols(), new String[] {"SSLv2Hello"}), actual.protocols());
    }

    @Test
    void engineAndSockets_withEnabledOnes_selectAmongTheSupportedOnes() throws Exception {
        Names defaults = engineEnabled(newFactory().createSslContext());
        Names supported = engineSupported();
        String[] extraProtocols = unenabledProtocols(defaults, supported);
        assumeTrue(extraProtocols.length > 0, "No supported protocol left disabled by default");
        String[] protocols = {extraProtocols[0], defaults.protocols()[0]};
        List<String> suites = new ArrayList<>();
        List<String> expectedSuites = new ArrayList<>();
        // A supported suite left disabled by default, if the JVM has one (recent ones may not).
        String[] extraSuites = minus(supported.cipherSuites(), defaults.cipherSuites());

        if (extraSuites.length > 0) {
            suites.add(extraSuites[0]);
            expectedSuites.add(extraSuites[0]);
        }

        // Then two default suites in reverse order, the last one disabled.
        suites.add(defaults.cipherSuites()[1]);
        suites.add(defaults.cipherSuites()[0]);
        expectedSuites.add(defaults.cipherSuites()[1]);
        DefaultSslContextFactory factory = newFactory();
        factory.setEnabledCipherSuites(suites.toArray(new String[0]));
        factory.setEnabledProtocols(protocols);
        factory.setDisabledCipherSuites(new String[] {defaults.cipherSuites()[0]});

        SSLContext context = factory.createSslContext();

        for (Names actual :
                List.of(
                        engineEnabled(context),
                        socketEnabled(context),
                        serverSocketEnabled(context))) {
            assertArrayEquals(expectedSuites.toArray(new String[0]), actual.cipherSuites());
            assertArrayEquals(protocols, actual.protocols());
        }
    }

    @Test
    void engineAndSockets_withoutLists_keepTheDefaultOnes() throws Exception {
        SSLContext plain = SSLContext.getInstance("TLS");
        plain.init(null, null, null);
        SSLContext wrapped = newFactory().createSslContext();

        assertNamesEqual(engineEnabled(plain), engineEnabled(wrapped));
        assertNamesEqual(socketEnabled(plain), socketEnabled(wrapped));
        assertNamesEqual(serverSocketEnabled(plain), serverSocketEnabled(wrapped));
    }

    @Test
    void defaultParameters_withOnlyDisabledOnes_keepTheClientDefaultOnes() throws Exception {
        Names defaults = socketEnabled(newFactory().createSslContext());
        String[] disabledSuites = {defaults.cipherSuites()[0]};
        String[] disabledProtocols = {defaults.protocols()[0]};
        DefaultSslContextFactory factory = newFactory();
        factory.setDisabledCipherSuites(disabledSuites);
        factory.setDisabledProtocols(disabledProtocols);

        SSLParameters actual = factory.createSslContext().getDefaultSSLParameters();

        assertArrayEquals(minus(defaults.cipherSuites(), disabledSuites), actual.getCipherSuites());
        assertArrayEquals(minus(defaults.protocols(), disabledProtocols), actual.getProtocols());
    }

    private static void assertNamesEqual(Names expected, Names actual) {
        assertArrayEquals(expected.cipherSuites(), actual.cipherSuites());
        assertArrayEquals(expected.protocols(), actual.protocols());
    }

    /** Returns a factory without key of its own ("NONE" avoids the default ~/.keystore). */
    private static DefaultSslContextFactory newFactory() {
        DefaultSslContextFactory result = new DefaultSslContextFactory();
        result.setKeyStorePath("NONE");
        result.setKeyStorePassword("");
        return result;
    }

    private static Names engineEnabled(SSLContext context) {
        SSLEngine engine = context.createSSLEngine();
        return new Names(engine.getEnabledCipherSuites(), engine.getEnabledProtocols());
    }

    private static Names engineSupported() throws Exception {
        SSLEngine engine = newFactory().createSslContext().createSSLEngine();
        return new Names(engine.getSupportedCipherSuites(), engine.getSupportedProtocols());
    }

    private static Names socketEnabled(SSLContext context) throws IOException {
        try (SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket()) {
            return new Names(socket.getEnabledCipherSuites(), socket.getEnabledProtocols());
        }
    }

    private static Names serverSocketEnabled(SSLContext context) throws IOException {
        try (SSLServerSocket socket =
                (SSLServerSocket)
                        context.getServerSocketFactory()
                                .createServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return new Names(socket.getEnabledCipherSuites(), socket.getEnabledProtocols());
        }
    }

    /**
     * Returns the supported protocols that are not enabled by default, other than SSLv2Hello, which
     * can't be enabled alone.
     */
    private static String[] unenabledProtocols(Names defaults, Names supported) {
        List<String> result = new ArrayList<>();

        for (String protocol : minus(supported.protocols(), defaults.protocols())) {
            if (!protocol.equals("SSLv2Hello")) {
                result.add(protocol);
            }
        }

        return result.toArray(new String[0]);
    }

    /** Returns the names, in their order, minus the removed ones. */
    private static String[] minus(String[] names, String[] removed) {
        List<String> removedList = Arrays.asList(removed);
        return Arrays.stream(names).filter(n -> !removedList.contains(n)).toArray(String[]::new);
    }
}
