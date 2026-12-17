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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.ChallengeResponse;
import org.restlet.data.ChallengeScheme;
import org.restlet.data.CookieSetting;
import org.restlet.data.Form;
import org.restlet.data.Method;
import org.restlet.data.Status;
import org.restlet.ext.crypto.internal.CryptoUtils;
import org.restlet.security.MapVerifier;

/** Unit test for the server-side check of the age of the credentials cookie. */
class CookieAuthenticatorExpiryTestCase {

    private static final long MINUTE = 60_000L;

    @Test
    void request_withCookieOlderThanMaxCookieAge_isRefused() throws Exception {
        CookieAuthenticator guard = newGuard(60);

        Response response = handle(guard, newRequest(guard, "scott", "tiger", MINUTE + 1_000L));

        assertEquals(Status.CLIENT_ERROR_UNAUTHORIZED, response.getStatus());
    }

    @Test
    void request_withCookieYoungerThanMaxCookieAge_isAcceptedAndIssuedAgain() throws Exception {
        CookieAuthenticator guard = newGuard(60);
        Request request = newRequest(guard, "scott", "tiger", 30_000L);
        long before = System.currentTimeMillis();

        Response response = handle(guard, request);

        assertEquals(Status.SUCCESS_OK, response.getStatus());
        assertEquals("scott", request.getClientInfo().getUser().getIdentifier());
        CookieSetting issued = response.getCookieSettings().getFirst(guard.getCookieName());
        assertNotNull(issued);
        assertTrue(guard.parseCredentials(issued.getValue()).getTimeIssued() >= before);
    }

    @Test
    void request_withOldCookieAndNoMaxCookieAge_isAccepted() throws Exception {
        for (int maxCookieAge : new int[] {-1, 0}) {
            CookieAuthenticator guard = newGuard(maxCookieAge);

            Response response = handle(guard, newRequest(guard, "scott", "tiger", 3600_000L));

            assertEquals(Status.SUCCESS_OK, response.getStatus(), "maxCookieAge " + maxCookieAge);
        }
    }

    @Test
    void request_withCookieIssuedInTheFuture_isAccepted() throws Exception {
        CookieAuthenticator guard = newGuard(60);

        Response response = handle(guard, newRequest(guard, "scott", "tiger", -3600_000L));

        assertEquals(Status.SUCCESS_OK, response.getStatus());
    }

    @Test
    void login_withExpiredCookie_usesTheFormCredentials() throws Exception {
        CookieAuthenticator guard = newGuard(60);
        Request request = new Request(Method.POST, "http://toto.com/login");
        request.getResourceRef().setBaseRef("http://toto.com");
        Form form = new Form();
        form.add("login", "scott");
        form.add("password", "tiger");
        request.setEntity(form.getWebRepresentation());
        request.getCookies()
                .add(
                        guard.getCookieName(),
                        cookieIssuedAgo(guard, "alice", "wonderland", 3600_000L));

        Response response = handle(guard, request);

        assertEquals(Status.SUCCESS_OK, response.getStatus());
        assertEquals("scott", request.getClientInfo().getUser().getIdentifier());
    }

    @Test
    void request_withExpiredCookie_keepsTheOtherCredentials() throws Exception {
        CookieAuthenticator guard = newGuard(60);
        Request request = newRequest(guard, "alice", "wonderland", 3600_000L);
        request.setChallengeResponse(
                new ChallengeResponse(ChallengeScheme.HTTP_BASIC, "scott", "tiger"));

        Response response = handle(guard, request);

        assertEquals(Status.SUCCESS_OK, response.getStatus());
        assertEquals("scott", request.getClientInfo().getUser().getIdentifier());
    }

    @Test
    void request_withExpiredCookieAndDefaultSettings_isAccepted() throws Exception {
        CookieAuthenticator guard = newGuard(60);
        guard.setCookieAgeChecked(false);

        Response response = handle(guard, newRequest(guard, "scott", "tiger", 3600_000L));

        assertEquals(Status.SUCCESS_OK, response.getStatus());
    }

    private static CookieAuthenticator newGuard(int maxCookieAge) {
        CookieAuthenticator guard =
                new CookieAuthenticator(null, false, "realm", "MyExtraSecretKey".getBytes());
        MapVerifier verifier = new MapVerifier();
        verifier.getLocalSecrets().put("scott", "tiger".toCharArray());
        verifier.getLocalSecrets().put("alice", "wonderland".toCharArray());
        guard.setVerifier(verifier);
        guard.setNext(new Restlet() {});
        guard.setMaxCookieAge(maxCookieAge);
        guard.setCookieAgeChecked(true);
        return guard;
    }

    private static Request newRequest(
            CookieAuthenticator guard, String identifier, String secret, long ageMillis)
            throws Exception {
        Request request = new Request(Method.GET, "http://toto.com/private");
        request.getResourceRef().setBaseRef("http://toto.com");
        request.getCookies()
                .add(guard.getCookieName(), cookieIssuedAgo(guard, identifier, secret, ageMillis));
        return request;
    }

    /** The age can't be set through formatCredentials, so the content is written here. */
    private static String cookieIssuedAgo(
            CookieAuthenticator guard, String identifier, String secret, long ageMillis)
            throws Exception {
        String time = Long.toString(System.currentTimeMillis() - ageMillis);
        int identifierIndex = time.length();
        int secretIndex = identifierIndex + identifier.length() + 1;
        String content =
                time + '/' + identifier + '/' + secret + '/' + identifierIndex + ',' + secretIndex;

        return Base64.getEncoder()
                .encodeToString(
                        CryptoUtils.encrypt(
                                guard.getEncryptAlgorithm(), guard.getEncryptSecretKey(), content));
    }

    private static Response handle(CookieAuthenticator guard, Request request) {
        Response response = new Response(request);
        guard.handle(request, response);
        return response;
    }
}
