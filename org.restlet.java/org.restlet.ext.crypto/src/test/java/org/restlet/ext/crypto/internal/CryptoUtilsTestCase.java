/**
 * Copyright 2005-2026 Qlik
 * <p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 * <p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.crypto.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Base64;
import org.junit.jupiter.api.Test;

/** Unit tests for the authenticated encryption of {@link CryptoUtils}. */
class CryptoUtilsTestCase {

    private static final byte[] SECRET_KEY_BYTES =
            "0123456789ABCDEF".getBytes(StandardCharsets.UTF_8);

    @Test
    void encryptThenDecrypt_aesGcm_roundTripsContent() throws GeneralSecurityException {
        byte[] encrypted = CryptoUtils.encrypt(CryptoUtils.AES_GCM, SECRET_KEY_BYTES, "hello, world");

        assertEquals(
                "hello, world", CryptoUtils.decrypt(CryptoUtils.AES_GCM, SECRET_KEY_BYTES, encrypted));
    }

    @Test
    void encryptThenDecrypt_aesGcmBase64Key_roundTripsContent() throws GeneralSecurityException {
        String base64Secret = Base64.getEncoder().encodeToString(SECRET_KEY_BYTES);

        byte[] encrypted = CryptoUtils.encrypt(CryptoUtils.AES_GCM, base64Secret, "hello, world");

        assertEquals(
                "hello, world", CryptoUtils.decrypt(CryptoUtils.AES_GCM, base64Secret, encrypted));
    }

    @Test
    void decrypt_aesGcmAlteredValue_throwsGeneralSecurityException()
            throws GeneralSecurityException {
        byte[] encrypted = CryptoUtils.encrypt(CryptoUtils.AES_GCM, SECRET_KEY_BYTES, "hello, world");
        encrypted[encrypted.length - 1] ^= 1;

        assertThrows(
                GeneralSecurityException.class,
                () -> CryptoUtils.decrypt(CryptoUtils.AES_GCM, SECRET_KEY_BYTES, encrypted));
    }

    @Test
    void encrypt_aesGcmShortKey_throwsGeneralSecurityException() {
        assertThrows(
                GeneralSecurityException.class,
                () -> CryptoUtils.encrypt(CryptoUtils.AES_GCM, new byte[8], "content"));
    }
}
