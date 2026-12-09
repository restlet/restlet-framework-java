/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.engine.ssl;

import java.lang.reflect.InvocationTargetException;
import java.net.IDN;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.StringTokenizer;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.logging.Level;
import org.restlet.Context;
import org.restlet.data.Parameter;
import org.restlet.engine.RestletHelper;
import org.restlet.util.Series;

/**
 * Various HTTPS utilities.
 *
 * @author Jerome Louvel
 */
public class SslUtils {

    /** Cache of SSL key sizes for various cipher suites. */
    private static final ConcurrentMap<String, Integer> keySizesCache = new ConcurrentHashMap<>();

    /**
     * Extract the SSL key size of a given cipher suite.
     *
     * @param sslCipherSuite The SSL cipher suite.
     * @return The SSL key size.
     */
    public static Integer extractKeySize(String sslCipherSuite) {
        Integer keySize = keySizesCache.get(sslCipherSuite);

        if (keySize == null) {
            final int encAlgorithmIndex = sslCipherSuite.indexOf("WITH_");
            if (encAlgorithmIndex >= 0) {
                keySize = getKeySize(sslCipherSuite, encAlgorithmIndex);

                if (keySize != null) {
                    keySizesCache.put(sslCipherSuite, keySize);
                }
            }
        }

        return keySize;
    }

    /*
     * (Encryption algorithms and key sizes, quoted from RFC 2246)
     *
     * Key Expanded Effective IV Block Cipher Type Material Key Material Key Bits
     * Size Size
     *
     * NULL Stream 0 0 0 0 N/A IDEA_CBC Block 16 16 128 8 8 RC2_CBC_40 Block 5 16 40
     * 8 8 RC4_40 Stream 5 16 40 0 N/A RC4_128 Stream 16 16 128 0 N/A DES40_CBC
     * Block 5 8 40 8 8 DES_CBC Block 8 8 56 8 8 3DES_EDE_CBC Block 24 24 168 8 8
     */
    private static Integer getKeySize(final String sslCipherSuite, final int encAlgorithmIndex) {
        Integer keySize = null;
        final String encAlgorithm = sslCipherSuite.substring(encAlgorithmIndex + 5);

        if (encAlgorithm.startsWith("NULL_")) {
            keySize = 0;
        } else if (encAlgorithm.startsWith("IDEA_CBC_")) {
            keySize = 128;
        } else if (encAlgorithm.startsWith("RC2_CBC_40_")) {
            keySize = 40;
        } else if (encAlgorithm.startsWith("RC4_40_")) {
            keySize = 40;
        } else if (encAlgorithm.startsWith("RC4_128_")) {
            keySize = 128;
        } else if (encAlgorithm.startsWith("DES40_CBC_")) {
            keySize = 40;
        } else if (encAlgorithm.startsWith("DES_CBC_")) {
            keySize = 56;
        } else if (encAlgorithm.startsWith("3DES_EDE_CBC_")) {
            keySize = 168;
        } else {
            final StringTokenizer st = new StringTokenizer(encAlgorithm, "_");

            while (st.hasMoreTokens()) {
                try {
                    keySize = Integer.valueOf(st.nextToken());
                    break;
                } catch (NumberFormatException ignored) {
                    // Tokens that are not integers are ignored.
                }
            }
        }
        return keySize;
    }

    /**
     * Returns the SSL context factory. It first looks for a "sslContextFactory" attribute
     * (instance), then for a "sslContextFactory" parameter (class name to instantiate).
     *
     * @param helper The helper to use.
     * @return The SSL context factory.
     */
    public static SslContextFactory getSslContextFactory(RestletHelper<?> helper) {

        SslContextFactory result = getSslContextFactoryFromContext(helper.getContext());

        if (result == null) {
            final Series<Parameter> helpedParameters = helper.getHelpedParameters();
            result = getSslContextFactoryFromHelpedParameters(helpedParameters);
        }

        if (result == null) {
            result = getDefaultSslContextFactory(helper);
        }

        return result;
    }

    private static SslContextFactory getDefaultSslContextFactory(final RestletHelper<?> helper) {
        SslContextFactory result;
        result = new DefaultSslContextFactory();
        result.init(helper.getHelpedParameters());
        return result;
    }

    private static SslContextFactory getSslContextFactoryFromHelpedParameters(
            final Series<Parameter> helpedParameters) {

        String[] sslContextFactoryNames = helpedParameters.getValuesArray("sslContextFactory");
        if (sslContextFactoryNames == null) {
            return null;
        }

        SslContextFactory result = null;
        for (String sslContextFactoryName : sslContextFactoryNames) {
            if (result == null && sslContextFactoryName != null) {
                result = getSslContextFactoryByClassName(helpedParameters, sslContextFactoryName);
            }
        }
        return result;
    }

