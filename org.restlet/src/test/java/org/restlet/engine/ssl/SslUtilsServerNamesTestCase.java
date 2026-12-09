/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.engine.ssl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.restlet.Context;
import org.restlet.Server;
import org.restlet.data.Protocol;
import org.restlet.engine.connector.HttpsServerHelper;

/** Tests the SSL context factories by server name (#1816). */
class SslUtilsServerNamesTestCase {

    @Test
    void normalizesNames() {
        assertEquals("api.example.com", SslUtils.normalizeServerName("API.Example.COM"));
        assertEquals("*.example.com", SslUtils.normalizeServerName("*.Example.com"));
        assertEquals("localhost", SslUtils.normalizeServerName("localhost"));
        assertEquals("xn--bcher-kva.example", SslUtils.normalizeServerName("bücher.example"));
        assertEquals("*.xn--bcher-kva.example", SslUtils.normalizeServerName("*.Bücher.example"));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "*",
                "*.",
                "a.*.example.com",
                "a*.example.com",
                "**.example.com",
                ".example.com",
                "example.com.",
                "a..example.com",
                "127.0.0.1",
                "::1",
                "[::1]",
                "a_b.example.com",
                "a b.example.com"
            })
    void refusesInvalidNames(String name) {
        assertThrows(IllegalArgumentException.class, () -> SslUtils.normalizeServerName(name));
    }

    private static HttpsServerHelper helper(Object attribute) {
        Context context = new Context();
        if (attribute != null) {
            context.getAttributes().put(SslUtils.SERVER_NAME_SSL_CONTEXT_FACTORIES, attribute);
        }
        return new HttpsServerHelper(new Server(context, Protocol.HTTPS, 0));
    }

    @Test
    void readsTheAttribute() {
        SslContextFactory a = new DefaultSslContextFactory();
        SslContextFactory b = new DefaultSslContextFactory();
        Map<String, SslContextFactory> names = new LinkedHashMap<>();
        names.put("B.example.com", b);
        names.put("*.a.example.com", a);

        Map<String, SslContextFactory> result =
                SslUtils.getServerNameSslContextFactories(helper(names));
        assertEquals(List.of("b.example.com", "*.a.example.com"), List.copyOf(result.keySet()));
        assertSame(b, result.get("b.example.com"));
        assertSame(a, result.get("*.a.example.com"));
        assertThrows(UnsupportedOperationException.class, () -> result.put("c", a));
    }

    @Test
    void anAbsentAttributeMapsNothing() {
        assertTrue(SslUtils.getServerNameSslContextFactories(helper(null)).isEmpty());
    }

    @Test
    void refusesInvalidAttributes() {
        SslContextFactory factory = new DefaultSslContextFactory();
        assertThrows(
                IllegalArgumentException.class,
                () -> SslUtils.getServerNameSslContextFactories(helper("a.example.com")));
        assertThrows(
                IllegalArgumentException.class,
                () -> SslUtils.getServerNameSslContextFactories(helper(Map.of(1, factory))));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        SslUtils.getServerNameSslContextFactories(
                                helper(Map.of("a.example.com", "factory"))));
        Map<String, SslContextFactory> twice = new LinkedHashMap<>();
        twice.put("a.example.com", factory);
        twice.put("A.EXAMPLE.COM", factory);
        assertThrows(
                IllegalArgumentException.class,
                () -> SslUtils.getServerNameSslContextFactories(helper(twice)));
    }
}
