/**
 * Copyright 2005-2026 Qlik
 * <p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 * <p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.crypto;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.restlet.data.ChallengeResponse;
import org.restlet.data.ChallengeScheme;

/** Unit test for the encryption of the credentials cookie of {@link CookieAuthenticator}. */
class CookieAuthenticatorCipherTestCase {

    private static final byte[] KEY = "MyExtraSecretKey".getBytes(StandardCharsets.UTF_8);

    /** Built from the description of the format with plain JDK calls, so that it can't drift. */
    private static final String REFERENCE_COOKIE =
            "AXNhbHQtb2YtMTYtYnl0ZXNub25jZS0xMi1ieXR4Pqjx1ChKzwLeFiRUjO1WGGOSCyQcwPF2fO3CHtOrjsnN18YjQyNXIksgypzGtQ==";

    /** The same content encrypted with "AES", which has no integrity protection. */
    private static final String AES_COOKIE = "+eTeWoNnTAnSaT1Ad5i+1tg9ZzFY6Ear18jTXNHD6cQ=";

    @Test
    void defaultAlgorithm_isStillAes() {
        CookieAuthenticator guard = new CookieAuthenticator(null, "realm", KEY);

        assertEquals("AES", guard.getEncryptAlgorithm());
        assertNotNull(guard.parseCredentials(AES_COOKIE));
    }

    @Test
    void referenceCookie_isRead() {
        ChallengeResponse credentials = newGuard().parseCredentials(REFERENCE_COOKIE);

        assertNotNull(credentials);
        assertEquals(1700000000000L, credentials.getTimeIssued());
        assertEquals("scott", credentials.getIdentifier());
        assertArrayEquals("tiger".toCharArray(), credentials.getSecret());
    }

    @Test
    void formattedCredentials_areReadBack() throws Exception {
        CookieAuthenticator guard = newGuard();

        ChallengeResponse credentials =
                guard.parseCredentials(newCookie(guard, "scott", "tiger"));

        assertEquals("scott", credentials.getIdentifier());
        assertArrayEquals("tiger".toCharArray(), credentials.getSecret());
    }

    @Test
    void sameCredentials_giveUnrelatedCookies() throws Exception {
        CookieAuthenticator guard = newGuard();

        byte[] first = decode(newCookie(guard, "scott", "a-rather-long-secret-of-scott"));
        byte[] second = decode(newCookie(guard, "scott", "a-rather-long-secret-of-scott"));

        assertFalse(
                Arrays.equals(
                        Arrays.copyOfRange(first, first.length - 16, first.length),
                        Arrays.copyOfRange(second, second.length - 16, second.length)));
    }

    @Test
    void anyAlteredByte_isRejected() throws Exception {
        CookieAuthenticator guard = newGuard();
        byte[] cookie = decode(newCookie(guard, "scott", "a-rather-long-secret-of-scott"));

        for (int i = 0; i < cookie.length; i++) {
            byte[] altered = cookie.clone();
            altered[i] ^= 1;

            assertNull(guard.parseCredentials(encode(altered)), "byte " + i);
        }
    }

    @Test
    void partOfAnotherCookie_isRejected() throws Exception {
        CookieAuthenticator guard = newGuard();
        byte[] other = decode(newCookie(guard, "alfred", "password"));
        byte[] cookie = decode(newCookie(guard, "alice", "password"));
        System.arraycopy(other, 0, cookie, 0, 16);

        assertNull(guard.parseCredentials(encode(cookie)));
    }

    @Test
    void unreadableValues_areRejected() throws Exception {
        CookieAuthenticator guard = newGuard();
        byte[] cookie = decode(newCookie(guard, "scott", "tiger"));

        assertNull(guard.parseCredentials(""));
        assertNull(guard.parseCredentials("not base64!"));
        assertNull(guard.parseCredentials("AQ=="));
        assertNull(guard.parseCredentials(encode(Arrays.copyOf(cookie, cookie.length - 1))));
        assertNull(guard.parseCredentials(encode(Arrays.copyOf(cookie, 20))));
    }

    @Test
    void anotherKey_isRejected() throws Exception {
        String cookie = newCookie(newGuard(), "scott", "tiger");
        CookieAuthenticator other = newGuard();
        other.setEncryptSecretKey("AnotherSecretKey".getBytes(StandardCharsets.UTF_8));

        assertNull(other.parseCredentials(cookie));
    }

    @Test
    void shortKey_isRefused() {
        CookieAuthenticator guard = newGuard();
        guard.setEncryptSecretKey("too-short".getBytes(StandardCharsets.UTF_8));

        assertThrows(GeneralSecurityException.class, () -> newCookie(guard, "scott", "tiger"));
    }

    @Test
    void aesCookie_isRejectedOnceAesGcmIsSelected() {
        assertNull(newGuard().parseCredentials(AES_COOKIE));
    }

    @Test
    void aesCookie_isReadWithAes() {
        CookieAuthenticator guard = newGuard();
        guard.setEncryptAlgorithm("AES");

        assertEquals("scott", guard.parseCredentials(AES_COOKIE).getIdentifier());
    }

    private static CookieAuthenticator newGuard() {
        CookieAuthenticator guard = new CookieAuthenticator(null, "realm", KEY);
        guard.setEncryptAlgorithm("AES/GCM/NoPadding");
        return guard;
    }

    private static String newCookie(CookieAuthenticator guard, String identifier, String secret)
            throws GeneralSecurityException {
        return guard.formatCredentials(
                new ChallengeResponse(ChallengeScheme.HTTP_COOKIE, identifier, secret));
    }

    private static byte[] decode(String cookie) {
        return Base64.getDecoder().decode(cookie);
    }

    private static String encode(byte[] cookie) {
        return Base64.getEncoder().encodeToString(cookie);
    }
}
