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
import javax.net.ssl.SSLParameters;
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

    /** The default client cipher suites and protocols of the wrapped context, computed once. */
    private volatile SSLParameters clientDefaults;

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
                                    () ->
                                            SslSelection.retain(
                                                    sslEngine.getEnabledCipherSuites(),
                                                    getClientDefaults().getCipherSuites()))));
        }

        String[] enabledProtocols = factory.getEnabledProtocols();

        if ((enabledProtocols != null) || (factory.getDisabledProtocols() != null)) {
            sslEngine.setEnabledProtocols(
                    factory.getSelectedSslProtocols(
                            SslSelection.candidates(
                                    enabledProtocols,
                                    sslEngine::getSupportedProtocols,
                                    () ->
                                            SslSelection.retain(
                                                    sslEngine.getEnabledProtocols(),
                                                    getClientDefaults().getProtocols()))));
        }
    }

    /**
     * Returns the cipher suites and protocols that the engines of the wrapped context enable by
     * default in client mode. A new engine is in server mode, and keeps the lists set on it when it
     * switches to client mode: without an enabled list, the selection is made among the defaults of
     * both modes, so that disabling some never enables one that the JVM leaves disabled in either
     * mode (#1948).
     *
     * @return The default client parameters of the wrapped context.
     */
    private SSLParameters getClientDefaults() {
        SSLParameters result = this.clientDefaults;

        if (result == null) {
            SSLEngine sample = getWrappedContext().createSSLEngine();
            sample.setUseClientMode(true);
            result =
                    new SSLParameters(
                            sample.getEnabledCipherSuites(), sample.getEnabledProtocols());
            this.clientDefaults = result;
        }

        return result;
    }
}
