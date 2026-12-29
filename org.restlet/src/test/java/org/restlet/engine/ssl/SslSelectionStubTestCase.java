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

import java.io.IOException;
import java.nio.ByteBuffer;
import java.security.KeyManagementException;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import javax.net.ssl.HandshakeCompletedListener;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLContextSpi;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLServerSocketFactory;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSessionContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import org.junit.jupiter.api.Test;

/**
 * Checks the cipher suites and protocols that {@link DefaultSslContextFactory} enables on SSL
 * engines and sockets whose supported lists differ from their default ones, whatever the JVM
 * (#1948).
 */
class SslSelectionStubTestCase {

    private static final String[] SUPPORTED_SUITES = {"A", "B", "C", "D", "E"};

    private static final String[] DEFAULT_SUITES = {"D", "B", "A"};

    private static final String[] SUPPORTED_PROTOCOLS = {"TLSv1.3", "TLSv1.2", "TLSv1.1", "TLSv1"};

    private static final String[] DEFAULT_PROTOCOLS = {"TLSv1.3", "TLSv1.2"};

    // Sockets

    @Test
    void socket_withOnlyDisabledOnes_keepsTheDefaultOnes() throws Exception {
        DefaultSslContextFactory factory = disablingFactory();
        try (StubSocket socket = new StubSocket()) {
            new WrapperSslSocketFactory(factory, (SSLSocketFactory) SSLSocketFactory.getDefault())
                    .initSslSocket(socket);

            assertArrayEquals(new String[] {"D", "A"}, socket.getEnabledCipherSuites());
            assertArrayEquals(DEFAULT_PROTOCOLS, socket.getEnabledProtocols());
        }
    }

    @Test
    void socket_withEnabledOnes_selectsAmongTheSupportedOnes() throws Exception {
        DefaultSslContextFactory factory = enablingFactory();
        try (StubSocket socket = new StubSocket()) {
            new WrapperSslSocketFactory(factory, (SSLSocketFactory) SSLSocketFactory.getDefault())
                    .initSslSocket(socket);

            assertArrayEquals(new String[] {"C", "A"}, socket.getEnabledCipherSuites());
            assertArrayEquals(new String[] {"TLSv1.1", "TLSv1.2"}, socket.getEnabledProtocols());
        }
    }

    @Test
    void serverSocket_withOnlyDisabledOnes_keepsTheDefaultOnes() throws Exception {
        DefaultSslContextFactory factory = disablingFactory();

        try (StubServerSocket socket = new StubServerSocket()) {
            new WrapperSslServerSocketFactory(
                            factory, (SSLServerSocketFactory) SSLServerSocketFactory.getDefault())
                    .initSslServerSocket(socket);

            assertArrayEquals(new String[] {"D", "A"}, socket.getEnabledCipherSuites());
            assertArrayEquals(DEFAULT_PROTOCOLS, socket.getEnabledProtocols());
        }
    }

    @Test
    void serverSocket_withEnabledOnes_selectsAmongTheSupportedOnes() throws Exception {
        DefaultSslContextFactory factory = enablingFactory();

        try (StubServerSocket socket = new StubServerSocket()) {
            new WrapperSslServerSocketFactory(
                            factory, (SSLServerSocketFactory) SSLServerSocketFactory.getDefault())
                    .initSslServerSocket(socket);

            assertArrayEquals(new String[] {"C", "A"}, socket.getEnabledCipherSuites());
            assertArrayEquals(new String[] {"TLSv1.1", "TLSv1.2"}, socket.getEnabledProtocols());
        }
    }

    // Engines

    @Test
    void engine_withOnlyDisabledOnes_keepsTheDefaultOnesOfItsCreation() throws Exception {
        SSLEngine engine = newEngine(disablingFactory());

        assertArrayEquals(new String[] {"D", "A", "E"}, engine.getEnabledCipherSuites());
        assertArrayEquals(StubEngine.SERVER_PROTOCOLS, engine.getEnabledProtocols());
    }

    @Test
    void engine_withOnlyDisabledSuites_leavesTheProtocolsToTheMode() throws Exception {
        DefaultSslContextFactory factory = new DefaultSslContextFactory();
        factory.setDisabledCipherSuites(new String[] {"B"});
        SSLEngine engine = newEngine(factory);

        engine.setUseClientMode(true);

        assertArrayEquals(new String[] {"D", "A", "E"}, engine.getEnabledCipherSuites());
        assertArrayEquals(StubEngine.CLIENT_PROTOCOLS, engine.getEnabledProtocols());
    }

