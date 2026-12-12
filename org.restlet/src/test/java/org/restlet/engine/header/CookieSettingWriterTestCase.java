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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.restlet.data.CookieSetting;
import org.restlet.data.SameSite;
import org.restlet.engine.Engine;

class CookieSettingWriterTestCase {

    @Test
    void write_simpleCookie_writesNameEqualsValue() {
        assertEquals("name=value", CookieSettingWriter.write(new CookieSetting("name", "value")));
    }

    @Test
    void write_missingName_throwsIllegalArgumentException() {
        CookieSetting cookieSetting = new CookieSetting("", "value");
        assertThrows(
                IllegalArgumentException.class, () -> CookieSettingWriter.write(cookieSetting));
    }

    @Test
    void write_neverWritesLegacyAttributes() {
        CookieSetting cookieSetting = new CookieSetting("name", "value", "/path", "example.com");
        String result = CookieSettingWriter.write(cookieSetting);
        assertFalse(result.contains("Version"));
        assertFalse(result.contains("Comment"));
        assertFalse(result.contains("Discard"));
        assertFalse(result.contains("\""));
    }

    @Test
    void write_path_isNotQuoted() {
        CookieSetting cookieSetting = new CookieSetting("name", "value", "/path", null);
        assertEquals("name=value; Path=/path", CookieSettingWriter.write(cookieSetting));
    }

    @Test
    void write_maxAge_appendsExpiresAndUnquotedMaxAge() {
        CookieSetting cookieSetting = new CookieSetting("name", "value");
        cookieSetting.setMaxAge(3600);
        String result = CookieSettingWriter.write(cookieSetting);
        assertTrue(result.contains("; Expires="));
        assertTrue(result.endsWith("; Max-Age=3600"));
    }

    @Test
    void write_maxAgeZero_appendsMaxAgeZero() {
        CookieSetting cookieSetting = new CookieSetting("name", "value");
        cookieSetting.setMaxAge(0);
        assertTrue(CookieSettingWriter.write(cookieSetting).contains("; Max-Age=0"));
    }

    @Test
    void write_sessionCookie_appendsNoExpirationAttribute() {
        CookieSetting cookieSetting = new CookieSetting("name", "value");
        cookieSetting.setMaxAge(-1);
        assertEquals("name=value", CookieSettingWriter.write(cookieSetting));
    }

    @Test
    void write_domain_isLowercased() {
        CookieSetting cookieSetting = new CookieSetting("name", "value", null, "EXAMPLE.COM");
        assertTrue(CookieSettingWriter.write(cookieSetting).contains("; Domain=example.com"));
    }

    @Test
    void write_secureFlag_appendsSecure() {
        CookieSetting cookieSetting = new CookieSetting("name", "value");
        cookieSetting.setSecure(true);
        assertTrue(CookieSettingWriter.write(cookieSetting).contains("; Secure"));
    }

    @Test
    void write_accessRestrictedFlag_appendsHttpOnly() {
        CookieSetting cookieSetting = new CookieSetting("name", "value");
        cookieSetting.setAccessRestricted(true);
        assertTrue(CookieSettingWriter.write(cookieSetting).contains("; HttpOnly"));
    }

    @Test
    void write_sameSite_appendsSameSite() {
        CookieSetting cookieSetting = new CookieSetting("name", "value");
        cookieSetting.setSameSite(SameSite.LAX);
        assertEquals("name=value; SameSite=Lax", CookieSettingWriter.write(cookieSetting));
        cookieSetting.setSameSite(SameSite.NONE);
        assertEquals("name=value; SameSite=None", CookieSettingWriter.write(cookieSetting));
    }

    @Test
    void write_listOfCookieSettings_joinsWithSemicolon() {
        List<CookieSetting> settings =
                Arrays.asList(new CookieSetting("a", "1"), new CookieSetting("b", "2"));
        String result = CookieSettingWriter.write(settings);
        assertTrue(result.contains("a=1"));
        assertTrue(result.contains("b=2"));
    }

    @Test
    void write_partitioned_appendsPartitioned() {
        CookieSetting cookieSetting = new CookieSetting("name", "value");
        cookieSetting.setSecure(true);
        cookieSetting.setPartitioned(true);
        assertEquals("name=value; Secure; Partitioned", CookieSettingWriter.write(cookieSetting));
    }

