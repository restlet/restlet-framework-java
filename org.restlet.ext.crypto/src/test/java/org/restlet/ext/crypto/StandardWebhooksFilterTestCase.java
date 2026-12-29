/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.crypto;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.Method;
import org.restlet.data.Status;
import org.restlet.representation.InputRepresentation;
import org.restlet.representation.StringRepresentation;

/** Tests {@link StandardWebhooksFilter}. */
class StandardWebhooksFilterTestCase {

    private static final String SECRET = "whsec_MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw";

    private static final long NOW = 1614265330L;

    private final AtomicInteger handled = new AtomicInteger();

    private StandardWebhooks webhooks;

    private StandardWebhooksFilter filter;

    @BeforeEach
    void setUp() {
        webhooks = new StandardWebhooks(SECRET);
        webhooks.setClock(Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC));
        Restlet next =
                new Restlet() {
                    @Override
                    public void handle(Request request, Response response) {
                        handled.incrementAndGet();
                        try {
                            // The verified entity can still be read.
                            response.setEntity(
                                    new StringRepresentation(request.getEntity().getText()));
                        } catch (IOException e) {
                            response.setStatus(Status.SERVER_ERROR_INTERNAL, e);
                        }
                    }
                };
        filter = new StandardWebhooksFilter(new Context(), next, webhooks);
    }

    private static Request request(String body) {
        Request result = new Request(Method.POST, "http://localhost/hook");
        result.setEntity(
                new InputRepresentation(
                        new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8))));
        return result;
    }

    private Response handle(Request request) {
        Response response = new Response(request);
        filter.handle(request, response);
        return response;
    }

    @Test
    void signedRequest_reachesTheNextRestletWithItsEntity() throws Exception {
        Request request = request("{\"test\": 2432232314}");
        webhooks.sign(request, "msg_1");
        Response response = handle(request);
        assertEquals(Status.SUCCESS_OK, response.getStatus());
        assertEquals(1, handled.get());
        assertEquals("{\"test\": 2432232314}", response.getEntity().getText());
        assertSame(webhooks, filter.getVerifier());
    }

    @Test
    void unsignedRequest_isRefusedWith401() {
        Response response = handle(request("{}"));
        assertEquals(Status.CLIENT_ERROR_UNAUTHORIZED, response.getStatus());
        assertEquals(0, handled.get());
    }

    @Test
    void wronglySignedRequest_isRefusedWith401() throws Exception {
        Request request = request("{}");
        new StandardWebhooks("whsec_" + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=")
                .sign(request, "msg_1", Instant.ofEpochSecond(NOW));
        assertEquals(Status.CLIENT_ERROR_UNAUTHORIZED, handle(request).getStatus());
        assertEquals(0, handled.get());
    }

    @Test
    void tooLargeEntity_isRefusedWith413() throws Exception {
        Request request = request("0123456789");
        webhooks.sign(request, "msg_1");
        filter.setMaxEntitySize(9);
        assertEquals(9, filter.getMaxEntitySize());
        assertEquals(Status.CLIENT_ERROR_REQUEST_ENTITY_TOO_LARGE, handle(request).getStatus());
        assertEquals(0, handled.get());
    }

    @Test
    void tooLargeEntityOfUnknownSize_isRefusedWith413() throws Exception {
        Request request = request("0123456789");
        webhooks.sign(request, "msg_1");
        // A stream of unknown size, read until the limit is passed.
        Request streamed = request("");
        streamed.getHeaders().addAll(request.getHeaders());
        streamed.setEntity(
                new InputRepresentation(
                        new ByteArrayInputStream("0123456789".getBytes(StandardCharsets.UTF_8))));
        filter.setMaxEntitySize(9);
        assertEquals(Status.CLIENT_ERROR_REQUEST_ENTITY_TOO_LARGE, handle(streamed).getStatus());

        filter.setMaxEntitySize(-1);
        Request unlimited = request("");
        unlimited.getHeaders().addAll(request.getHeaders());
        unlimited.setEntity(
                new InputRepresentation(
                        new ByteArrayInputStream("0123456789".getBytes(StandardCharsets.UTF_8))));
        assertEquals(Status.SUCCESS_OK, handle(unlimited).getStatus());
        assertThrows(IllegalArgumentException.class, () -> filter.setMaxEntitySize(-2));
    }

    @Test
    void unreadableEntity_isRefusedWith400() throws Exception {
        Request request = request("{}");
        webhooks.sign(request, "msg_1");
        request.setEntity(
                new InputRepresentation(
                        new InputStream() {
                            @Override
                            public int read() throws IOException {
                                throw new IOException("Connection reset");
                            }
                        }));
        assertEquals(Status.CLIENT_ERROR_BAD_REQUEST, handle(request).getStatus());
        assertEquals(0, handled.get());
    }

    @Test
    void constructorWithoutNext() {
        StandardWebhooksFilter alone = new StandardWebhooksFilter(new Context(), webhooks);
        assertEquals(StandardWebhooksFilter.DEFAULT_MAX_ENTITY_SIZE, alone.getMaxEntitySize());
        Context context = new Context();
        assertThrows(NullPointerException.class, () -> new StandardWebhooksFilter(context, null));
    }

    @Test
    void challenge_isAnsweredWithoutReachingTheNextRestlet() {
        Request request = request("{}");
        request.getHeaders().set(StandardWebhooks.HEADER_CHALLENGE, "abc");
        Response response = handle(request);
        assertEquals(Status.SUCCESS_NO_CONTENT, response.getStatus());
        assertEquals(
                webhooks.challengeResponse("abc"),
                response.getHeaders()
                        .getFirstValue(StandardWebhooks.HEADER_CHALLENGE_RESPONSE, true));
        assertEquals(0, handled.get());
        assertTrue(filter.isAnswerChallenges());
    }

    @Test
    void challenge_whenNotAnswered_isVerifiedAsAnyRequest() throws Exception {
        filter.setAnswerChallenges(false);
        Request request = request("{}");
        request.getHeaders().set(StandardWebhooks.HEADER_CHALLENGE, "abc");
        assertEquals(Status.CLIENT_ERROR_UNAUTHORIZED, handle(request).getStatus());

        Request signed = request("{}");
        webhooks.signChallenge(signed, "msg_1");
        Response response = handle(signed);
        assertEquals(Status.SUCCESS_OK, response.getStatus());
        assertEquals(1, handled.get());
    }
}
