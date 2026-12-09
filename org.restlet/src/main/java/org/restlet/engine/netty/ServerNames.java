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
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.net.ssl.ExtendedSSLSession;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SNIMatcher;
import javax.net.ssl.SNIServerName;
import javax.net.ssl.SSLSession;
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
     * Creates the SNI matchers that let a JDK SSL engine refuse, with an "unrecognized_name" alert,
     * a requested host name that is not mapped. A client that requests no name is not refused.
     *
     * @param byName The values by normalized server name.
     * @return The SNI matchers.
     */
    static List<SNIMatcher> knownNamesOnly(final Map<String, ?> byName) {
        return List.of(
                new SNIMatcher(StandardConstants.SNI_HOST_NAME) {
                    @Override
                    public boolean matches(SNIServerName serverName) {
                        return (serverName instanceof SNIHostName hostName)
                                && lookup(byName, hostName.getAsciiName()) != null;
                    }
                });
    }

    /**
     * Returns the host name that a client requested with SNI on a TLS session.
     *
     * @param session The TLS session, or null.
     * @return The requested host name in lower case, or null if none.
     */
    static String requested(SSLSession session) {
        if (session instanceof ExtendedSSLSession extended) {
            for (SNIServerName name : extended.getRequestedServerNames()) {
                if (name instanceof SNIHostName hostName) {
                    return hostName.getAsciiName().toLowerCase(Locale.ROOT);
                }
            }
        }
        return null;
    }
}
