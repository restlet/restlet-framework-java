/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.crypto;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.restlet.Request;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.representation.InputRepresentation;
import org.restlet.representation.StringRepresentation;

/**
 * Tests {@link StandardWebhooks} against the known answers of the Standard Webhooks libraries
 * (standard-webhooks/standard-webhooks, libraries/javascript/ecosystem-tests/shared/cases.mjs and
 * libraries/python/tests/test_webhooks.py), and against HMAC-SHA256 computed independently with the
 * JCA.
 */
class StandardWebhooksTestCase {

    /** The secret of the known answers. */
    private static final String SECRET = "whsec_MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw";

    /** The message identifier of the known answers. */
    private static final String MSG_ID = "msg_p5jXN8AQM9LWM0D4loKWxJek";

    /** The payload of the known answers. */
    private static final byte[] PAYLOAD = "{\"test\": 2432232314}".getBytes(StandardCharsets.UTF_8);

    /** The timestamp of the known answers. */
    private static final long TIMESTAMP = 1614265330L;

    /** The signature of the known answers. */
    private static final String SIGNATURE = "v1,g0hM9SsE+OTPJTGt/tmIKtSyZlE3uFJELVlNIOLJ1OE=";

    /** Another secret, for rotations: 32 bytes of 0x2a. */
    private static final String OTHER_SECRET =
            "whsec_" + Base64.getEncoder().encodeToString(filled(32, 0x2a));

    private static byte[] filled(int length, int value) {
        byte[] result = new byte[length];
        java.util.Arrays.fill(result, (byte) value);
        return result;
    }

    /** Returns a verifier whose clock is at the given time, in seconds. */
    private static StandardWebhooks at(long seconds, String... secrets) {
        StandardWebhooks result = new StandardWebhooks(secrets);
        result.setClock(Clock.fixed(Instant.ofEpochSecond(seconds), ZoneOffset.UTC));
        return result;
    }

