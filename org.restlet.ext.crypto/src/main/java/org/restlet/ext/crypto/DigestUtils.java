/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.crypto;

import java.io.UnsupportedEncodingException;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.restlet.data.Digest;

/**
 * Security data manipulation utilities.
 *
 * @author Jerome Louvel
 */
public class DigestUtils {

    /**
     * General regex pattern to extract comma separated name-value components. This pattern captures
     * one name and value per match() and is repeatedly applied to the input string to extract all
     * components. Must handle both quoted and unquoted values as RFC2617 isn't consistent in this
     * respect. Pattern is immutable and thread-safe, so reuse one static instance.
     */
    private static final char[] HEX_DIGITS = "0123456789abcdef".toCharArray();

    /**
     * Returns the digest of the target string. Target is decoded to bytes using the US-ASCII
     * charset. Supports MD5 and SHA-1 algorithms.
     *
     * @param target The string to encode.
     * @param algorithm The digest algorithm to use.
     * @return The digest of the target string.
     */
    public static char[] digest(char[] target, String algorithm) {
        return DigestUtils.digest(new String(target), algorithm).toCharArray();
    }

    /**
     * Returns the digest of the target string. Target is decoded to bytes using the US-ASCII
     * charset. Supports MD5 and SHA-1 algorithms.
     *
     * @param target The string to encode.
     * @param algorithm The digest algorithm to use.
     * @return The digest of the target string.
     */
    public static String digest(String target, String algorithm) {
        if (Digest.ALGORITHM_MD5.equals(algorithm)) {
            return toMd5(target);
        } else if (Digest.ALGORITHM_SHA_1.equals(algorithm)) {
            return toSha1(target);
        }

        throw new IllegalArgumentException("Unsupported algorithm.");
    }

    /**
     * Returns the HMAC of a source, computed with the named algorithm.
     *
     * @param algorithm The JCA name of the MAC algorithm, such as "HmacSHA256".
     * @param source The source bytes.
     * @param secretKey The secret key.
     * @return The HMAC value.
     */
    private static byte[] toHMac(String algorithm, byte[] source, byte[] secretKey) {
        try {
            Mac mac = Mac.getInstance(algorithm);
            mac.init(new SecretKeySpec(secretKey, algorithm));
            return mac.doFinal(source);
        } catch (NoSuchAlgorithmException nsae) {
            throw new IllegalArgumentException(
                    "Could not find the " + algorithm + " algorithm. HMac conversion failed.",
                    nsae);
        } catch (InvalidKeyException | IllegalArgumentException e) {
            // An empty key is refused by the key specification.
            throw new IllegalArgumentException(
                    "Invalid key exception detected. HMac conversion failed.", e);
        }
    }

    /**
     * Indicates whether two strings are equal, in a time that doesn't depend on where they differ,
     * so that comparing a computed signature with a received one doesn't leak how much of it
     * matches. The strings are compared as UTF-8 bytes with {@link MessageDigest#isEqual(byte[],
     * byte[])}.
     *
     * @param expected The expected value, such as a computed signature.
     * @param actual The value to check, such as a received signature.
     * @return True if both are equal, false if they differ or either is null.
     */
    public static boolean isEqual(String expected, String actual) {
        if ((expected == null) || (actual == null)) {
            return false;
        }

        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8), actual.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Converts source bytes to their HMAC/SHA-1 value.
     *
     * @param source The source bytes to convert.
     * @param secretKey The secret key to use for conversion.
     * @return The HMac value of the source bytes.
     */
    public static byte[] toHMacSha1(byte[] source, byte[] secretKey) {
        return toHMac("HmacSHA1", source, secretKey);
    }

    /**
     * Converts a source string to its HMAC/SHA-1 value. The string is encoded with the platform's
     * default charset.
     *
     * @param source The source string to convert.
     * @param secretKey The secret key to use for conversion.
     * @return The HMac value of the source string.
     */
    public static byte[] toHMacSha1(String source, byte[] secretKey) {
        return toHMacSha1(source.getBytes(), secretKey);
    }

    /**
     * Converts a source string to its HMAC/SHA-1 value.
     *
     * @param source The source string to convert.
     * @param secretKey The secret key to use for conversion.
     * @return The HMac value of the source string.
     */
    public static byte[] toHMacSha1(String source, String secretKey) {
        return toHMacSha1(source, secretKey.getBytes());
    }

    /**
     * Converts source bytes to their HMAC/SHA256 value. Use it for signatures computed over raw
     * bytes, such as the body of a webhook request, which must not go through a charset.
     *
     * @param source The source bytes to convert.
     * @param secretKey The secret key to use for conversion.
     * @return The HMac value of the source bytes.
     */
    public static byte[] toHMacSha256(byte[] source, byte[] secretKey) {
        return toHMac("HmacSHA256", source, secretKey);
    }

