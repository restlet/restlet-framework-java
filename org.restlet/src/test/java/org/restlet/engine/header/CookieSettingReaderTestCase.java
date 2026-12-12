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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.restlet.data.CookieSetting;
import org.restlet.data.SameSite;

class CookieSettingReaderTestCase {

    @Test
    void read_nameAndValue_parsesBoth() {
        CookieSetting cookieSetting = CookieSettingReader.read("name=value");
        assertEquals("name", cookieSetting.getName());
        assertEquals("value", cookieSetting.getValue());
    }

    @Test
    void read_emptyHeader_returnsNull() {
        assertNull(CookieSettingReader.read(""));
    }

    @Test
    void read_dollarPrefixedAttribute_isSkipped() {
        CookieSetting cookieSetting = CookieSettingReader.read("$Version=1; name=value");
        assertEquals("name", cookieSetting.getName());
    }

    @Test
    void read_path_setsPath() {
        CookieSetting cookieSetting = CookieSettingReader.read("name=value; path=/app");
        assertEquals("/app", cookieSetting.getPath());
    }

    @Test
    void read_domain_setsDomain() {
        CookieSetting cookieSetting = CookieSettingReader.read("name=value; domain=example.com");
        assertEquals("example.com", cookieSetting.getDomain());
    }

    @Test
    void read_legacyAttributes_areIgnored() {
        CookieSetting cookieSetting =
                CookieSettingReader.read(
                        "name=\"value\"; Version=\"1\"; Comment=hello; CommentURL=http://x; Discard; Port=80; Path=\"/app\"");
        assertEquals("name", cookieSetting.getName());
        assertEquals("value", cookieSetting.getValue());
        assertEquals("/app", cookieSetting.getPath());
        assertEquals(-1, cookieSetting.getMaxAge());
    }

    @Test
    void read_validMaxAge_setsMaxAge() {
        CookieSetting cookieSetting = CookieSettingReader.read("name=value; max-age=3600");
        assertEquals(3600, cookieSetting.getMaxAge());
    }

    @Test
    void read_secureFlag_setsSecureTrue() {
        CookieSetting cookieSetting = CookieSettingReader.read("name=value; secure");
        assertTrue(cookieSetting.isSecure());
    }

    @Test
    void read_httpOnlyFlag_setsAccessRestrictedTrue() {
        CookieSetting cookieSetting = CookieSettingReader.read("name=value; httpOnly");
        assertTrue(cookieSetting.isAccessRestricted());
    }

    @Test
    void read_sameSite_setsSameSite() {
        assertEquals(
                SameSite.STRICT,
                CookieSettingReader.read("name=value; SameSite=Strict").getSameSite());
        assertEquals(
                SameSite.NONE, CookieSettingReader.read("name=value; samesite=none").getSameSite());
        assertNull(CookieSettingReader.read("name=value; SameSite=bogus").getSameSite());
        assertNull(CookieSettingReader.read("name=value").getSameSite());
    }

    @Test
    void read_maxAgeAndExpires_maxAgeWinsWhateverTheOrder() {
        String expires =
                org.restlet.engine.util.DateUtils.format(
                        new java.util.Date(System.currentTimeMillis() + 7_200_000L),
                        org.restlet.engine.util.DateUtils.FORMAT_RFC_1123.getFirst());
        assertEquals(
                60,
                CookieSettingReader.read("name=value; Max-Age=60; Expires=" + expires).getMaxAge());
        assertEquals(
                60,
                CookieSettingReader.read("name=value; Expires=" + expires + "; Max-Age=60")
                        .getMaxAge());
    }

    @Test
    void roundTrip_writtenCookieSetting_isReadBack() {
        CookieSetting written =
                new CookieSetting("id", "123", "/app", "example.com", 600, true, true);
        written.setSameSite(SameSite.LAX);
        CookieSetting read = CookieSettingReader.read(CookieSettingWriter.write(written));
        assertEquals(written, read);
    }

    @Test
    void read_unknownAttribute_isIgnored() {
        CookieSetting cookieSetting = CookieSettingReader.read("name=value; unknown=foo");
        assertEquals("name", cookieSetting.getName());
    }

    @Test
    void read_validExpiresDate_setsPositiveMaxAge() {
        java.util.Date future = new java.util.Date(System.currentTimeMillis() + 3_600_000L);
        String expires =
                org.restlet.engine.util.DateUtils.format(
                        future, org.restlet.engine.util.DateUtils.FORMAT_RFC_1123.getFirst());
        CookieSetting cookieSetting = CookieSettingReader.read("name=value; expires=" + expires);
        assertTrue(cookieSetting.getMaxAge() > 0);
    }

    @Test
    void read_invalidExpiresDate_leavesMaxAgeAtDefault() {
        CookieSetting cookieSetting = CookieSettingReader.read("name=value; expires=not-a-date");
        assertEquals(-1, cookieSetting.getMaxAge());
    }

    @Test
    void read_quotedValue_isUnquoted() {
        CookieSetting cookieSetting = CookieSettingReader.read("name=\"quoted value\"");
        assertEquals("quoted value", cookieSetting.getValue());
    }

    /**
     * A {@code Max-Age} that cannot be parsed, or an {@code Expires} date too far away for an
     * {@code int} number of seconds (#1789), gives the largest {@code maxAge}.
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "name=value; max-age=notanumber",
                "name=value; expires=Fri, 31 Dec 9999 23:59:59 GMT",
                "name=value; expires=Fri, 01 Jan 2100 00:00:00 GMT"
            })
    void read_unrepresentableLifetime_capsMaxAge(String header) {
        assertEquals(Integer.MAX_VALUE, CookieSettingReader.read(header).getMaxAge());
    }

    @Test
    void read_expiresInOneHour_givesAboutThatManySeconds() {
        java.util.Date future = new java.util.Date(System.currentTimeMillis() + 3_600_000L);
        String expires =
                org.restlet.engine.util.DateUtils.format(
                        future, org.restlet.engine.util.DateUtils.FORMAT_RFC_1123.getFirst());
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

    @Test
    void read_partitioned_setsPartitionedInAnyCase() {
        assertTrue(CookieSettingReader.read("name=value; Secure; Partitioned").isPartitioned());
        assertTrue(CookieSettingReader.read("name=value; partitioned").isPartitioned());
        assertFalse(CookieSettingReader.read("name=value").isPartitioned());
    }

    @Test
    void roundTrip_partitioned_isReadBack() {
        CookieSetting written = new CookieSetting("id", "123");
        written.setSecure(true);
        written.setSameSite(SameSite.NONE);
        written.setPartitioned(true);
        assertEquals(written, CookieSettingReader.read(CookieSettingWriter.write(written)));
    }

    @Test
    void relay_partitionedFromABackend_isKeptUntilSwitchedOff() {
        CookieSetting relayed =
                CookieSettingReader.read("sid=1; Secure; SameSite=None; Partitioned");
        assertTrue(CookieSettingWriter.write(relayed).endsWith("; Partitioned"));
        relayed.setPartitioned(false);
        assertFalse(CookieSettingWriter.write(relayed).contains("Partitioned"));
    }
}