    @Test
    void engine_withEnabledOnes_selectsAmongTheSupportedOnes() throws Exception {
        SSLEngine engine = newEngine(enablingFactory());

        assertArrayEquals(new String[] {"C", "A"}, engine.getEnabledCipherSuites());
        assertArrayEquals(new String[] {"TLSv1.1", "TLSv1.2"}, engine.getEnabledProtocols());
    }

    @Test
    void engine_withoutLists_keepsTheDefaultOnesOfEachMode() throws Exception {
        SSLEngine engine = newEngine(new DefaultSslContextFactory());

        assertArrayEquals(StubEngine.SERVER_SUITES, engine.getEnabledCipherSuites());
        assertArrayEquals(StubEngine.SERVER_PROTOCOLS, engine.getEnabledProtocols());

        engine.setUseClientMode(true);

        assertArrayEquals(DEFAULT_SUITES, engine.getEnabledCipherSuites());
        assertArrayEquals(StubEngine.CLIENT_PROTOCOLS, engine.getEnabledProtocols());
    }

    /** Returns a factory with only disabled cipher suites and protocols. */
    private static DefaultSslContextFactory disablingFactory() {
        DefaultSslContextFactory result = new DefaultSslContextFactory();
        result.setDisabledCipherSuites(new String[] {"B", "X"});
        result.setDisabledProtocols(new String[] {"TLSv1", "SSLv3"});
        return result;
    }

    /** Returns a factory with enabled and disabled cipher suites and protocols. */
    private static DefaultSslContextFactory enablingFactory() {
        DefaultSslContextFactory result = new DefaultSslContextFactory();
        result.setEnabledCipherSuites(new String[] {"C", "A", "B", "X"});
        result.setDisabledCipherSuites(new String[] {"B"});
        result.setEnabledProtocols(new String[] {"TLSv1.1", "TLSv1.2", "SSLv3"});
        return result;
    }

    /** Creates an engine through a wrapper of a context creating {@link StubEngine}s. */
    private static SSLEngine newEngine(DefaultSslContextFactory factory)
            throws NoSuchAlgorithmException {
        SSLContext stubContext =
                new SSLContext(
                        new StubContextSpi(), SSLContext.getDefault().getProvider(), "TLS") {};
        return new WrapperSslContextSpi(factory, stubContext).engineCreateSSLEngine();
    }

    /** An SSL socket with distinct supported and default lists. */
    private static final class StubSocket extends SSLSocket {

        private String[] cipherSuites = DEFAULT_SUITES;

        private String[] protocols = DEFAULT_PROTOCOLS;

        @Override
        public String[] getSupportedCipherSuites() {
            return SUPPORTED_SUITES.clone();
        }

        @Override
        public String[] getEnabledCipherSuites() {
            return cipherSuites.clone();
        }

        @Override
        public void setEnabledCipherSuites(String[] suites) {
            this.cipherSuites = suites.clone();
        }

        @Override
        public String[] getSupportedProtocols() {
            return SUPPORTED_PROTOCOLS.clone();
        }

        @Override
        public String[] getEnabledProtocols() {
            return protocols.clone();
        }

        @Override
        public void setEnabledProtocols(String[] protocols) {
            this.protocols = protocols.clone();
        }

        @Override
        public SSLSession getSession() {
            throw new UnsupportedOperationException();
        }

        @Override
        public void addHandshakeCompletedListener(HandshakeCompletedListener listener) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void removeHandshakeCompletedListener(HandshakeCompletedListener listener) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void startHandshake() {
            throw new UnsupportedOperationException();
        }

        @Override
        public void setUseClientMode(boolean mode) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean getUseClientMode() {
            return true;
        }

        @Override
        public void setNeedClientAuth(boolean need) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean getNeedClientAuth() {
            return false;
        }

        @Override
        public void setWantClientAuth(boolean want) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean getWantClientAuth() {
            return false;
        }

        @Override
        public void setEnableSessionCreation(boolean flag) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean getEnableSessionCreation() {
            return true;
        }
    }

    /** An SSL server socket with distinct supported and default lists. */
    private static final class StubServerSocket extends SSLServerSocket {

        private String[] cipherSuites = DEFAULT_SUITES;

        private String[] protocols = DEFAULT_PROTOCOLS;

        StubServerSocket() throws IOException {
            super();
        }

        @Override
        public String[] getSupportedCipherSuites() {
            return SUPPORTED_SUITES.clone();
        }

        @Override
        public String[] getEnabledCipherSuites() {
            return cipherSuites.clone();
        }

        @Override
        public void setEnabledCipherSuites(String[] suites) {
            this.cipherSuites = suites.clone();
        }

        @Override
        public String[] getSupportedProtocols() {
            return SUPPORTED_PROTOCOLS.clone();
        }

