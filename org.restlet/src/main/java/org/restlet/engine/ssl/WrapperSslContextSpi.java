/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.engine.ssl;

import java.security.KeyManagementException;
import java.security.SecureRandom;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLContextSpi;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLServerSocketFactory;
import javax.net.ssl.SSLSessionContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;

/**
 * Default SSL context SPI capable or setting additional properties on the created SSL engines and
 * socket factories.
 *
 * @author Jerome Louvel
 */
public class WrapperSslContextSpi extends SSLContextSpi {

    /** The parent SSL context factory. */
    private final DefaultSslContextFactory contextFactory;

    /** The wrapped SSL context. */
    private final SSLContext wrappedContext;

    /**
     * Constructor.
     *
     * @param contextFactory The parent SSL context factory.
     * @param wrappedContext The wrapped SSL context.
     */
    public WrapperSslContextSpi(
            DefaultSslContextFactory contextFactory, SSLContext wrappedContext) {
        this.contextFactory = contextFactory;
        this.wrappedContext = wrappedContext;
    }

    @Override
    protected SSLEngine engineCreateSSLEngine() {
        SSLEngine result = getWrappedContext().createSSLEngine();
        initEngine(result);
        return result;
    }

    @Override
    protected SSLEngine engineCreateSSLEngine(String peerHost, int peerPort) {
        SSLEngine result = getWrappedContext().createSSLEngine(peerHost, peerPort);
        initEngine(result);
        return result;
    }

    @Override
    protected SSLSessionContext engineGetClientSessionContext() {
        return getWrappedContext().getClientSessionContext();
    }

    @Override
    protected SSLSessionContext engineGetServerSessionContext() {
        return getWrappedContext().getServerSessionContext();
    }

    @Override
    protected SSLServerSocketFactory engineGetServerSocketFactory() {
        return new WrapperSslServerSocketFactory(
                getContextFactory(), getWrappedContext().getServerSocketFactory());
    }

    @Override
    protected SSLSocketFactory engineGetSocketFactory() {
        return new WrapperSslSocketFactory(
                getContextFactory(), getWrappedContext().getSocketFactory());
    }

    @Override
    protected void engineInit(KeyManager[] km, TrustManager[] tm, SecureRandom random)
            throws KeyManagementException {
        getWrappedContext().init(km, tm, random);
    }

    /**
     * Returns the parent SSL context factory.
     *
     * @return The parent SSL context factory.
     */
    protected DefaultSslContextFactory getContextFactory() {
        return contextFactory;
    }

    /**
     * Returns the wrapped SSL context.
     *
     * @return The wrapped SSL context.
     */
    protected SSLContext getWrappedContext() {
        return wrappedContext;
    }

    /**
     * Initializes the SSL engine with additional parameters from the SSL context factory.
     *
     * <p>Without an enabled list, the cipher suites and protocols are selected among those that the
     * engine enables when it is created, which are those of the server mode for a JDK engine. The
     * engine keeps them if it is then switched to client mode: a client should rather take its
     * lists from {@link SSLContext#getDefaultSSLParameters()}, which come from a client socket of
     * this context (#1948).
     *
     * @param sslEngine The SSL engine to initialize.
     */
    protected void initEngine(SSLEngine sslEngine) {
        if (getContextFactory().isNeedClientAuthentication()) {
            sslEngine.setNeedClientAuth(true);
        } else if (getContextFactory().isWantClientAuthentication()) {
            sslEngine.setWantClientAuth(true);
        }

        DefaultSslContextFactory factory = getContextFactory();
        String[] enabledCipherSuites = factory.getEnabledCipherSuites();

        if ((enabledCipherSuites != null) || (factory.getDisabledCipherSuites() != null)) {
            sslEngine.setEnabledCipherSuites(
                    factory.getSelectedCipherSuites(
                            SslSelection.candidates(
                                    enabledCipherSuites,
                                    sslEngine::getSupportedCipherSuites,
                                    sslEngine::getEnabledCipherSuites)));
        }

        String[] enabledProtocols = factory.getEnabledProtocols();

        if ((enabledProtocols != null) || (factory.getDisabledProtocols() != null)) {
            sslEngine.setEnabledProtocols(
                    factory.getSelectedSslProtocols(
                            SslSelection.candidates(
                                    enabledProtocols,
                                    sslEngine::getSupportedProtocols,
                                    sslEngine::getEnabledProtocols)));
        }
    }
}