    @Test
    void write_notPartitionedByDefault_appendsNothing() {
        assertFalse(
                CookieSettingWriter.write(new CookieSetting("name", "value"))
                        .contains("Partitioned"));
    }

    @Test
    void write_partitionedWithoutSecure_isWrittenAsIsAndWarns() {
        List<LogRecord> records = new java.util.ArrayList<>();
        Logger logger = Engine.getLogger("org.restlet");
        Handler handler =
                new Handler() {
                    @Override
                    public void publish(LogRecord logRecord) {
                        records.add(logRecord);
                    }

                    @Override
                    public void flush() {
                        // Nothing to flush: the records are kept in a list.
                    }

                    @Override
                    public void close() {
                        // Nothing to release.
                    }
                };
        logger.addHandler(handler);
        try {
            CookieSetting cookieSetting = new CookieSetting("sid", "value");
            cookieSetting.setPartitioned(true);
            assertEquals("sid=value; Partitioned", CookieSettingWriter.write(cookieSetting));
            assertEquals(1, records.size(), records.toString());
            assertEquals(Level.WARNING, records.get(0).getLevel());
            assertEquals("sid", records.get(0).getParameters()[0]);

            records.clear();
            cookieSetting.setSecure(true);
            CookieSettingWriter.write(cookieSetting);
            assertTrue(records.isEmpty(), records.toString());
        } finally {
            logger.removeHandler(handler);
        }
    }

    private static CookieSetting cookie(String name, boolean secure, String path, String domain) {
        CookieSetting cookieSetting = new CookieSetting(name, "v");
        cookieSetting.setSecure(secure);
        cookieSetting.setPath(path);
        cookieSetting.setDomain(domain);
        return cookieSetting;
    }

    @Test
    void problems_plainCookie_hasNone() {
        assertTrue(CookieSettingWriter.problems(cookie("session", false, null, null)).isEmpty());
        assertTrue(
                CookieSettingWriter.problems(cookie("x__Host-a", false, "/a", "d.org")).isEmpty());
    }

    @Test
    void problems_secureCookiePrefix_needsSecure() {
        assertTrue(CookieSettingWriter.problems(cookie("__Secure-id", true, null, null)).isEmpty());
        List<String> problems =
                CookieSettingWriter.problems(cookie("__Secure-id", false, "/a", "d.org"));
        assertEquals(1, problems.size(), problems.toString());
        assertTrue(problems.get(0).contains("__Secure-"), problems.get(0));
    }

    @Test
    void problems_hostCookiePrefix_needsSecurePathSlashAndNoDomain() {
        assertTrue(CookieSettingWriter.problems(cookie("__Host-id", true, "/", null)).isEmpty());
        assertTrue(CookieSettingWriter.problems(cookie("__Host-id", true, "/", "")).isEmpty());
        assertEquals(1, CookieSettingWriter.problems(cookie("__Host-id", false, "/", null)).size());
        assertEquals(1, CookieSettingWriter.problems(cookie("__Host-id", true, "/a", null)).size());
        assertEquals(1, CookieSettingWriter.problems(cookie("__Host-id", true, null, null)).size());
        assertEquals(
                1, CookieSettingWriter.problems(cookie("__Host-id", true, "/", "d.org")).size());
        assertEquals(
                3, CookieSettingWriter.problems(cookie("__Host-id", false, "/a", "d.org")).size());
    }

    @Test
    void problems_prefixIsMatchedIgnoringCase() {
        assertEquals(
                1, CookieSettingWriter.problems(cookie("__SECURE-id", false, null, null)).size());
        assertEquals(1, CookieSettingWriter.problems(cookie("__host-id", false, "/", null)).size());
    }

    @Test
    void problems_partitionedOrSameSiteNoneWithoutSecure_areReported() {
        CookieSetting cookieSetting = cookie("sid", false, null, null);
        cookieSetting.setPartitioned(true);
        cookieSetting.setSameSite(SameSite.NONE);
        assertEquals(2, CookieSettingWriter.problems(cookieSetting).size());
        cookieSetting.setSecure(true);
        assertTrue(CookieSettingWriter.problems(cookieSetting).isEmpty());
        cookieSetting.setSecure(false);
        cookieSetting.setPartitioned(false);
        cookieSetting.setSameSite(SameSite.LAX);
        assertTrue(CookieSettingWriter.problems(cookieSetting).isEmpty());
    }
}
