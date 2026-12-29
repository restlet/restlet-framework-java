/**
 * Copyright 2005-2024 Qlik
 *
 * The contents of this file is subject to the terms of the Apache 2.0 open
 * source license available at http://www.opensource.org/licenses/apache-2.0
 *
 * Restlet is a registered trademark of QlikTech International AB.
 */

package org.restlet.ext.servlet.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.lang.reflect.Proxy;
import java.util.Collections;

import jakarta.servlet.http.HttpServletRequest;

import org.junit.jupiter.api.Test;
import org.restlet.Context;
import org.restlet.data.Reference;
import org.restlet.engine.adapter.HttpRequest;

/**
 * Tests that {@link ServletCall} gives a host domain usable in a URI when the
 * container returns an IPv6 literal without brackets (#959).
 */
class ServletCallHostTestCase {

    /**
     * Returns a GET request on the given path, with the given "Host" header
     * and the given server name, as a servlet container would return them.
     */
    private static HttpServletRequest request(String hostHeader,
            String serverName, String path) {
        return (HttpServletRequest) Proxy.newProxyInstance(
                ServletCallHostTestCase.class.getClassLoader(),
                new Class<?>[] { HttpServletRequest.class },
                (proxy, method, args) -> {
                    switch (method.getName()) {
                    case "getHeaderNames":
                        return Collections.enumeration(Collections
                                .singletonList("Host"));
                    case "getHeaders":
                        return Collections.enumeration("Host"
                                .equalsIgnoreCase((String) args[0]) ? Collections
                                .singletonList(hostHeader) : Collections
                                .<String> emptyList());
                    case "getHeader":
                        return "Host".equalsIgnoreCase((String) args[0]) ? hostHeader
                                : null;
                    case "getServerName":
                        return serverName;
                    case "getScheme":
                        return "http";
                    case "getMethod":
                        return "GET";
                    case "getProtocol":
                        return "HTTP/1.1";
                    case "getRequestURI":
                        return path;
                    case "getQueryString":
                        return null;
                    default:
                        throw new UnsupportedOperationException(
                                method.getName());
                    }
                });
    }

    private static HttpRequest toRestletRequest(String hostHeader,
            String serverName) {
        ServletCall call = new ServletCall("0:0:0:0:0:0:0:1", 8080, request(
                hostHeader, serverName, "/api/items"), null);
        return new HttpRequest(new Context(), call);
    }

    @Test
    void bracketsAnUnbracketedIpv6ServerName() {
        HttpRequest request = toRestletRequest("[::1]:8080", "::1");

        assertEquals("http://[::1]:8080", request.getHostRef().toString());
        Reference resourceRef = request.getResourceRef();
        assertEquals("http://[::1]:8080/api/items", resourceRef.toString());
        assertEquals("[::1]", resourceRef.getHostDomain());
        assertEquals(8080, resourceRef.getHostPort());
        assertEquals("/api/items", resourceRef.getPath());
    }

    @Test
    void keepsABracketedIpv6ServerName() {
        HttpRequest request = toRestletRequest("[::1]:8080", "[::1]");

        assertEquals("http://[::1]:8080", request.getHostRef().toString());
        assertEquals("[::1]", request.getResourceRef().getHostDomain());
        assertEquals(8080, request.getResourceRef().getHostPort());
    }

    @Test
    void bracketsAnIpv6ServerNameOnTheDefaultPort() {
        HttpRequest request = toRestletRequest("[2001:db8::7]",
                "2001:db8::7");

        assertEquals("http://[2001:db8::7]", request.getHostRef().toString());
        assertEquals("[2001:db8::7]", request.getResourceRef()
                .getHostDomain());
        assertEquals(-1, request.getResourceRef().getHostPort());
    }

    @Test
    void keepsADomainNameOrAnIpv4ServerName() {
        assertEquals("http://example.com:8080",
                toRestletRequest("example.com:8080", "example.com")
                        .getHostRef().toString());
        assertEquals("http://192.0.2.1:8080",
                toRestletRequest("192.0.2.1:8080", "192.0.2.1")
                        .getHostRef().toString());
    }

    @Test
    void toUriHost() {
        assertNull(ServletCall.toUriHost(null));
        assertEquals("", ServletCall.toUriHost(""));
        assertEquals("localhost", ServletCall.toUriHost("localhost"));
        assertEquals("127.0.0.1", ServletCall.toUriHost("127.0.0.1"));
        assertEquals("[::1]", ServletCall.toUriHost("::1"));
        assertEquals("[::1]", ServletCall.toUriHost("[::1]"));
        assertEquals("[0:0:0:0:0:0:0:1]",
                ServletCall.toUriHost("0:0:0:0:0:0:0:1"));
        assertEquals("[::ffff:192.0.2.1]",
                ServletCall.toUriHost("::ffff:192.0.2.1"));
        // RFC 6874: the zone ID separator is written "%25" in a URI
        assertEquals("[fe80::1%25eth0]", ServletCall.toUriHost("fe80::1%eth0"));
        assertEquals("[fe80::1%25eth0]",
                ServletCall.toUriHost("[fe80::1%25eth0]"));
    }

    @Test
    void keepsTheServerAndClientAddressesUnbracketed() {
        // Addresses are not URI hosts: the other connectors and the virtual
        // hosts use them without brackets
        HttpServletRequest servletRequest = (HttpServletRequest) Proxy
                .newProxyInstance(
                        ServletCallHostTestCase.class.getClassLoader(),
                        new Class<?>[] { HttpServletRequest.class },
                        (proxy, method, args) -> {
                            switch (method.getName()) {
                            case "getLocalAddr":
                                return "0:0:0:0:0:0:0:1";
                            case "getRemoteAddr":
                                return "::1";
                            default:
                                throw new UnsupportedOperationException(
                                        method.getName());
                            }
                        });
        ServletCall call = new ServletCall("0:0:0:0:0:0:0:1", 8080,
                servletRequest, null);

        assertEquals("0:0:0:0:0:0:0:1", call.getServerAddress());
        assertEquals("::1", call.getClientAddress());
    }

    @Test
    void stripsTheBracketsOfTheServerAndClientAddresses() {
        // Jetty 12 brackets the IPv6 addresses it returns (#1949)
        HttpServletRequest servletRequest = (HttpServletRequest) Proxy
                .newProxyInstance(
                        ServletCallHostTestCase.class.getClassLoader(),
                        new Class<?>[] { HttpServletRequest.class },
                        (proxy, method, args) -> {
                            switch (method.getName()) {
                            case "getLocalAddr":
                                return "[0:0:0:0:0:0:0:1]";
                            case "getRemoteAddr":
                                return "[fe80:0:0:0:0:0:0:1%eth0]";
                            default:
                                throw new UnsupportedOperationException(
                                        method.getName());
                            }
                        });
        ServletCall call = new ServletCall("0:0:0:0:0:0:0:1", 8080,
                servletRequest, null);

        assertEquals("0:0:0:0:0:0:0:1", call.getServerAddress());
        assertEquals("fe80:0:0:0:0:0:0:1%eth0", call.getClientAddress());
    }

    @Test
    void toAddress() {
        assertNull(ServletCall.toAddress(null));
        assertEquals("", ServletCall.toAddress(""));
        assertEquals("[", ServletCall.toAddress("["));
        assertEquals("", ServletCall.toAddress("[]"));
        assertEquals("127.0.0.1", ServletCall.toAddress("127.0.0.1"));
        assertEquals("::1", ServletCall.toAddress("::1"));
        assertEquals("::1", ServletCall.toAddress("[::1]"));
    }
}
