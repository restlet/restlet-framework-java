/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.engine.netty;

import io.netty.handler.ssl.ApplicationProtocolConfig;
import io.netty.handler.ssl.ClientAuth;
import io.netty.handler.ssl.DelegatingSslContext;
import io.netty.handler.ssl.IdentityCipherSuiteFilter;
import io.netty.handler.ssl.JdkSslContext;
import io.netty.handler.ssl.SslContext;
import java.util.Arrays;
import java.util.List;
import java.util.function.Supplier;
import javax.net.ssl.SNIMatcher;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import org.restlet.engine.ssl.DefaultSslContext;

/**
 * Adapts a Restlet-configured JDK {@link SSLContext} to a Netty {@link SslContext}.
 *
 * <p>The Restlet SSL context applies the enabled protocols and cipher suites to the engines it
 * creates and to its sockets. Netty would otherwise reset them to its own defaults, so they are
 * read from a sample engine, or from the default parameters (a client socket) of a Restlet client
 * context, and passed explicitly.
 *
 * <p>This class is internal to the Netty connectors.
 */
final class NettySsl {

    private NettySsl() {}

    /**
     * Creates a Netty SSL context.
     *
     * @param context The configured JDK SSL context.
     * @param client True for a client context.
     * @param alpn The application protocol negotiation configuration.
     * @param clientAuth The client authentication mode, for server contexts.
     * @return The Netty SSL context.
     */
    public static SslContext newContext(
            SSLContext context,
            boolean client,
            ApplicationProtocolConfig alpn,
            ClientAuth clientAuth) {
        SSLParameters lists = enabledLists(context, client);

        return new JdkSslContext(
                context,
                client,
                Arrays.asList(lists.getCipherSuites()),
                IdentityCipherSuiteFilter.INSTANCE,
                alpn,
                clientAuth,
                lists.getProtocols(),
                false);
    }

    /**
     * Returns the cipher suites and protocols to enable on the engines of a context. A JDK engine
     * starts in server mode and keeps the lists that a Restlet context sets on it when it switches
     * to client mode, so the client lists of a Restlet context come from its default parameters,
     * given by a client socket (#1948). Otherwise, they are read from a sample engine in the right
     * mode.
     *
     * @param context The configured JDK SSL context.
     * @param client True for a client context.
     * @return The cipher suites and protocols to enable.
     */
    static SSLParameters enabledLists(SSLContext context, boolean client) {
        if (client && (context instanceof DefaultSslContext)) {
            return context.getDefaultSSLParameters();
        }

        SSLEngine sample = context.createSSLEngine();
        sample.setUseClientMode(client);
        return new SSLParameters(sample.getEnabledCipherSuites(), sample.getEnabledProtocols());
    }

    /**
     * Wraps a server SSL context so that each of its engines gets new server name (SNI) matchers: a
     * JDK engine refuses a name that no matcher accepts with an "unrecognized_name" alert.
     *
     * @param context The server SSL context.
     * @param matchers Supplies the SNI matchers of each engine.
     * @return The wrapping SSL context.
     */
    public static SslContext withSniMatchers(
            SslContext context, final Supplier<List<SNIMatcher>> matchers) {
        return new DelegatingSslContext(context) {
            @Override
            protected void initEngine(SSLEngine engine) {
                SSLParameters parameters = engine.getSSLParameters();
                parameters.setSNIMatchers(matchers.get());
                engine.setSSLParameters(parameters);
            }
        };
    }

    /**
     * Creates an ALPN configuration advertising the given protocols, in preference order.
     *
     * @param protocols The application protocol names.
     * @return The ALPN configuration.
     */
    public static ApplicationProtocolConfig alpn(List<String> protocols) {
        return new ApplicationProtocolConfig(
                ApplicationProtocolConfig.Protocol.ALPN,
                ApplicationProtocolConfig.SelectorFailureBehavior.NO_ADVERTISE,
                ApplicationProtocolConfig.SelectedListenerFailureBehavior.ACCEPT,
                protocols);
    }
}
