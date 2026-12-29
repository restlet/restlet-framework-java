/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.crypto;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.restlet.Request;
import org.restlet.data.Method;
import org.restlet.representation.StringRepresentation;

/**
 * Tests the asymmetric ({@code v2a}, ed25519) signatures of {@link StandardWebhooks} against the
 * example of the Standard Webhooks specification (spec/standard-webhooks.md, "Asymmetric
 * signatures").
 */
class StandardWebhooksAsymmetricTestCase {

    private static final String ENDPOINT_ID = "ep_2fVZdC8Kx9TR4ZoCqHWt3NnLgRb";

    private static final String SECRET_KEY = "whsk_4uKPjji/dhB8w6GW3YYDnIMYvXcdHrvH6lidTr4Z+EY=";

    private static final String PUBLIC_KEY = "whpk_uWKK13PfwqyOgrqT0OrWKcS2uVD7e89+oUKnkoPjx7w=";

    private static final String MSG_ID = "msg_2KWPBgLlAfxdpx2AI54pPJ85f4W";

    private static final long TIMESTAMP = 1674087231L;

    private static final byte[] PAYLOAD =
            ("{\"type\":\"contact.created\",\"timestamp\":\"2022-11-03T20:26:10.344522Z\","
                            + "\"data\":{\"id\":\"1f81eb52-5198-4599-803e-771906343485\"}}")
                    .getBytes(StandardCharsets.UTF_8);

    private static final String SIGNATURE =
            "v2a,kG9XaxZjAEpKB8KeQQb5G1Xp73YH5Rf5gxoWe7cg1kYMiyspdtZXe9w+dAwKeOurAwxfqmlOG/QR4m9s37DzAg==";

    /** The symmetric signature of the example headers of the specification. */
    private static final String OTHER_V1 = "v1,K5oZfzN95Z9UVu1EsfQmfVNQhnkZ2pj9o9NDN/H/pI4=";

    private static final String SECRET = "whsec_MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw";

    private static StandardWebhooks at(long seconds, String endpointId, String... keys) {
        StandardWebhooks result = StandardWebhooks.forEndpoint(endpointId, keys);
        result.setClock(Clock.fixed(Instant.ofEpochSecond(seconds), ZoneOffset.UTC));
        return result;
    }

    private static void verify(StandardWebhooks webhooks, String signatures, byte[] payload)
            throws WebhookVerificationException {
        webhooks.verify(MSG_ID, Long.toString(TIMESTAMP), signatures, payload);
    }

    @Test
    void signedContent_hashMatchesTheExample() throws Exception {
        byte[] content =
                (ENDPOINT_ID
                                + "."
                                + MSG_ID
                                + "."
                                + TIMESTAMP
                                + "."
                                + new String(PAYLOAD, StandardCharsets.UTF_8))
                        .getBytes(StandardCharsets.UTF_8);
        assertEquals(
                "YXCi5iN+rjB+iEb6bvg1XbWbVBL+r2S+as3k3n1Ih/A=",
                Base64.getEncoder()
                        .encodeToString(MessageDigest.getInstance("SHA-256").digest(content)));
    }

    @Test
    void sign_matchesTheExample() {
        assertEquals(
                SIGNATURE,
                StandardWebhooks.forEndpoint(ENDPOINT_ID, SECRET_KEY)
                        .sign(MSG_ID, TIMESTAMP, PAYLOAD));
    }

    @Test
    void verify_theExample_withThePublicOrPrivateKey() {
        assertDoesNotThrow(
                () -> verify(at(TIMESTAMP, ENDPOINT_ID, PUBLIC_KEY), SIGNATURE, PAYLOAD));
        assertDoesNotThrow(
                () -> verify(at(TIMESTAMP, ENDPOINT_ID, SECRET_KEY), SIGNATURE, PAYLOAD));
    }

