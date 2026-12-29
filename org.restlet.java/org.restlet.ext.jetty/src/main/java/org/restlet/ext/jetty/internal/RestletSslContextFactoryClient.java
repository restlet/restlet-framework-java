/**
 * Copyright 2005-2024 Qlik
 * 
 * The contents of this file is subject to the terms of the Apache 2.0 open
 * source license available at http://www.opensource.org/licenses/apache-2.0
 * 
 * Restlet is a registered trademark of QlikTech International AB.
 */

package org.restlet.ext.jetty.internal;

import java.io.IOException;
import java.net.InetAddress;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLServerSocketFactory;
import javax.net.ssl.SSLSocket;

import org.eclipse.jetty.util.ssl.SslContextFactory;
import org.restlet.engine.ssl.DefaultSslContext;

/**
 * Jetty SSL context factory based on a Restlet SSL context one.
 * 
 * @author Jerome Louvel
 */
public class RestletSslContextFactoryClient extends SslContextFactory.Client {

    /** The client cipher suites and protocols of an SSL context. */
    private record ClientLists(SSLContext context, SSLParameters parameters) {
    }

    /** The client lists of the last SSL context, computed once per context. */
    private volatile ClientLists clientLists;

    /**
     * Constructor.
     * 
     * @param restletSslContextFactory
     *            The Restlet SSL context factory to leverage.
     * @throws Exception
     */
    public RestletSslContextFactoryClient(
            org.restlet.engine.ssl.SslContextFactory restletSslContextFactory)
            throws Exception {
        setSslContext(restletSslContextFactory.createSslContext());
    }

    @Override
    public SSLEngine newSSLEngine() {
        return initClientEngine(getSslContext().createSSLEngine());
    }

    @Override
    public SSLEngine newSSLEngine(String host, int port) {
        return initClientEngine(getSslContext().createSSLEngine(host, port));
    }

    /**
     * Enables the client cipher suites and protocols of a Restlet SSL context
     * on one of its engines. A JDK engine starts in server mode and keeps the
     * lists that a Restlet context sets on it when Jetty switches it to client
     * mode, so they are replaced with the default parameters of the context,
     * given by a client socket (#1948). The engines of another context are left
     * as they are.
     * 
     * @param engine
     *            The engine to initialize.
     * @return The engine.
     */
    private SSLEngine initClientEngine(SSLEngine engine) {
        SSLContext context = getSslContext();

        if (context instanceof DefaultSslContext) {
            ClientLists lists = this.clientLists;

            if ((lists == null) || (lists.context() != context)) {
                lists = new ClientLists(context,
                        context.getDefaultSSLParameters());
                this.clientLists = lists;
            }

            engine.setEnabledCipherSuites(lists.parameters().getCipherSuites());
            engine.setEnabledProtocols(lists.parameters().getProtocols());
        }

        return engine;
    }

    @Override
    public SSLServerSocket newSslServerSocket(String host, int port, int backlog)
            throws IOException {
        SSLServerSocketFactory factory = getSslContext().getServerSocketFactory();
        return (SSLServerSocket) ((host == null)
                ? factory.createServerSocket(port, backlog) :
                factory.createServerSocket(port, backlog, InetAddress.getByName(host)));
    }

    @Override
    public SSLSocket newSslSocket() throws IOException {
        return (SSLSocket) getSslContext().getSocketFactory().createSocket();
    }
}
