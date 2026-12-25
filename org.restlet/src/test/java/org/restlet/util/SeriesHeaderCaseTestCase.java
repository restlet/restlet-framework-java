/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.util;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.Form;
import org.restlet.data.Header;
import org.restlet.data.Parameter;

/**
 * HTTP header names are case-insensitive: the name lookups of a {@code Series<Header>}, in
 * particular {@code Message.getHeaders()}, ignore the case by default (#1261). The other series,
 * such as a {@link Form}, keep comparing the names exactly.
 */
class SeriesHeaderCaseTestCase {

    private static Series<Header> headers() {
        Series<Header> headers = new Series<>(Header.class);
        headers.add("content-type", "text/plain");
        headers.add("X-Custom", "a");
        headers.add("x-custom", "b");
        return headers;
    }

    @Test
    void getFirst_ignoresTheCaseOfHeaderNames() {
        assertEquals("text/plain", headers().getFirst("Content-Type").getValue());
        assertEquals("text/plain", headers().getFirst("CONTENT-TYPE").getValue());
        assertNull(headers().getFirst("Content-Length"));
    }

    @Test
    void getFirstValue_ignoresTheCaseOfHeaderNames() {
        assertEquals("text/plain", headers().getFirstValue("Content-Type"));
        assertEquals("a", headers().getFirstValue("X-CUSTOM"));
        assertEquals("fallback", headers().getFirstValue("Content-Length", "fallback"));
        assertEquals("text/plain", headers().getFirstValue("Content-Type", "fallback"));
    }

    @Test
    void getValuesArray_ignoresTheCaseOfHeaderNames() {
        assertArrayEquals(new String[] {"a", "b"}, headers().getValuesArray("x-CUSTOM"));
        assertArrayEquals(
                new String[] {"fallback"}, headers().getValuesArray("Content-Length", "fallback"));
    }

    @Test
    void subList_byName_ignoresTheCaseOfHeaderNames() {
        assertEquals(2, headers().subList("X-CUSTOM").size());
    }

    @Test
    void removeAll_ignoresTheCaseOfHeaderNames() {
        Series<Header> headers = headers();

        assertTrue(headers.removeAll("X-CUSTOM"));

        assertEquals(1, headers.size());
        assertEquals("content-type", headers.get(0).getName());
    }

    @Test
    void removeFirst_ignoresTheCaseOfHeaderNames() {
        Series<Header> headers = headers();

        assertTrue(headers.removeFirst("X-CUSTOM"));

        assertEquals(2, headers.size());
        assertEquals("b", headers.getFirstValue("x-custom"));
    }

    @Test
    void set_replacesTheHeaderWhateverItsCase() {
        Series<Header> headers = headers();

        headers.set("Content-Type", "text/html");
        headers.set("X-CUSTOM", "c");

        assertEquals(2, headers.size());
        assertEquals("text/html", headers.getFirstValue("content-type"));
        assertEquals("c", headers.getFirstValue("x-custom"));
    }

    @Test
    void getNames_hasOneEntryPerHeaderName() {
        Set<String> names = headers().getNames();

        assertEquals(2, names.size());
        assertTrue(names.contains("CONTENT-TYPE"));
        assertTrue(names.contains("x-CUSTOM"));
    }

    @Test
    void explicitFlag_keepsItsMeaning() {
        assertNull(headers().getFirst("Content-Type", false));
        assertEquals("text/plain", headers().getFirst("content-type", false).getValue());
        assertEquals("text/plain", headers().getFirst("Content-Type", true).getValue());
        assertFalse(headers().removeAll("Content-Type", false));
        assertEquals(2, headers().getValuesArray("X-CUSTOM", true).length);
        assertEquals(0, headers().getValuesArray("X-CUSTOM", false).length);
    }

    @Test
    void copiesKeepTheCasePolicy() {
        Series<Header> sub = headers().subList(0, 3);
        Series<? extends NamedValue<String>> readOnly = Series.unmodifiableSeries(headers());

        assertEquals("text/plain", sub.getFirstValue("Content-Type"));
        assertEquals("text/plain", readOnly.getFirstValue("Content-Type"));
        assertEquals("a", headers().subList("x-custom").getFirstValue("X-Custom"));
    }

    @Test
    void getValuesMap_hasOneEntryPerHeaderName() {
        var map = headers().getValuesMap();

        assertEquals(2, map.size());
        assertEquals("text/plain", map.get("content-type"));
        assertEquals("a", map.get("X-Custom"));
    }

    @Test
    void constructorFlag_chooseTheCasePolicy() {
        Series<Header> exact = new Series<>(Header.class, false);
        exact.add("Content-Type", "text/plain");
        Series<Parameter> relaxed = new Series<>(Parameter.class, true);
        relaxed.add("Id", "1");

        assertNull(exact.getFirst("content-type"));
        assertEquals("text/plain", exact.getFirstValue("Content-Type"));
        assertEquals("1", relaxed.getFirstValue("id"));
        assertEquals(Set.of("Id"), relaxed.getNames());
    }

    @Test
    void constructorFlag_isKeptByTheCopies() {
        Series<Parameter> relaxed = new Series<>(Parameter.class, true);
        relaxed.add("Id", "1");
        Series<Header> exact = new Series<>(Header.class, false);
        exact.add("Content-Type", "text/plain");

        assertEquals("1", relaxed.subList(0, 1).getFirstValue("id"));
        assertEquals("1", relaxed.subList("ID").getFirstValue("id"));
        assertEquals("1", Series.unmodifiableSeries(relaxed).getFirstValue("id"));
        assertNull(exact.subList(0, 1).getFirstValue("content-type"));
        assertNull(Series.unmodifiableSeries(exact).getFirstValue("content-type"));
    }

    @Test
    void messageHeaders_ignoreTheCaseOfHeaderNames() {
        Request request = new Request();
        request.getHeaders().add("x-forwarded-for", "10.0.0.1");
        Response response = new Response(request);
        response.getHeaders().add("x-request-id", "42");

        assertEquals("10.0.0.1", request.getHeaders().getFirstValue("X-Forwarded-For"));
        assertEquals("42", response.getHeaders().getFirstValue("X-Request-Id"));
    }

    /** The other series are not concerned: a query parameter {@code Id} is not {@code id}. */
    @Test
    void formAndParameterSeries_stayCaseSensitive() {
        Form form = new Form("Id=1&id=2");
        Series<Parameter> parameters = new Series<>(Parameter.class);
        parameters.add("Id", "1");

        assertEquals("1", form.getFirstValue("Id"));
        assertEquals("2", form.getFirstValue("id"));
        assertNull(form.getFirstValue("ID"));
        assertEquals(List.of("1").toString(), List.of(form.getValuesArray("Id")).toString());
        assertNull(parameters.getFirst("id"));
        assertEquals(1, form.subList("Id").size());
        assertEquals(Set.of("Id", "id"), form.getNames());
    }

    /**
     * Unchanged here, it is the subject of #1871: this name-only lookup always ignored the case.
     */
    @Test
    void getValues_keepsIgnoringTheCaseOnEverySeries() {
        assertEquals("1,2", new Form("Id=1&id=2").getValues("ID"));
        assertEquals("a,b", headers().getValues("X-CUSTOM"));
    }
}
