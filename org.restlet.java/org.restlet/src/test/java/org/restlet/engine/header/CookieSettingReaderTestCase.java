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
}
