/**
 * Copyright 2005-2026 Qlik
 * <p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 * <p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.crypto.internal;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.SecureRandom;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Authenticated encryption of the credentials cookie: AES/GCM, which detects any alteration of the
 * encrypted value. Each value has its own key, derived from the secret key of the application and a
 * random salt: a random nonce alone would not do, as NIST SP 800-38D (section 8.3) limits a key to
 * 2^32 encryptions and the cookie is encrypted again on each authenticated request. The encrypted
 * value is made of a version (1 byte), the salt (16 bytes), the nonce (12 bytes), then the content
 * and its authentication tag.
 */
public final class CredentialsCipher {

    /** The name that selects this encryption. */
    public static final String ALGORITHM = "AES/GCM/NoPadding";

    private static final byte[] KEY_LABEL =
            "org.restlet.ext.crypto.CookieAuthenticator".getBytes(StandardCharsets.US_ASCII);

    private static final String KEY_DERIVATION = "HmacSHA256";

    private static final int MIN_KEY_LENGTH = 16;

    private static final byte VERSION = 1;

    private static final int SALT_LENGTH = 16;

    private static final int NONCE_LENGTH = 12;

    private static final int TAG_LENGTH = 16;

    private static final int HEADER_LENGTH = 1 + SALT_LENGTH + NONCE_LENGTH;

    private static final SecureRandom RANDOM = new SecureRandom();

    /**
     * Encrypts a content.
     *
     * @param secretKey The secret key of the application, at least 16 bytes long.
     * @param content The content to encrypt.
     * @return The encrypted value.
     * @throws GeneralSecurityException
     */
    public static byte[] encrypt(byte[] secretKey, String content)
            throws GeneralSecurityException {
        byte[] salt = new byte[SALT_LENGTH];
        RANDOM.nextBytes(salt);
        byte[] nonce = new byte[NONCE_LENGTH];
        RANDOM.nextBytes(nonce);

        byte[] sealed =
                createCipher(Cipher.ENCRYPT_MODE, secretKey, salt, nonce)
                        .doFinal(content.getBytes(StandardCharsets.UTF_8));

        return ByteBuffer.allocate(HEADER_LENGTH + sealed.length)
                .put(VERSION)
                .put(salt)
                .put(nonce)
                .put(sealed)
                .array();
    }

    /**
     * Decrypts a value.
     *
     * @param secretKey The secret key of the application.
     * @param encrypted The encrypted value.
     * @return The content.
     * @throws GeneralSecurityException If the value was not encrypted with this key by {@link
     *     #encrypt(byte[], String)}, or has been altered.
     */
    public static String decrypt(byte[] secretKey, byte[] encrypted)
            throws GeneralSecurityException {
        if (encrypted.length < HEADER_LENGTH + TAG_LENGTH || encrypted[0] != VERSION) {
            throw new GeneralSecurityException("Not a value encrypted with " + ALGORITHM);
        }

        byte[] salt = Arrays.copyOfRange(encrypted, 1, 1 + SALT_LENGTH);
        byte[] nonce = Arrays.copyOfRange(encrypted, 1 + SALT_LENGTH, HEADER_LENGTH);
        byte[] content =
                createCipher(Cipher.DECRYPT_MODE, secretKey, salt, nonce)
                        .doFinal(encrypted, HEADER_LENGTH, encrypted.length - HEADER_LENGTH);

        return new String(content, StandardCharsets.UTF_8);
    }

    private static Cipher createCipher(int mode, byte[] secretKey, byte[] salt, byte[] nonce)
            throws GeneralSecurityException {
        if (secretKey == null || secretKey.length < MIN_KEY_LENGTH) {
            throw new InvalidKeyException(
                    ALGORITHM + " requires a secret key of at least " + MIN_KEY_LENGTH + " bytes");
        }

        Mac derivation = Mac.getInstance(KEY_DERIVATION);
        derivation.init(new SecretKeySpec(secretKey, KEY_DERIVATION));
        derivation.update(KEY_LABEL);
        byte[] valueKey = derivation.doFinal(salt);

        Cipher cipher = Cipher.getInstance(ALGORITHM);
        cipher.init(
                mode,
                new SecretKeySpec(valueKey, "AES"),
                new GCMParameterSpec(TAG_LENGTH * 8, nonce));
        cipher.updateAAD(new byte[] {VERSION});

        return cipher;
    }

    private CredentialsCipher() {}
}