    /** Computes a v1 signature independently of the class under test. */
    private static String independentSignature(
            byte[] key, String id, String timestamp, byte[] payload) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        mac.update((id + "." + timestamp + ".").getBytes(StandardCharsets.UTF_8));
        return "v1," + Base64.getEncoder().encodeToString(mac.doFinal(payload));
    }

    @Test
    void sign_matchesTheKnownAnswer() {
        assertEquals(SIGNATURE, new StandardWebhooks(SECRET).sign(MSG_ID, TIMESTAMP, PAYLOAD));
    }

    @Test
    void sign_withoutPrefix_matchesTheKnownAnswer() {
        assertEquals(
                SIGNATURE,
                new StandardWebhooks(SECRET.substring(6)).sign(MSG_ID, TIMESTAMP, PAYLOAD));
    }

    @Test
    void sign_matchesAnIndependentHmac() throws Exception {
        byte[] payload = {0, 1, 2, (byte) 0xff, (byte) 0xc3, 0x28};
        assertEquals(
                independentSignature(filled(32, 0x2a), "msg.with.dots", "1700000000", payload),
                new StandardWebhooks(OTHER_SECRET).sign("msg.with.dots", 1700000000L, payload));
    }

    @Test
    void sign_withSeveralSecrets_signsWithEach() throws Exception {
        String header = new StandardWebhooks(SECRET, OTHER_SECRET).sign(MSG_ID, TIMESTAMP, PAYLOAD);
        assertEquals(
                SIGNATURE
                        + " "
                        + independentSignature(
                                filled(32, 0x2a), MSG_ID, Long.toString(TIMESTAMP), PAYLOAD),
                header);
    }

    @Test
    void sign_withoutId_isRefused() {
        StandardWebhooks webhooks = new StandardWebhooks(SECRET);
        assertThrows(IllegalArgumentException.class, () -> webhooks.sign("", TIMESTAMP, PAYLOAD));
        assertThrows(IllegalArgumentException.class, () -> webhooks.sign(null, TIMESTAMP, PAYLOAD));
    }

    @Test
    void verify_theKnownAnswer() {
        StandardWebhooks webhooks = at(TIMESTAMP, SECRET);
        assertDoesNotThrow(
                () -> webhooks.verify(MSG_ID, Long.toString(TIMESTAMP), SIGNATURE, PAYLOAD));
    }

    @Test
    void verify_aTamperedPayload_fails() {
        StandardWebhooks webhooks = at(TIMESTAMP, SECRET);
        byte[] tampered = "{\"test\": 2432232314} ".getBytes(StandardCharsets.UTF_8);
        assertThrows(
                WebhookVerificationException.class,
                () -> webhooks.verify(MSG_ID, Long.toString(TIMESTAMP), SIGNATURE, tampered));
    }

    @Test
    void verify_aTamperedSignature_fails() {
        StandardWebhooks webhooks = at(TIMESTAMP, SECRET);
        assertThrows(
                WebhookVerificationException.class,
                () ->
                        webhooks.verify(
                                MSG_ID,
                                Long.toString(TIMESTAMP),
                                "v1,g0hM9SsE+OTPJTGt/tmIKtSyZlE3uFJELVlNIOLJ1OA=",
                                PAYLOAD));
    }

    @Test
    void verify_anotherIdOrTimestamp_fails() {
        StandardWebhooks webhooks = at(TIMESTAMP, SECRET);
        assertThrows(
                WebhookVerificationException.class,
                () -> webhooks.verify("msg_other", Long.toString(TIMESTAMP), SIGNATURE, PAYLOAD));
        assertThrows(
                WebhookVerificationException.class,
                () -> webhooks.verify(MSG_ID, Long.toString(TIMESTAMP + 1), SIGNATURE, PAYLOAD));
    }

    @Test
    void verify_aWrongSecret_fails() {
        StandardWebhooks webhooks = at(TIMESTAMP, OTHER_SECRET);
        assertThrows(
                WebhookVerificationException.class,
                () -> webhooks.verify(MSG_ID, Long.toString(TIMESTAMP), SIGNATURE, PAYLOAD));
    }

    @Test
    void verify_timestampAtTheTolerance_passes() {
        String timestamp = Long.toString(TIMESTAMP);
        assertDoesNotThrow(
                () -> at(TIMESTAMP + 300, SECRET).verify(MSG_ID, timestamp, SIGNATURE, PAYLOAD));
        assertDoesNotThrow(
                () -> at(TIMESTAMP - 300, SECRET).verify(MSG_ID, timestamp, SIGNATURE, PAYLOAD));
    }

    @Test
    void verify_timestampBeyondTheTolerance_fails() {
        String timestamp = Long.toString(TIMESTAMP);
        WebhookVerificationException old =
                assertThrows(
                        WebhookVerificationException.class,
                        () ->
                                at(TIMESTAMP + 301, SECRET)
                                        .verify(MSG_ID, timestamp, SIGNATURE, PAYLOAD));
        assertEquals("Message timestamp too old", old.getMessage());
        WebhookVerificationException future =
                assertThrows(
                        WebhookVerificationException.class,
                        () ->
                                at(TIMESTAMP - 301, SECRET)
                                        .verify(MSG_ID, timestamp, SIGNATURE, PAYLOAD));
        assertEquals("Message timestamp too new", future.getMessage());
    }

    @Test
    void verify_withAnotherTolerance() {
        StandardWebhooks webhooks = at(TIMESTAMP + 3600, SECRET);
        webhooks.setTolerance(Duration.ofHours(1));
        assertEquals(Duration.ofHours(1), webhooks.getTolerance());
        assertDoesNotThrow(
                () -> webhooks.verify(MSG_ID, Long.toString(TIMESTAMP), SIGNATURE, PAYLOAD));
        assertThrows(IllegalArgumentException.class, () -> webhooks.setTolerance(null));
        Duration negative = Duration.ofSeconds(-1);
        assertThrows(IllegalArgumentException.class, () -> webhooks.setTolerance(negative));
    }

    @Test
    void verify_malformedTimestamp_fails() {
        StandardWebhooks webhooks = at(TIMESTAMP, SECRET);
        for (String timestamp :
                List.of(
                        "hello",
                        "-1614265330",
                        "+1614265330",
                        "1614265330.0",
                        "99999999999999999999")) {
            assertThrows(
                    WebhookVerificationException.class,
                    () -> webhooks.verify(MSG_ID, timestamp, SIGNATURE, PAYLOAD),
                    timestamp);
        }
    }

    @Test
    void verify_missingHeaders_fail() {
        StandardWebhooks webhooks = at(TIMESTAMP, SECRET);
        String timestamp = Long.toString(TIMESTAMP);
        assertThrows(
                WebhookVerificationException.class,
                () -> webhooks.verify(null, timestamp, SIGNATURE, PAYLOAD));
        assertThrows(
                WebhookVerificationException.class,
                () -> webhooks.verify(MSG_ID, null, SIGNATURE, PAYLOAD));
        assertThrows(
                WebhookVerificationException.class,
                () -> webhooks.verify(MSG_ID, "", SIGNATURE, PAYLOAD));
        assertThrows(
                WebhookVerificationException.class,
                () -> webhooks.verify(MSG_ID, timestamp, null, PAYLOAD));
        assertThrows(
                WebhookVerificationException.class,
                () -> webhooks.verify(MSG_ID, timestamp, " ", PAYLOAD));
    }

    @Test
    void verify_severalSignatures_passesIfAnyMatches() {
        StandardWebhooks webhooks = at(TIMESTAMP, SECRET);
        String timestamp = Long.toString(TIMESTAMP);
        String other = new StandardWebhooks(OTHER_SECRET).sign(MSG_ID, TIMESTAMP, PAYLOAD);
        assertDoesNotThrow(
                () -> webhooks.verify(MSG_ID, timestamp, other + " " + SIGNATURE, PAYLOAD));
        assertDoesNotThrow(
                () -> webhooks.verify(MSG_ID, timestamp, SIGNATURE + "  " + other, PAYLOAD));
    }

    @Test
    void verify_severalSecrets_acceptsAny() {
        String timestamp = Long.toString(TIMESTAMP);
        StandardWebhooks rotating = at(TIMESTAMP, OTHER_SECRET, SECRET);
        assertDoesNotThrow(() -> rotating.verify(MSG_ID, timestamp, SIGNATURE, PAYLOAD));
        String other = new StandardWebhooks(OTHER_SECRET).sign(MSG_ID, TIMESTAMP, PAYLOAD);
        assertDoesNotThrow(() -> rotating.verify(MSG_ID, timestamp, other, PAYLOAD));
    }

    @Test
    void verify_ignoresOtherVersionsAndMalformedSignatures() {
        StandardWebhooks webhooks = at(TIMESTAMP, SECRET);
        String timestamp = Long.toString(TIMESTAMP);
        String value = SIGNATURE.substring(3);
        assertDoesNotThrow(
                () ->
                        webhooks.verify(
                                MSG_ID,
                                timestamp,
                                "v2a," + value + " v1,not*base64 garbage " + SIGNATURE,
                                PAYLOAD));
        WebhookVerificationException e =
                assertThrows(
                        WebhookVerificationException.class,
                        () ->
                                webhooks.verify(
                                        MSG_ID, timestamp, "v1a," + value + " ," + value, PAYLOAD));
        assertEquals("No v1 signature found", e.getMessage());
    }

    @Test
    void secrets_invalid_areRefused() {
        assertThrows(IllegalArgumentException.class, () -> new StandardWebhooks(""));
        assertThrows(IllegalArgumentException.class, () -> new StandardWebhooks("whsec_"));
        assertThrows(
                IllegalArgumentException.class, () -> new StandardWebhooks("whsec_not*base64"));
        assertThrows(IllegalArgumentException.class, () -> new StandardWebhooks(List.of()));
        assertThrows(
                IllegalArgumentException.class, () -> new StandardWebhooks((List<String>) null));
        assertThrows(IllegalArgumentException.class, () -> StandardWebhooks.decodeSecret(null));
        assertArrayEquals(
                filled(32, 0x2a), StandardWebhooks.decodeSecret(OTHER_SECRET.substring(6)));
    }

    @Test
    void signAndVerify_messages() throws Exception {
        Instant now = Instant.ofEpochSecond(TIMESTAMP, 999_000_000);
        Request request = new Request(Method.POST, "https://example.com/hook");
        request.setEntity(
                new InputRepresentation(
                        new java.io.ByteArrayInputStream(PAYLOAD), MediaType.APPLICATION_JSON));

        StandardWebhooks webhooks = at(TIMESTAMP, SECRET);
        webhooks.sign(request, MSG_ID, now);

        assertEquals(MSG_ID, request.getHeaders().getFirstValue("webhook-id"));
        assertEquals(
                Long.toString(TIMESTAMP), request.getHeaders().getFirstValue("webhook-timestamp"));
        assertEquals(SIGNATURE, request.getHeaders().getFirstValue("webhook-signature"));
        // The entity is still there to be sent, with its metadata.
        assertEquals(MediaType.APPLICATION_JSON, request.getEntity().getMediaType());
        assertArrayEquals(PAYLOAD, request.getEntity().getStream().readAllBytes());

        webhooks.verify(request);
        assertArrayEquals(PAYLOAD, request.getEntity().getStream().readAllBytes());
        assertEquals(PAYLOAD.length, request.getEntity().getSize());
    }

    @Test
    void sign_messageWithTheClock() throws Exception {
        Request request = new Request(Method.POST, "https://example.com/hook");
        request.setEntity(new StringRepresentation("{\"test\": 2432232314}"));
        at(TIMESTAMP, SECRET).sign(request, MSG_ID);
        assertEquals(SIGNATURE, request.getHeaders().getFirstValue("webhook-signature"));
    }

    @Test
    void signAndVerify_messageWithoutEntity() throws Exception {
        Request request = new Request(Method.POST, "https://example.com/hook");
        StandardWebhooks webhooks = at(TIMESTAMP, SECRET);
        webhooks.sign(request, MSG_ID, Instant.ofEpochSecond(TIMESTAMP));
        webhooks.verify(request);
        assertTrue(request.getHeaders().getFirstValue("webhook-signature").startsWith("v1,"));
    }

    @Test
    void verify_messageWithoutHeaders_doesNotReadTheEntity() {
        Request request = new Request(Method.POST, "https://example.com/hook");
        InputRepresentation entity =
                new InputRepresentation(new java.io.ByteArrayInputStream(PAYLOAD));
        request.setEntity(entity);
        assertThrows(
                WebhookVerificationException.class, () -> at(TIMESTAMP, SECRET).verify(request));
        assertSame(entity, request.getEntity());
        assertTrue(entity.isAvailable());
    }

    @Test
    void verify_messageOutOfTime_doesNotReadTheEntity() {
        Request request = new Request(Method.POST, "https://example.com/hook");
        InputRepresentation entity =
                new InputRepresentation(new java.io.ByteArrayInputStream(PAYLOAD));
        request.setEntity(entity);
        request.getHeaders().add("webhook-id", MSG_ID);
        request.getHeaders().add("webhook-timestamp", Long.toString(TIMESTAMP));
        request.getHeaders().add("webhook-signature", SIGNATURE);
        assertThrows(
                WebhookVerificationException.class,
                () -> at(TIMESTAMP + 3600, SECRET).verify(request));
        assertSame(entity, request.getEntity());
    }

    @Test
    void verify_withAnUnboundedTolerance_acceptsAnyTimestamp() {
        StandardWebhooks webhooks = at(TIMESTAMP, SECRET);
        webhooks.setTolerance(Duration.ofSeconds(Long.MAX_VALUE));
        String signature = webhooks.sign(MSG_ID, 999_999_999_999L, PAYLOAD);
        assertDoesNotThrow(() -> webhooks.verify(MSG_ID, "999999999999", signature, PAYLOAD));
        assertDoesNotThrow(
                () -> webhooks.verify(MSG_ID, Long.toString(TIMESTAMP), SIGNATURE, PAYLOAD));
    }
}
