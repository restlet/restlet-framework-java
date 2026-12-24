/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.engine.util;

import org.restlet.Request;
import org.restlet.data.Header;
import org.restlet.data.Reference;
import org.restlet.engine.header.HeaderConstants;
import org.restlet.engine.security.AuthenticatorUtils;
import org.restlet.util.Series;

/**
 * Utilities related to URI references.
 *
 * @author Jerome Louvel
 */
public class ReferenceUtils {

    /**
     * Returns the request URI.
     *
     * @param resourceRef The resource reference.
     * @param request The parent request.
     * @return The absolute request URI.
     */
    public static Reference update(Reference resourceRef, Request request) {
        Reference result = resourceRef.isAbsolute() ? resourceRef : resourceRef.getTargetRef();

        // Optionally update the request before formatting its URI
        result =
                AuthenticatorUtils.updateReference(result, request.getChallengeResponse(), request);

        return result;
    }

    /**
     * Returns the request URI.
     *
     * @param resourceRef The resource reference.
     * @param isProxied Indicates if the request goes through a proxy and requires an absolute URI.
     * @param request The parent request.
     * @return The absolute request URI.
     */
    public static String format(Reference resourceRef, boolean isProxied, Request request) {
        String result = null;
        Reference requestRef = update(resourceRef, request);

        if (isProxied) {
            result = requestRef.getIdentifier();
        } else {
            if (requestRef.hasQuery()) {
                result = requestRef.getPath() + "?" + requestRef.getQuery();
            } else {
                result = requestRef.getPath();
            }

            if ((result == null) || (result.isEmpty())) {
                result = "/";
            }
        }

        return result;
    }

    /**
     * Returns the original reference, especially by detecting potential proxy forwarding.
     *
     * @param resourceRef The request's resource reference.
     * @param headers The set of request's headers.
     * @return The original reference.
     */
    public static Reference getOriginalRef(Reference resourceRef, Series<Header> headers) {
        Reference originalRef = resourceRef.getTargetRef();

        if (headers == null) {
            return originalRef;
        }

        // Chained proxies may send a comma-separated list, the first entry
        // being the one seen by the client. An invalid value is ignored.
        int port =
                toPort(
                        firstEntry(
                                headers.getFirstValue(
                                        HeaderConstants.HEADER_X_FORWARDED_PORT, true)));
        if (port != -1) {
            originalRef.setHostPort(port);
        }

        String scheme =
                firstEntry(headers.getFirstValue(HeaderConstants.HEADER_X_FORWARDED_PROTO, true));
        if (isScheme(scheme)) {
            originalRef.setScheme(scheme);
        }

        return originalRef;
    }

    /**
     * Returns the first entry of a comma-separated header value, trimmed.
     *
     * @param value The header value.
     * @return The first entry, or null if the value is null or its first entry is empty.
     */
    private static String firstEntry(String value) {
        if (value == null) {
            return null;
        }

        int comma = value.indexOf(',');
        String result = ((comma == -1) ? value : value.substring(0, comma)).trim();
        return result.isEmpty() ? null : result;
    }

    /**
     * Indicates if a value is a URI scheme, as defined by RFC 3986 (section 3.1): a letter followed
     * by letters, digits, "+", "-" or ".".
     *
     * @param value The value to test.
     * @return True if the value is a URI scheme.
     */
    private static boolean isScheme(String value) {
        if ((value == null) || !isAsciiLetter(value.charAt(0))) {
            return false;
        }

        for (int i = 1; i < value.length(); i++) {
            char c = value.charAt(i);

            if (!isAsciiLetter(c)
                    && !((c >= '0') && (c <= '9'))
                    && (c != '+')
                    && (c != '-')
                    && (c != '.')) {
                return false;
            }
        }

        return true;
    }

    private static boolean isAsciiLetter(char c) {
        return ((c >= 'a') && (c <= 'z')) || ((c >= 'A') && (c <= 'Z'));
    }

    /**
     * Converts a value to a TCP port number.
     *
     * @param value The value to convert.
     * @return The port number between 1 and 65535, or -1 if the value is null or is not made of
     *     decimal digits only, or is out of this range.
     */
    private static int toPort(String value) {
        if ((value == null) || (value.length() > 5)) {
            return -1;
        }

        int result = 0;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);

            if ((c < '0') || (c > '9')) {
                return -1;
            }

            result = (result * 10) + (c - '0');
        }

        return ((result >= 1) && (result <= 65535)) ? result : -1;
    }

    /** Constructor. */
    private ReferenceUtils() {}
}
