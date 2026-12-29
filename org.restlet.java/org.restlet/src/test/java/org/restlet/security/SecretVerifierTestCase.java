/**
 * Copyright 2005-2024 Qlik
 * 
 * The contents of this file is subject to the terms of the Apache 2.0 open
 * source license available at http://www.opensource.org/licenses/apache-2.0
 * 
 * Restlet is a registered trademark of QlikTech International AB.
 */

package org.restlet.security;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Unit tests for {@link SecretVerifier}. */
class SecretVerifierTestCase {

    @Test
    void compare_withEqualSecrets_returnsTrue() {
        assertTrue(SecretVerifier.compare("secret".toCharArray(), "secret".toCharArray()));
    }

    @Test
    void compare_withNullSecrets_returnsFalse() {
        assertFalse(SecretVerifier.compare(null, "secret".toCharArray()));
        assertFalse(SecretVerifier.compare("secret".toCharArray(), null));
        assertFalse(SecretVerifier.compare(null, null));
    }

    @ParameterizedTest
    @CsvSource({
        "Xecret, secret", "secreX, secret", "seXret, secret", // one character differs
        "secre, secret", "secrets, secret", "secretsecret, secret", // prefix, longer, repeated
        "s, secret", "ss, s", "'', secret", "secret, ''"
    })
    void compare_withAnyDifference_returnsFalse(String input, String expected) {
        assertFalse(SecretVerifier.compare(input.toCharArray(), expected.toCharArray()));
    }

    @Test
    void compare_withCharactersDifferingInTheirHighByteOnly_returnsFalse() {
        assertFalse(SecretVerifier.compare(new char[] {0x0141}, new char[] {0x0041}));
    }

    @Test
    void compare_withNullCharacterAndEmptySecret_returnsFalse() {
        assertFalse(SecretVerifier.compare(new char[1], new char[0]));
        assertFalse(SecretVerifier.compare(new char[0], new char[1]));
    }

    @Test
    void compare_withDifferentUnpairedSurrogates_returnsFalse() {
        assertFalse(SecretVerifier.compare(new char[] {0xD800}, new char[] {0xD801}));
        assertFalse(SecretVerifier.compare(new char[] {0xD800}, new char[] {'?'}));
    }

    @Test
    void compare_withEmptySecrets_returnsTrue() {
        assertTrue(SecretVerifier.compare(new char[0], new char[0]));
    }
}
