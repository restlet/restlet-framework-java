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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.Method;
import org.restlet.data.Status;
import org.restlet.representation.StringRepresentation;

/**
 * Tests the endpoint verification of {@link StandardWebhooks} against the examples of the Standard
 * Webhooks extension (spec/extensions/endpoint-verification.md, "Examples").
 */
class StandardWebhooksEndpointVerificationTestCase {

    private static final String CHALLENGE = "0njH7N3kV5eXPB+/eh+eoA2Ahvz2JgNp0iC/BLOl6yM=";

    private static final String SECRET = "whsec_MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw";

    private static final String SYMMETRIC_RESPONSE =
            "v1,2WoO4Z1kjgoudcvk4PX/8LDD6FNJDEUHMtYqZpNx/FA=";

    private static final String ENDPOINT_ID = "ep_2fVZdC8Kx9TR4ZoCqHWt3NnLgRb";

    private static final String PUBLIC_KEY = "whpk_uWKK13PfwqyOgrqT0OrWKcS2uVD7e89+oUKnkoPjx7w=";

    private static final String SECRET_KEY = "whsk_4uKPjji/dhB8w6GW3YYDnIMYvXcdHrvH6lidTr4Z+EY=";

    private static final String ASYMMETRIC_RESPONSE =
            "v2a,t0RDFhzk7OtVzgvMsjuXnodSWuby2BVX+zPqw2/ksUk=";

    private static final String OTHER_SECRET =
            "whsec_" + Base64.getEncoder().encodeToString(new byte[32]);

    @Test
    void challengeResponse_matchesTheExamples() {
        assertEquals(SYMMETRIC_RESPONSE, new StandardWebhooks(SECRET).challengeResponse(CHALLENGE));
        assertEquals(
                ASYMMETRIC_RESPONSE,
                StandardWebhooks.forEndpoint(ENDPOINT_ID, PUBLIC_KEY).challengeResponse(CHALLENGE));
        // The public key derived from the private one gives the same answer.
        assertEquals(
                ASYMMETRIC_RESPONSE,
                StandardWebhooks.forEndpoint(ENDPOINT_ID, SECRET_KEY).challengeResponse(CHALLENGE));
    }

    @Test
    void challengeResponse_usesTheFirstKey() {
        assertEquals(
                SYMMETRIC_RESPONSE,
                StandardWebhooks.forEndpoint(ENDPOINT_ID, SECRET, PUBLIC_KEY)
                        .challengeResponse(CHALLENGE));
        assertEquals(
                ASYMMETRIC_RESPONSE,
                StandardWebhooks.forEndpoint(ENDPOINT_ID, PUBLIC_KEY, SECRET)
                        .challengeResponse(CHALLENGE));
    }

    @Test
    void verifyChallengeResponse_acceptsAnyKey() {
        StandardWebhooks producer =
                StandardWebhooks.forEndpoint(ENDPOINT_ID, OTHER_SECRET, SECRET, SECRET_KEY);
        assertDoesNotThrow(() -> producer.verifyChallengeResponse(CHALLENGE, SYMMETRIC_RESPONSE));
        assertDoesNotThrow(() -> producer.verifyChallengeResponse(CHALLENGE, ASYMMETRIC_RESPONSE));
    }

    @Test
    void verifyChallengeResponse_refusesOtherAnswers() {
        StandardWebhooks producer = new StandardWebhooks(SECRET);
        String[] wrong = {
            ASYMMETRIC_RESPONSE,
            "v2a," + SYMMETRIC_RESPONSE.substring(3),
            SYMMETRIC_RESPONSE + " " + SYMMETRIC_RESPONSE,
            SYMMETRIC_RESPONSE.substring(3),
            new StandardWebhooks(OTHER_SECRET).challengeResponse(CHALLENGE)
        };
        for (String answer : wrong) {
            WebhookVerificationException e =
                    assertThrows(
                            WebhookVerificationException.class,
                            () -> producer.verifyChallengeResponse(CHALLENGE, answer));
            assertEquals("No matching challenge response found", e.getMessage());
        }
        assertThrows(
                WebhookVerificationException.class,
                () -> producer.verifyChallengeResponse("another", SYMMETRIC_RESPONSE));
        assertThrows(
                WebhookVerificationException.class,
                () -> producer.verifyChallengeResponse(CHALLENGE, (String) null));
        assertThrows(
                WebhookVerificationException.class,
                () -> producer.verifyChallengeResponse(CHALLENGE, ""));
    }