        @Override
        public String[] getEnabledProtocols() {
            return protocols.clone();
        }

        @Override
        public void setEnabledProtocols(String[] protocols) {
            this.protocols = protocols.clone();
        }

        @Override
        public void setNeedClientAuth(boolean need) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean getNeedClientAuth() {
            return false;
        }

        @Override
        public void setWantClientAuth(boolean want) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean getWantClientAuth() {
            return false;
        }

        @Override
        public void setUseClientMode(boolean mode) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean getUseClientMode() {
            return false;
        }

        @Override
        public void setEnableSessionCreation(boolean flag) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean getEnableSessionCreation() {
            return true;
        }
    }

    /**
     * An SSL engine that behaves as the JDK one: it starts in server mode with the server defaults,
     * and switches each list to the client defaults with the client mode unless it was set.
     */
    private static final class StubEngine extends SSLEngine {

        static final String[] SERVER_SUITES = {"D", "B", "A", "E"};

        static final String[] SERVER_PROTOCOLS = DEFAULT_PROTOCOLS;

        static final String[] CLIENT_PROTOCOLS = {"TLSv1.2"};

        private String[] cipherSuites = SERVER_SUITES;

        private String[] protocols = SERVER_PROTOCOLS;

        private boolean clientMode;

        private boolean suitesSet;

        private boolean protocolsSet;

        @Override
        public String[] getSupportedCipherSuites() {
            return SUPPORTED_SUITES.clone();
        }

        @Override
        public String[] getEnabledCipherSuites() {
            return cipherSuites.clone();
        }

        @Override
        public void setEnabledCipherSuites(String[] suites) {
            this.cipherSuites = suites.clone();
            this.suitesSet = true;
        }

        @Override
        public String[] getSupportedProtocols() {
            return SUPPORTED_PROTOCOLS.clone();
        }

        @Override
        public String[] getEnabledProtocols() {
            return protocols.clone();
        }

        @Override
        public void setEnabledProtocols(String[] protocols) {
            this.protocols = protocols.clone();
            this.protocolsSet = true;
        }

        @Override
        public void setUseClientMode(boolean mode) {
            if (mode && !clientMode) {
                if (!suitesSet) {
                    this.cipherSuites = DEFAULT_SUITES;
                }

                if (!protocolsSet) {
                    this.protocols = CLIENT_PROTOCOLS;
                }
            }

            this.clientMode = mode;
        }

        @Override
        public boolean getUseClientMode() {
            return clientMode;
        }

        @Override
        public SSLEngineResult wrap(ByteBuffer[] srcs, int offset, int length, ByteBuffer dst) {
            throw new UnsupportedOperationException();
        }

        @Override
        public SSLEngineResult unwrap(ByteBuffer src, ByteBuffer[] dsts, int offset, int length) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Runnable getDelegatedTask() {
            return null;
        }

        @Override
        public void closeInbound() {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean isInboundDone() {
            return false;
        }

        @Override
        public void closeOutbound() {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean isOutboundDone() {
            return false;
        }

        @Override
        public SSLSession getSession() {
            throw new UnsupportedOperationException();
        }

        @Override
        public void beginHandshake() {
            throw new UnsupportedOperationException();
        }

        @Override
        public SSLEngineResult.HandshakeStatus getHandshakeStatus() {
            return SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING;
        }

        @Override
        public void setNeedClientAuth(boolean need) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean getNeedClientAuth() {
            return false;
        }

        @Override
        public void setWantClientAuth(boolean want) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean getWantClientAuth() {
            return false;
        }

        @Override
        public void setEnableSessionCreation(boolean flag) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean getEnableSessionCreation() {
            return true;
        }
    }

    /** A context SPI creating {@link StubEngine}s. */
    private static final class StubContextSpi extends SSLContextSpi {

        @Override
        protected void engineInit(KeyManager[] km, TrustManager[] tm, SecureRandom sr)
                throws KeyManagementException {
            // Nothing to initialize.
        }

        @Override
        protected SSLSocketFactory engineGetSocketFactory() {
            throw new UnsupportedOperationException();
        }

        @Override
        protected SSLServerSocketFactory engineGetServerSocketFactory() {
            throw new UnsupportedOperationException();
        }

        @Override
        protected SSLEngine engineCreateSSLEngine() {
            return new StubEngine();
        }

        @Override
        protected SSLEngine engineCreateSSLEngine(String host, int port) {
            return new StubEngine();
        }

        @Override
        protected SSLSessionContext engineGetServerSessionContext() {
            throw new UnsupportedOperationException();
        }

        @Override
        protected SSLSessionContext engineGetClientSessionContext() {
            throw new UnsupportedOperationException();
        }
    }
}