    @Test
    void verify_theExampleHeaders_withEitherScheme() {
        String header = OTHER_V1 + " " + SIGNATURE;
        assertDoesNotThrow(() -> verify(at(TIMESTAMP, ENDPOINT_ID, PUBLIC_KEY), header, PAYLOAD));
        // A symmetric key that signed none of them, with the public key: the v2a one passes.
        assertDoesNotThrow(
                () -> verify(at(TIMESTAMP, ENDPOINT_ID, SECRET, PUBLIC_KEY), header, PAYLOAD));
    }

    @Test
    void verify_anotherEndpoint_fails() {
        WebhookVerificationException e =
                assertThrows(
                        WebhookVerificationException.class,
                        () -> verify(at(TIMESTAMP, "ep_other", PUBLIC_KEY), SIGNATURE, PAYLOAD));
        assertEquals("No matching signature found", e.getMessage());
    }

    @Test
    void verify_aTamperedPayloadOrSignature_fails() {
        StandardWebhooks webhooks = at(TIMESTAMP, ENDPOINT_ID, PUBLIC_KEY);
        byte[] tampered = PAYLOAD.clone();
        tampered[2] ^= 1;
        assertThrows(
                WebhookVerificationException.class, () -> verify(webhooks, SIGNATURE, tampered));

        byte[] signature = Base64.getDecoder().decode(SIGNATURE.substring(4));
        signature[10] ^= 1;
        String flipped = "v2a," + Base64.getEncoder().encodeToString(signature);
        assertThrows(WebhookVerificationException.class, () -> verify(webhooks, flipped, PAYLOAD));

        // Too short, not base64: ignored, so nothing matches.
        assertThrows(
                WebhookVerificationException.class,
                () -> verify(webhooks, "v2a,AAAA v2a,not*base64", PAYLOAD));
    }

    @Test
    void verify_otherSchemesThanTheKeys_areIgnored() {
        WebhookVerificationException e =
                assertThrows(
                        WebhookVerificationException.class,
                        () ->
                                verify(
                                        at(TIMESTAMP, ENDPOINT_ID, PUBLIC_KEY),
                                        OTHER_V1 + " v1a," + SIGNATURE.substring(4),
                                        PAYLOAD));
        assertEquals("No v2a signature found", e.getMessage());

        e =
                assertThrows(
                        WebhookVerificationException.class,
                        () ->
                                verify(
                                        at(TIMESTAMP, ENDPOINT_ID, SECRET, PUBLIC_KEY),
                                        "v1a," + SIGNATURE.substring(4),
                                        PAYLOAD));
        assertEquals("No v1 or v2a signature found", e.getMessage());
    }

    @Test
    void sign_withMixedKeys_signsWithEachSigningKey() throws Exception {
        StandardWebhooks webhooks = at(TIMESTAMP, ENDPOINT_ID, SECRET, PUBLIC_KEY, SECRET_KEY);
        String header = webhooks.sign(MSG_ID, TIMESTAMP, PAYLOAD);
        String v1 = new StandardWebhooks(SECRET).sign(MSG_ID, TIMESTAMP, PAYLOAD);
        assertEquals(v1 + " " + SIGNATURE, header);
        verify(at(TIMESTAMP, ENDPOINT_ID, PUBLIC_KEY), header, PAYLOAD);
        verify(at(TIMESTAMP, ENDPOINT_ID, SECRET), header, PAYLOAD);
    }

    @Test
    void sign_withPublicKeysOnly_isRefused() {
        StandardWebhooks webhooks = StandardWebhooks.forEndpoint(ENDPOINT_ID, PUBLIC_KEY);
        assertThrows(IllegalStateException.class, () -> webhooks.sign(MSG_ID, TIMESTAMP, PAYLOAD));
    }

    @Test
    void signAndVerify_messages() throws Exception {
        StandardWebhooks signer = at(TIMESTAMP, ENDPOINT_ID, SECRET_KEY);
        Request request = new Request(Method.POST, "https://example.com/hook");
        request.setEntity(new StringRepresentation(new String(PAYLOAD, StandardCharsets.UTF_8)));
        signer.sign(request, MSG_ID);
        assertEquals(SIGNATURE, request.getHeaders().getFirstValue("webhook-signature", true));
        at(TIMESTAMP, ENDPOINT_ID, PUBLIC_KEY).verify(request);
    }

