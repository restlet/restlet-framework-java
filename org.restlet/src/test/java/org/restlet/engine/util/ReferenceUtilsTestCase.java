/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.engine.util;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.restlet.Request;
import org.restlet.data.Header;
import org.restlet.data.Method;
import org.restlet.data.Reference;
import org.restlet.engine.header.HeaderConstants;
import org.restlet.util.Series;

class ReferenceUtilsTestCase {

    @Test
    void update_withoutChallengeResponse_returnsAbsoluteReferenceUnchanged() {
        Request request = new Request(Method.GET, "https://example.com/path");
        Reference result = ReferenceUtils.update(request.getResourceRef(), request);
        assertEquals("https://example.com/path", result.toString());
    }

    @Test
    void format_notProxied_returnsPathAndQuery() {
        Request request = new Request(Method.GET, "https://example.com/path?a=b");
        String result = ReferenceUtils.format(request.getResourceRef(), false, request);
        assertEquals("/path?a=b", result);
    }

    @Test
    void format_notProxiedWithoutQuery_returnsPathOnly() {
        Request request = new Request(Method.GET, "https://example.com/path");
        String result = ReferenceUtils.format(request.getResourceRef(), false, request);
        assertEquals("/path", result);
    }

    @Test
    void format_notProxiedWithEmptyPath_returnsRootSlash() {
        Request request = new Request(Method.GET, "https://example.com");
        String result = ReferenceUtils.format(request.getResourceRef(), false, request);
        assertEquals("/", result);
    }

    @Test
    void format_proxied_returnsFullIdentifier() {
        Request request = new Request(Method.GET, "https://example.com/path?a=b");
        String result = ReferenceUtils.format(request.getResourceRef(), true, request);
        assertEquals("https://example.com/path?a=b", result);
    }

    @Test
    void getOriginalRef_withNullHeaders_returnsTargetRef() {
        Reference resourceRef = new Reference("https://example.com/path");
        Reference result = ReferenceUtils.getOriginalRef(resourceRef, null);
        assertEquals("https://example.com/path", result.toString());
    }

    @Test
    void getOriginalRef_withForwardedHeaders_updatesPortAndScheme() {
        Reference resourceRef = new Reference("https://example.com/path");
        Series<Header> headers = new Series<>(Header.class);
        headers.add(HeaderConstants.HEADER_X_FORWARDED_PORT, "8443");
        headers.add(HeaderConstants.HEADER_X_FORWARDED_PROTO, "https");

        Reference result = ReferenceUtils.getOriginalRef(resourceRef, headers);

        assertEquals(8443, result.getHostPort());
        assertEquals("https", result.getScheme());
    }

    @Test
    void getOriginalRef_withoutForwardedHeaders_leavesReferenceUnchanged() {
        Reference resourceRef = new Reference("https://example.com/path");
        Series<Header> headers = new Series<>(Header.class);

        Reference result = ReferenceUtils.getOriginalRef(resourceRef, headers);

        assertEquals("https", result.getScheme());
    }

    @ParameterizedTest(name = "{0} / {1}")
    @CsvSource({
        "x-forwarded-proto, x-forwarded-port",
        "X-FORWARDED-PROTO, X-FORWARDED-PORT",
        "X-forwarded-Proto, X-forwarded-Port"
    })
    void getOriginalRef_withForwardedHeadersInAnyCase_updatesPortAndScheme(
            String protoName, String portName) {
        Reference resourceRef = new Reference("http://example.com/path");
        Series<Header> headers = new Series<>(Header.class);
        headers.add(protoName, "https");
        headers.add(portName, "8443");

        Reference result = ReferenceUtils.getOriginalRef(resourceRef, headers);

        assertEquals("https", result.getScheme());
        assertEquals(8443, result.getHostPort());
    }

    @ParameterizedTest(name = "[{0}]")
    @ValueSource(strings = {"443,80", "443, 80", " 443 ,80", "443,foo", "443,,"})
    void getOriginalRef_withForwardedPortList_usesFirstEntry(String value) {
        Reference resourceRef = new Reference("http://example.com:8080/path");
        Series<Header> headers = new Series<>(Header.class);
        headers.add(HeaderConstants.HEADER_X_FORWARDED_PORT, value);

        Reference result = ReferenceUtils.getOriginalRef(resourceRef, headers);

        assertEquals(443, result.getHostPort());
    }

    @ParameterizedTest(name = "[{0}]")
    @ValueSource(
            strings = {
                "",
                " ",
                ",443",
                " ,443",
                "foo",
                "foo,bar,?",
                "0",
                "65536",
                "99999999999",
                "-1",
                "+443",
                "44 3",
                "0x1BB",
                "443.0"
            })
    void getOriginalRef_withInvalidForwardedPort_leavesPortUnchanged(String value) {
        Reference resourceRef = new Reference("http://example.com:8080/path");
        Series<Header> headers = new Series<>(Header.class);
        headers.add(HeaderConstants.HEADER_X_FORWARDED_PORT, value);
        headers.add(HeaderConstants.HEADER_X_FORWARDED_PROTO, "https");

        Reference result = ReferenceUtils.getOriginalRef(resourceRef, headers);

        assertEquals(8080, result.getHostPort());
        assertEquals("https", result.getScheme());
    }

    @Test
    void getOriginalRef_withForwardedPortBounds_updatesPort() {
        Reference resourceRef = new Reference("http://example.com:8080/path");
        Series<Header> headers = new Series<>(Header.class);
        headers.add(HeaderConstants.HEADER_X_FORWARDED_PORT, "65535");
        assertEquals(65535, ReferenceUtils.getOriginalRef(resourceRef, headers).getHostPort());

        headers.set(HeaderConstants.HEADER_X_FORWARDED_PORT, "00001");
        assertEquals(1, ReferenceUtils.getOriginalRef(resourceRef, headers).getHostPort());
    }

    @ParameterizedTest(name = "[{0}]")
    @ValueSource(strings = {"https,http", "https, http", " https ,http", "https,", "https,,http"})
    void getOriginalRef_withForwardedProtoList_usesFirstEntry(String value) {
        Reference resourceRef = new Reference("http://example.com/path");
        Series<Header> headers = new Series<>(Header.class);
        headers.add(HeaderConstants.HEADER_X_FORWARDED_PROTO, value);

        Reference result = ReferenceUtils.getOriginalRef(resourceRef, headers);

        assertEquals("https", result.getScheme());
    }

    @ParameterizedTest(name = "[{0}]")
    @ValueSource(strings = {"", " ", ",https", "ht tp", "1https", "https:", "?", "-https"})
    void getOriginalRef_withInvalidForwardedProto_leavesSchemeUnchanged(String value) {
        Reference resourceRef = new Reference("http://example.com/path");
        Series<Header> headers = new Series<>(Header.class);
        headers.add(HeaderConstants.HEADER_X_FORWARDED_PROTO, value);
        headers.add(HeaderConstants.HEADER_X_FORWARDED_PORT, "8443");

        Reference result = ReferenceUtils.getOriginalRef(resourceRef, headers);

        assertEquals("http", result.getScheme());
        assertEquals(8443, result.getHostPort());
    }
}
