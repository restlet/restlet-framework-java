/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.engine.netty;

import io.netty.util.Mapping;
import java.util.Locale;
import java.util.Map;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SNIMatcher;
import javax.net.ssl.SNIServerName;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.StandardConstants;

/**
 * Chooses a value, such as an SSL context, by the server name that a client requests with the TLS
 * "server name indication" extension (SNI). The names are those normalized by {@link
 * org.restlet.engine.ssl.SslUtils#getServerNameSslContextFactories}: a host name, or a wildcard
 * name starting with "*." that matches one more label. An exact name wins over a wildcard.
 *
 * <p>This class is internal to the Netty connectors.
 */
final class ServerNames {

    private ServerNames() {}

    /**
     * Returns the value mapped to a requested server name.
     *
     * @param byName The values by normalized server name.
     * @param host The requested server name, or null.
     * @return The mapped value, or null if the name is null or not mapped.
     */
    static <T> T lookup(Map<String, T> byName, String host) {
        if (host == null || host.isEmpty()) {
            return null;
        }
        String name = host.toLowerCase(Locale.ROOT);
        T result = byName.get(name);
        if (result == null) {
            int dot = name.indexOf('.');
            if (dot > 0) {
                result = byName.get("*" + name.substring(dot));
            }
        }
        return result;
    }

    /**
     * Creates a mapping from the requested server name to a value.
     *
     * @param byName The values by normalized server name.
     * @param unknown The value of a name that is not mapped.
     * @param none The value when the client requested no name, which BoringSSL also asks for.
     * @return The mapping.
     */
    static <T> Mapping<String, T> mapping(Map<String, T> byName, T unknown, T none) {
        return host -> {
            if (host == null || host.isEmpty()) {
                return none;
            }
            T result = lookup(byName, host);
            return (result != null) ? result : unknown;
        };
    }

    /**
     * Records the host name that a client requests with SNI in the handshake of one JDK SSL engine,
     * and accepts it or not. A JDK engine refuses with an "unrecognized_name" alert a name that its
     * matchers don't accept, and doesn't resume a TLS session under another name than the one it
     * was created for. A client that requests no name is not checked.
     */
    static final class Recorder extends SNIMatcher {

        /** The names to accept, or null to accept any name. */
        private final Map<String, ?> accepted;

        /** The host name requested in the handshake, in lower case, or null. */
        private volatile String requested;

        /**
         * Constructor.
         *
         * @param accepted The values by normalized server name whose names are accepted, or null to
         *     accept any name.
         */
        Recorder(Map<String, ?> accepted) {
            super(StandardConstants.SNI_HOST_NAME);
            this.accepted = accepted;
        }

        @Override
        public boolean matches(SNIServerName serverName) {
            if (!(serverName instanceof SNIHostName hostName)) {
                return accepted == null;
            }
            String name = hostName.getAsciiName().toLowerCase(Locale.ROOT);
            requested = name;
            return accepted == null || lookup(accepted, name) != null;
        }
    }

    /**
     * Returns the host name that a client requested with SNI in the handshake of a JDK SSL engine,
     * as recorded by its {@link Recorder}. For a resumed TLS session, this is the name of the
     * resuming handshake.
     *
     * @param engine The SSL engine, or null.
     * @return The requested host name in lower case, or null if none.
     */
    static String requested(SSLEngine engine) {
        if (engine != null) {
            for (SNIMatcher matcher : engine.getSSLParameters().getSNIMatchers()) {
                if (matcher instanceof Recorder recorder) {
                    return recorder.requested;
                }
            }
        }
        return null;
    }
}
