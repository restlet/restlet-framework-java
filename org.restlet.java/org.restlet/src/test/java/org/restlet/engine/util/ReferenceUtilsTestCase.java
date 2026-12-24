/**
 * Copyright 2005-2024 Qlik
 * 
 * The contents of this file is subject to the terms of the Apache 2.0 open
 * source license available at http://www.opensource.org/licenses/apache-2.0
 * 
 * Restlet is a registered trademark of QlikTech International AB.
 */

package org.restlet.engine.util;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.restlet.data.Header;
import org.restlet.data.Reference;
import org.restlet.engine.header.HeaderConstants;
import org.restlet.util.Series;

/**
 * Test {@link ReferenceUtils#getOriginalRef(Reference, Series)} with
 * forwarded headers holding a list or an invalid value.
 */
public class ReferenceUtilsTestCase {

	@ParameterizedTest(name = "[{0}]")
	@ValueSource(strings = { "443,80", "443, 80", " 443 ,80", "443,foo",
			"443,," })
	public void testForwardedPortListUsesFirstEntry(String value) {
		Reference resourceRef = new Reference("http://example.com:8080/path");
		Series<Header> headers = new Series<>(Header.class);
		headers.add(HeaderConstants.HEADER_X_FORWARDED_PORT, value);

		Reference result = ReferenceUtils.getOriginalRef(resourceRef, headers);

		assertEquals(443, result.getHostPort());
	}

	@ParameterizedTest(name = "[{0}]")
	@ValueSource(strings = { "", " ", ",443", " ,443", "foo", "foo,bar,?",
			"0", "65536", "99999999999", "-1", "+443", "44 3", "0x1BB",
			"443.0" })
	public void testInvalidForwardedPortLeavesPortUnchanged(String value) {
		Reference resourceRef = new Reference("http://example.com:8080/path");
		Series<Header> headers = new Series<>(Header.class);
		headers.add(HeaderConstants.HEADER_X_FORWARDED_PORT, value);
		headers.add(HeaderConstants.HEADER_X_FORWARDED_PROTO, "https");

		Reference result = ReferenceUtils.getOriginalRef(resourceRef, headers);

		assertEquals(8080, result.getHostPort());
		assertEquals("https", result.getScheme());
	}

	@Test
	public void testForwardedPortBounds() {
		Reference resourceRef = new Reference("http://example.com:8080/path");
		Series<Header> headers = new Series<>(Header.class);
		headers.add(HeaderConstants.HEADER_X_FORWARDED_PORT, "65535");
		assertEquals(65535,
				ReferenceUtils.getOriginalRef(resourceRef, headers).getHostPort());

		headers.set(HeaderConstants.HEADER_X_FORWARDED_PORT, "00001");
		assertEquals(1,
				ReferenceUtils.getOriginalRef(resourceRef, headers).getHostPort());
	}

	@ParameterizedTest(name = "[{0}]")
	@ValueSource(strings = { "https,http", "https, http", " https ,http",
			"https,", "https,,http" })
	public void testForwardedProtoListUsesFirstEntry(String value) {
		Reference resourceRef = new Reference("http://example.com/path");
		Series<Header> headers = new Series<>(Header.class);
		headers.add(HeaderConstants.HEADER_X_FORWARDED_PROTO, value);

		Reference result = ReferenceUtils.getOriginalRef(resourceRef, headers);

		assertEquals("https", result.getScheme());
	}

	@ParameterizedTest(name = "[{0}]")
	@ValueSource(strings = { "", " ", ",https", "ht tp", "1https", "https:",
			"?", "-https" })
	public void testInvalidForwardedProtoLeavesSchemeUnchanged(String value) {
		Reference resourceRef = new Reference("http://example.com/path");
		Series<Header> headers = new Series<>(Header.class);
		headers.add(HeaderConstants.HEADER_X_FORWARDED_PROTO, value);
		headers.add(HeaderConstants.HEADER_X_FORWARDED_PORT, "8443");

		Reference result = ReferenceUtils.getOriginalRef(resourceRef, headers);

		assertEquals("http", result.getScheme());
		assertEquals(8443, result.getHostPort());
	}

}