    @Test
    void newChallenge_is32RandomBytes() {
        String challenge = StandardWebhooks.newChallenge();
        assertEquals(32, Base64.getDecoder().decode(challenge).length);
        assertNotEquals(challenge, StandardWebhooks.newChallenge());
    }

    @Test
    void roundTrip_signChallengeThenAnswerThenVerify() throws Exception {
        StandardWebhooks producer = StandardWebhooks.forEndpoint(ENDPOINT_ID, SECRET, SECRET_KEY);
        Request request = new Request(Method.POST, "https://example.com/hook");
        request.setEntity(new StringRepresentation("{}"));
        String challenge = producer.signChallenge(request, "msg_verify");
        assertEquals(challenge, request.getHeaders().getFirstValue("webhook-challenge", true));
        assertEquals("msg_verify", request.getHeaders().getFirstValue("webhook-id", true));

        // The consumer holds the public key only, and verifies the request too.
        StandardWebhooks consumer = StandardWebhooks.forEndpoint(ENDPOINT_ID, PUBLIC_KEY);
        consumer.verify(request);
        Response response = new Response(request);
        assertTrue(consumer.answerChallenge(request, response));
        assertEquals(Status.SUCCESS_NO_CONTENT, response.getStatus());
        producer.verifyChallengeResponse(challenge, response);
    }

    @Test
    void verifyChallengeResponse_refusesAFailureStatus() {
        StandardWebhooks webhooks = new StandardWebhooks(SECRET);
        Request request = new Request(Method.POST, "https://example.com/hook");
        Response response = new Response(request);
        response.getHeaders().set("webhook-challenge-response", SYMMETRIC_RESPONSE);
        response.setStatus(Status.REDIRECTION_FOUND);
        WebhookVerificationException e =
                assertThrows(
                        WebhookVerificationException.class,
                        () -> webhooks.verifyChallengeResponse(CHALLENGE, response));
        assertEquals("Endpoint verification answered with status 302", e.getMessage());
        response.setStatus(Status.SUCCESS_OK);
        assertDoesNotThrow(() -> webhooks.verifyChallengeResponse(CHALLENGE, response));
    }

    @Test
    void answerChallenge_onlyForChallenges() {
        StandardWebhooks webhooks = new StandardWebhooks(SECRET);
        Request request = new Request(Method.POST, "https://example.com/hook");
        Response response = new Response(request);
        assertFalse(webhooks.answerChallenge(request, response));
        assertNull(response.getHeaders().getFirstValue("webhook-challenge-response", true));

        request.getHeaders().set("webhook-challenge", "");
        assertTrue(webhooks.answerChallenge(request, response));
        assertEquals(Status.CLIENT_ERROR_BAD_REQUEST, response.getStatus());

        // Unsigned: answered all the same, as the extension advises.
        request.getHeaders().set("webhook-challenge", CHALLENGE, true);
        response = new Response(request);
        assertTrue(webhooks.answerChallenge(request, response));
        assertEquals(Status.SUCCESS_NO_CONTENT, response.getStatus());
        assertEquals(
                SYMMETRIC_RESPONSE,
                response.getHeaders().getFirstValue("webhook-challenge-response", true));
    }

    @Test
    void verifyChallengeResponse_refusesSeveralHeaders() {
        StandardWebhooks webhooks = new StandardWebhooks(SECRET);
        Response response = new Response(new Request(Method.POST, "https://example.com/hook"));
        response.setStatus(Status.SUCCESS_NO_CONTENT);
        response.getHeaders().add("webhook-challenge-response", SYMMETRIC_RESPONSE);
        response.getHeaders().add("Webhook-Challenge-Response", "v1,other");
        WebhookVerificationException e =
                assertThrows(
                        WebhookVerificationException.class,
                        () -> webhooks.verifyChallengeResponse(CHALLENGE, response));
        assertEquals("Several webhook-challenge-response headers", e.getMessage());
    }

    @Test
    void signChallenge_withPublicKeysOnly_leavesTheRequestUntouched() {
        StandardWebhooks webhooks = StandardWebhooks.forEndpoint(ENDPOINT_ID, PUBLIC_KEY);
        Request request = new Request(Method.POST, "https://example.com/hook");
        assertThrows(IllegalStateException.class, () -> webhooks.signChallenge(request, "msg_1"));
        assertNull(request.getHeaders().getFirstValue("webhook-challenge", true));
        assertNull(request.getHeaders().getFirstValue("webhook-signature", true));
    }
}