    /**
     * Converts a source string to its HMAC/SHA256 value. The string is encoded in UTF-8.
     *
     * @param source The source string to convert.
     * @param secretKey The secret key to use for conversion.
     * @return The HMac value of the source string.
     */
    public static byte[] toHMacSha256(String source, byte[] secretKey) {
        return toHMacSha256(source.getBytes(StandardCharsets.UTF_8), secretKey);
    }

    /**
     * Converts a source string to its HMAC/SHA256 value.
     *
     * @param source The source string to convert.
     * @param secretKey The secret key to use for conversion.
     * @return The HMac value of the source string.
     */
    public static byte[] toHMacSha256(String source, String secretKey) {
        return toHMacSha256(source, secretKey.getBytes());
    }

    /**
     * Return the HTTP DIGEST hashed secret. It concatenates the identifier, realm and secret,
     * separated by a comma and digests them using MD5.
     *
     * @param identifier The user identifier to hash.
     * @param secret The user secret.
     * @param realm The authentication realm.
     * @return A hash of the username, realm, and password, specified as A1 in section 3.2.2.2 of
     *     RFC2617, or null if the identifier has no corresponding secret.
     */
    public static String toHttpDigest(String identifier, char[] secret, String realm) {
        if (secret != null) {
            return toMd5(identifier + ":" + realm + ":" + new String(secret));
        }

        return null;
    }

    /**
     * Returns the MD5 digest of the target string. Target is decoded to bytes using the US-ASCII
     * charset. The returned hexadecimal String always contains 32 lowercase alphanumeric
     * characters. For example, if the target is "HelloWorld", this method returns
     * "68e109f0f40ca72a15e05cc22786f8e6".
     *
     * @param target The string to encode.
     * @return The MD5 digest of the target string.
     */
    public static String toMd5(String target) {
        try {
            return toMd5(target, "US-ASCII");
        } catch (UnsupportedEncodingException uee) {
            // Unlikely, US-ASCII comes with every JVM
            throw new IllegalArgumentException(
                    "US-ASCII is an unsupported encoding, unable to compute MD5");
        }
    }

    /**
     * Returns the MD5 digest of the target string. Target is decoded to bytes using the named
     * charset. The returned hexadecimal String always contains 32 lowercase alphanumeric
     * characters. For example, if the target is "HelloWorld", this method returns
     * "68e109f0f40ca72a15e05cc22786f8e6".
     *
     * @param target The string to encode.
     * @param charsetName The character set.
     * @return The MD5 digest of the target string.
     * @throws UnsupportedEncodingException
     */
    public static String toMd5(String target, String charsetName)
            throws UnsupportedEncodingException {
        try {
            final byte[] md5 =
                    MessageDigest.getInstance("MD5").digest(target.getBytes(charsetName));
            final char[] md5Chars = new char[32];
            int i = 0;
            for (final byte b : md5) {
                md5Chars[i++] = HEX_DIGITS[(b >> 4) & 0xF];
                md5Chars[i++] = HEX_DIGITS[b & 0xF];
            }
            return new String(md5Chars);
        } catch (NoSuchAlgorithmException nsae) {
            throw new IllegalArgumentException("No MD5 algorithm, unable to compute MD5");
        }
    }

    /**
     * Returns the SHA1 digest of the target string. Target is decoded to bytes using the US-ASCII
     * charset.
     *
     * @param target The string to encode.
     * @return The MD5 digest of the target string.
     */
    public static String toSha1(String target) {
        try {
            return toSha1(target, "US-ASCII");
        } catch (UnsupportedEncodingException uee) {
            // Unlikely, US-ASCII comes with every JVM
            throw new IllegalArgumentException(
                    "US-ASCII is an unsupported encoding, unable to compute SHA1");
        }
    }

    /**
     * Returns the SHA1 digest of the target string. Target is decoded to bytes using the named
     * charset.
     *
     * @param target The string to encode.
     * @param charsetName The character set.
     * @return The SHA1 digest of the target string.
     * @throws UnsupportedEncodingException
     */
    public static String toSha1(String target, String charsetName)
            throws UnsupportedEncodingException {
        try {
            return Base64.getEncoder()
                    .encodeToString(
                            MessageDigest.getInstance("SHA1").digest(target.getBytes(charsetName)));
        } catch (NoSuchAlgorithmException nsae) {
            throw new IllegalArgumentException("No SHA1 algorithm, unable to compute SHA1");
        }
    }

    /**
     * Private constructor to ensure that the class acts as a true utility class i.e., it isn't
     * instantiable and extensible.
     */
    private DigestUtils() {}
}