    private static SslContextFactory getSslContextFactoryByClassName(
            final Series<Parameter> helpedParameters, final String sslContextFactoryName) {
        try {
            Class<? extends SslContextFactory> sslContextFactoryClass =
                    Class.forName(sslContextFactoryName).asSubclass(SslContextFactory.class);
            SslContextFactory result =
                    sslContextFactoryClass.getDeclaredConstructor().newInstance();
            result.init(helpedParameters);
            return result;
        } catch (ClassNotFoundException e) {
            Context.getCurrentLogger()
                    .log(
                            Level.WARNING,
                            e,
                            () ->
                                    "Unable to find SslContextFactory class: "
                                            + sslContextFactoryName);
        } catch (ClassCastException e) {
            Context.getCurrentLogger()
                    .log(
                            Level.WARNING,
                            e,
                            () ->
                                    "Class "
                                            + sslContextFactoryName
                                            + " does not implement SslContextFactory");
        } catch (InstantiationException | NoSuchMethodException e) {
            Context.getCurrentLogger()
                    .log(
                            Level.WARNING,
                            e,
                            () ->
                                    "Could not instantiate class "
                                            + sslContextFactoryName
                                            + " with default constructor");
        } catch (IllegalAccessException e) {
            Context.getCurrentLogger()
                    .log(
                            Level.WARNING,
                            e,
                            () ->
                                    "Illegal access when instantiating class "
                                            + sslContextFactoryName);
        } catch (InvocationTargetException e) {
            throw new IllegalArgumentException(
                    "Cannot instantiate SslContextFactory class: " + sslContextFactoryName, e);
        }

        return null;
    }

    private static SslContextFactory getSslContextFactoryFromContext(final Context context) {
        return context == null
                ? null
                : (SslContextFactory) context.getAttributes().get("sslContextFactory");
    }

    /**
     * Name of the context attribute holding the SSL context factories of a server connector by
     * server name, as a {@code Map<String, SslContextFactory>}. A server connector that supports it
     * chooses its certificate with the host name that a client requests with the TLS "server name
     * indication" extension (SNI, RFC 6066): the factory of that name, or the connector's own
     * {@linkplain #getSslContextFactory(RestletHelper) SSL context factory} for a client that
     * requests no name or one that is not mapped.
     *
     * <p>A name is either a host name, such as "api.example.com", or a wildcard, such as
     * "*.example.com", which matches one more label ("v1.example.com", not "example.com" nor
     * "a.v1.example.com"). An exact name wins over a wildcard. Names are compared without regard to
     * case, internationalized names in their ASCII form. IP addresses can't be mapped, as SNI
     * doesn't carry them, and Java clients don't request single-label names, such as "intranet",
     * with SNI either: a server connector warns about them at start.
     */
    public static final String SERVER_NAME_SSL_CONTEXT_FACTORIES = "serverNameSslContextFactories";

    /**
     * Returns the SSL context factories of a server connector by server name, from the {@value
     * #SERVER_NAME_SSL_CONTEXT_FACTORIES} context attribute. The names are normalized: lower case,
     * internationalized names in their ASCII form.
     *
     * @param helper The helper of the server connector.
     * @return The SSL context factories by normalized server name, in the order of the attribute;
     *     empty when the attribute is not set.
     * @throws IllegalArgumentException If the attribute is not a map of server names to SSL context
     *     factories, or if a name is invalid or given twice.
     */
    public static Map<String, SslContextFactory> getServerNameSslContextFactories(
            RestletHelper<?> helper) {
        Context context = helper.getContext();
        Object value =
                (context == null)
                        ? null
                        : context.getAttributes().get(SERVER_NAME_SSL_CONTEXT_FACTORIES);
        if (value == null) {
            return Map.of();
        }
        if (!(value instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException(
                    "The '"
                            + SERVER_NAME_SSL_CONTEXT_FACTORIES
                            + "' attribute must be a Map of server names to SslContextFactory"
                            + " instances");
        }

        Map<String, SslContextFactory> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (!(entry.getKey() instanceof String name)) {
                throw new IllegalArgumentException(
                        "Invalid server name in '"
                                + SERVER_NAME_SSL_CONTEXT_FACTORIES
                                + "': "
                                + entry.getKey());
            }
            if (!(entry.getValue() instanceof SslContextFactory factory)) {
                throw new IllegalArgumentException(
                        "The server name '"
                                + name
                                + "' must be mapped to an SslContextFactory instance");
            }
            String normalized = normalizeServerName(name);
            if (result.putIfAbsent(normalized, factory) != null) {
                throw new IllegalArgumentException(
                        "The server name '" + normalized + "' is mapped more than once");
            }
        }
        return Collections.unmodifiableMap(result);
    }

    /**
     * Normalizes a server name, or a wildcard name starting with "*.": lower case, ASCII form of an
     * internationalized name.
     *
     * @param name The server name.
     * @return The normalized server name.
     * @throws IllegalArgumentException If the name is not a host name or a wildcard name.
     */
    static String normalizeServerName(String name) {
        boolean wildcard = name.startsWith("*.");
        String host = wildcard ? name.substring(2) : name;
        String ascii;
        try {
            ascii = IDN.toASCII(host, IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid server name: '" + name + "'", e);
        }
        if (ascii.isEmpty()
                || ascii.startsWith(".")
                || ascii.endsWith(".")
                || ascii.contains("..")
                || isIpv4Address(ascii)) {
            throw new IllegalArgumentException(
                    "Invalid server name: '"
                            + name
                            + "'. Expected a host name such as 'api.example.com', or a wildcard"
                            + " such as '*.example.com'");
        }
        return wildcard ? "*." + ascii : ascii;
    }

    /**
     * Indicates whether a name that passed the STD3 rules (letters, digits, hyphens and dots) is an
     * IPv4 address. IPv6 addresses don't pass these rules.
     */
    private static boolean isIpv4Address(String name) {
        return name.chars().allMatch(c -> c == '.' || (c >= '0' && c <= '9'));
    }

    /**
     * Private constructor to ensure that the class acts as a true utility class i.e., it isn't
     * instantiable and extensible.
     */
    private SslUtils() {}
}