    @Test
    void keys_invalid_areRefused() {
        // Asymmetric keys need an endpoint.
        assertThrows(IllegalArgumentException.class, () -> new StandardWebhooks(PUBLIC_KEY));
        assertThrows(
                IllegalArgumentException.class,
                () -> new StandardWebhooks(List.of(SECRET, SECRET_KEY)));
        for (String endpoint : new String[] {null, "", "ep.1"}) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> StandardWebhooks.forEndpoint(endpoint, PUBLIC_KEY));
        }
        assertThrows(
                IllegalArgumentException.class,
                () -> StandardWebhooks.forEndpoint(ENDPOINT_ID, List.of()));
        assertThrows(
                IllegalArgumentException.class,
                () -> StandardWebhooks.forEndpoint(ENDPOINT_ID, "whpk_not*base64"));
        assertThrows(
                IllegalArgumentException.class,
                () -> StandardWebhooks.forEndpoint(ENDPOINT_ID, "whsk_not*base64"));
        assertThrows(
                IllegalArgumentException.class,
                () -> StandardWebhooks.forEndpoint(ENDPOINT_ID, "whpk_AAAA"));
        assertThrows(
                IllegalArgumentException.class,
                () -> StandardWebhooks.forEndpoint(ENDPOINT_ID, "whsk_AAAA"));
    }

    @Test
    void endpointId() {
        assertEquals(
                ENDPOINT_ID, StandardWebhooks.forEndpoint(ENDPOINT_ID, SECRET).getEndpointId());
        assertNull(new StandardWebhooks(SECRET).getEndpointId());
        assertTrue(
                StandardWebhooks.forEndpoint(ENDPOINT_ID, SECRET)
                        .sign(MSG_ID, 1, PAYLOAD)
                        .startsWith("v1,"));
    }

    @Test
    void privateKey_withItsPublicKeyAppended_isAccepted() {
        byte[] seed = Base64.getDecoder().decode(SECRET_KEY.substring(5));
        byte[] publicKey = Base64.getDecoder().decode(PUBLIC_KEY.substring(5));
        byte[] full = java.util.Arrays.copyOf(seed, 64);
        System.arraycopy(publicKey, 0, full, 32, 32);
        assertEquals(
                SIGNATURE,
                StandardWebhooks.forEndpoint(
                                ENDPOINT_ID, "whsk_" + Base64.getEncoder().encodeToString(full))
                        .sign(MSG_ID, TIMESTAMP, PAYLOAD));

        full[63] ^= 1;
        String mismatched = "whsk_" + Base64.getEncoder().encodeToString(full);
        IllegalArgumentException e =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> StandardWebhooks.forEndpoint(ENDPOINT_ID, mismatched));
        assertEquals(
                "The public key of the webhook private key doesn't match its seed", e.getMessage());
    }

    @Test
    void verify_checksTheFirstFourDistinctSignaturesOnly() {
        StandardWebhooks webhooks = at(TIMESTAMP, ENDPOINT_ID, PUBLIC_KEY);
        StringBuilder forged = new StringBuilder();
        for (int i = 0; i < 4; i++) {
            byte[] bogus = new byte[64];
            bogus[0] = (byte) i;
            forged.append("v2a,").append(Base64.getEncoder().encodeToString(bogus)).append(' ');
        }
        // Past four distinct signatures, the valid one isn't checked.
        String tooMany = forged + SIGNATURE;
        assertThrows(WebhookVerificationException.class, () -> verify(webhooks, tooMany, PAYLOAD));

        // Repeated, malformed or short entries don't count.
        String first = forged.substring(0, forged.indexOf(" ") + 1);
        String repeated = first.repeat(20) + "v2a,AAAA v2a,not*base64 " + SIGNATURE;
        assertDoesNotThrow(() -> verify(webhooks, repeated, PAYLOAD));
    }
}
