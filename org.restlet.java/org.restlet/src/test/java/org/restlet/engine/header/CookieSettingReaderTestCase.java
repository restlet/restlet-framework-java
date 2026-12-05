/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.engine.header;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.restlet.data.CookieSetting;

class CookieSettingReaderTestCase {

    /** A date too far away for an {@code int} number of seconds is capped (#1789). */
    @Test
    void read_expiresInTheYear9999_capsMaxAge() {
        CookieSetting cookieSetting =
                CookieSettingReader.read("name=value; expires=Fri, 31 Dec 9999 23:59:59 GMT");
        assertEquals(Integer.MAX_VALUE, cookieSetting.getMaxAge());
    }

    @Test
    void read_expiresInTheYear2100_capsMaxAge() {
        CookieSetting cookieSetting =
                CookieSettingReader.read("name=value; expires=Fri, 01 Jan 2100 00:00:00 GMT");
        assertEquals(Integer.MAX_VALUE, cookieSetting.getMaxAge());
    }

    @Test
    void read_expiresInOneHour_givesAboutThatManySeconds() {
        java.util.Date future = new java.util.Date(System.currentTimeMillis() + 3_600_000L);
        String expires =
                org.restlet.engine.util.DateUtils.format(
                        future, org.restlet.engine.util.DateUtils.FORMAT_RFC_1123.get(0));
        int maxAge = CookieSettingReader.read("name=value; expires=" + expires).getMaxAge();
        assertTrue(maxAge > 3_500 && maxAge <= 3_600, String.valueOf(maxAge));
    }

    @Test
    void read_expiresInThePast_givesZero() {
        CookieSetting cookieSetting =
                CookieSettingReader.read("name=value; expires=Thu, 01 Jan 1970 00:00:00 GMT");
        assertEquals(0, cookieSetting.getMaxAge());
    }

    private static final String DATE_HEADER = "name=value; expires=";

    /** The ways of writing 21 October 2037, 07:28:00 GMT (RFC 6265 section 5.1.1, #1793). */
    @ParameterizedTest
    @ValueSource(
            strings = {
                // The three HTTP date formats
                "Wed, 21 Oct 2037 07:28:00 GMT",
                "Wednesday, 21-Oct-37 07:28:00 GMT",
                "Wed Oct 21 07:28:00 2037",
                // Other forms that the RFC accepts
                "Wed, 21 Oct 37 07:28:00 GMT",
                "21 Oct 2037 07:28:00 GMT",
                "Wed, 21 Oct 2037 07:28:00",
                "07:28:00 2037 oct 21",
                "Wed, 21 OCTOBER 2037 07:28:00 GMT",
                // The time zone is not read
                "Wed, 21 Oct 2037 07:28:00 PST",
                "Wed, 21 Oct 2037 07:28:00 +0100"
            })
    void read_expiresDate_givesTheSecondsUntilThatInstant(String date) {
        assertExpiresAt("2037-10-21T07:28:00Z", date);
    }

    /** Two digit years: 70 to 99 are in the 1900s, 0 to 69 in the 2000s. */
    @Test
    void read_twoDigitYear_isSplitAt70() {
        assertExpiresAt("2050-10-21T07:28:00Z", "Friday, 21-Oct-50 07:28:00 GMT");
        assertExpiresAt("2069-10-21T07:28:00Z", "Monday, 21-Oct-69 07:28:00 GMT");
        assertEquals(0, read("Wednesday, 21-Oct-70 07:28:00 GMT").getMaxAge());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "Wed, 32 Oct 2037 07:28:00 GMT",
                "Wed, 00 Oct 2037 07:28:00 GMT",
                "Tue, 31 Feb 2037 07:28:00 GMT",
                "Wed, 21 Oct 2037 24:00:00 GMT",
                "Wed, 21 Oct 2037 07:60:00 GMT",
                "Wed, 21 Oct 2037 07:28:60 GMT",
                "Wed, 21 Oct 1600 07:28:00 GMT",
                "Wed, 21 Oct 2037 GMT",
                "Wed, 21 Oct 07:28:00 GMT",
                "Wed, 21 2037 07:28:00 GMT",
                "Oct 2037 07:28:00 GMT",
                "not-a-date"
            })
    void read_impossibleOrIncompleteDate_isIgnored(String date) {
        assertEquals(-1, read(date).getMaxAge());
    }

    private static CookieSetting read(String date) {
        return CookieSettingReader.read(DATE_HEADER + date);
    }

    private static void assertExpiresAt(String instant, String date) {
        long expected =
                java.time.Duration.between(
                                java.time.Instant.now(), java.time.Instant.parse(instant))
                        .getSeconds();
        int maxAge = read(date).getMaxAge();
        assertTrue(Math.abs(maxAge - expected) <= 5, date + " -> " + maxAge);
    }

    /** RFC 6265 section 5.3: "Max-Age" decides, wherever "Expires" stands (#1800). */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "name=value; Max-Age=60; Expires=Wed, 21 Oct 2037 07:28:00 GMT",
                "name=value; Expires=Wed, 21 Oct 2037 07:28:00 GMT; Max-Age=60",
                "name=value; Max-Age=60; Expires=not-a-date"
            })
    void read_maxAgeAndExpires_maxAgeWins(String header) {
        assertEquals(60, CookieSettingReader.read(header).getMaxAge());
    }

    /** An unreadable "Max-Age" gives the largest value, and still decides. */
    @Test
    void read_unreadableMaxAgeThenExpires_maxAgeWins() {
        CookieSetting cookieSetting =
                CookieSettingReader.read(
                        "name=value; Max-Age=abc; Expires=Thu, 01 Jan 1970 00:00:00 GMT");
        assertEquals(Integer.MAX_VALUE, cookieSetting.getMaxAge());
    }
}
