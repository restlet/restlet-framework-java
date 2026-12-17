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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.ChallengeResponse;
import org.restlet.data.ChallengeScheme;
import org.restlet.data.CookieSetting;
import org.restlet.data.Method;
import org.restlet.data.Protocol;
import org.restlet.data.SameSite;
import org.restlet.security.MapVerifier;

/** Unit test for the attributes of the credentials cookie of {@link CookieAuthenticator}. */
class CookieAuthenticatorAttributesTestCase {

    @Test
    void credentialsCookie_onAConfidentialRequest_isSecureLaxAndHttpOnly() {
        CookieAuthenticator guard = newGuard();
        Request request = newRequest(Protocol.HTTPS);

        CookieSetting cookie = guard.getCredentialsCookie(request, new Response(request));

        assertTrue(cookie.isSecure());
        assertEquals(SameSite.LAX, cookie.getSameSite());
        assertTrue(cookie.isAccessRestricted());
    }

    @Test
    void credentialsCookie_onAPlainRequest_isNotSecureButLax() {
        CookieAuthenticator guard = newGuard();
        Request request = newRequest(Protocol.HTTP);

        CookieSetting cookie = guard.getCredentialsCookie(request, new Response(request));

        assertFalse(cookie.isSecure());
        assertEquals(SameSite.LAX, cookie.getSameSite());
        assertTrue(cookie.isAccessRestricted());
    }

    @Test
    void authenticatedRequest_issuesASecureLaxCookie() {
        CookieAuthenticator guard = newGuard();
        Request request = newRequest(Protocol.HTTPS);
        request.setChallengeResponse(
                new ChallengeResponse(ChallengeScheme.HTTP_BASIC, "scott", "tiger"));
        Response response = new Response(request);

        guard.handle(request, response);

        CookieSetting cookie = response.getCookieSettings().getFirst(guard.getCookieName());
        assertNotNull(cookie);
        assertTrue(cookie.isSecure());
        assertEquals(SameSite.LAX, cookie.getSameSite());
    }

    @Test
    void logout_deletesTheCookieWithTheSameAttributes() {
        CookieAuthenticator guard = newGuard();
        Request request = newRequest(Protocol.HTTPS);
        Response response = new Response(request);

        guard.logout(request, response);

        CookieSetting cookie = response.getCookieSettings().getFirst(guard.getCookieName());
        assertEquals(0, cookie.getMaxAge());
        assertTrue(cookie.isSecure());
        assertEquals(SameSite.LAX, cookie.getSameSite());
    }

    @Test
    void overriddenCredentialsCookie_isHonoured() {
        CookieAuthenticator guard =
                new CookieAuthenticator(null, false, "realm", "MyExtraSecretKey".getBytes()) {
                    @Override
                    protected CookieSetting getCredentialsCookie(
                            Request request, Response response) {
                        CookieSetting cookie = super.getCredentialsCookie(request, response);
                        cookie.setSecure(true);
                        cookie.setSameSite(SameSite.STRICT);
                        return cookie;
                    }
                };
        MapVerifier verifier = new MapVerifier();
        verifier.getLocalSecrets().put("scott", "tiger".toCharArray());
        guard.setVerifier(verifier);
        guard.setNext(new Restlet() {});
        Request request = newRequest(Protocol.HTTP);
        request.setChallengeResponse(
                new ChallengeResponse(ChallengeScheme.HTTP_BASIC, "scott", "tiger"));
        Response response = new Response(request);

        guard.handle(request, response);

        CookieSetting cookie = response.getCookieSettings().getFirst(guard.getCookieName());
        assertTrue(cookie.isSecure());
        assertEquals(SameSite.STRICT, cookie.getSameSite());
    }

    @Test
    void credentialsCookieAlreadyInTheResponse_isReusedUntouched() {
        CookieAuthenticator guard = newGuard();
        Request request = newRequest(Protocol.HTTPS);
        Response response = new Response(request);
        CookieSetting existing = new CookieSetting(guard.getCookieName(), "value");
        response.getCookieSettings().add(existing);

        CookieSetting cookie = guard.getCredentialsCookie(request, response);

        assertSame(existing, cookie);
        assertFalse(cookie.isSecure());
        assertEquals(null, cookie.getSameSite());
    }

    private static CookieAuthenticator newGuard() {
        CookieAuthenticator guard =
                new CookieAuthenticator(null, false, "realm", "MyExtraSecretKey".getBytes());
        MapVerifier verifier = new MapVerifier();
        verifier.getLocalSecrets().put("scott", "tiger".toCharArray());
        guard.setVerifier(verifier);
        guard.setNext(new Restlet() {});
        return guard;
    }

    private static Request newRequest(Protocol protocol) {
        Request request = new Request(Method.GET, "http://toto.com/private");
        request.getResourceRef().setBaseRef("http://toto.com");
        request.setProtocol(protocol);
        return request;
    }
}
