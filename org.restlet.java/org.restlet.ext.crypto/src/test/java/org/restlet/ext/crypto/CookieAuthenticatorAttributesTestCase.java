/**
 * Copyright 2005-2026 Qlik
 * <p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 * <p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.crypto;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.CookieSetting;
import org.restlet.data.Method;
import org.restlet.data.Protocol;

/** Unit test for the attributes of the credentials cookie of {@link CookieAuthenticator}. */
class CookieAuthenticatorAttributesTestCase {

    @Test
    void credentialsCookie_byDefault_isHttpOnlyButNotSecure() {
        CookieAuthenticator guard = newGuard(false);
        Request request = newRequest(Protocol.HTTPS);

        CookieSetting cookie = guard.getCredentialsCookie(request, new Response(request));

        assertTrue(cookie.isAccessRestricted());
        assertFalse(cookie.isSecure());
    }

    /** The recipe of the Javadoc of getCredentialsCookie. */
    @Test
    void credentialsCookie_withTheRecipeOfTheJavadoc_isSecureOnAConfidentialRequest() {
        CookieAuthenticator guard = newGuard(true);

        Request secured = newRequest(Protocol.HTTPS);
        Request plain = newRequest(Protocol.HTTP);

        assertTrue(guard.getCredentialsCookie(secured, new Response(secured)).isSecure());
        assertFalse(guard.getCredentialsCookie(plain, new Response(plain)).isSecure());
    }

    private static CookieAuthenticator newGuard(boolean withTheRecipe) {
        return new CookieAuthenticator(null, false, "realm", "MyExtraSecretKey".getBytes()) {
            @Override
            protected CookieSetting getCredentialsCookie(Request request, Response response) {
                CookieSetting cookie = super.getCredentialsCookie(request, response);
                if (withTheRecipe) {
                    cookie.setSecure(request.isConfidential());
                }
                return cookie;
            }
        };
    }

    private static Request newRequest(Protocol protocol) {
        Request request = new Request(Method.GET, "http://toto.com/private");
        request.getResourceRef().setBaseRef("http://toto.com");
        request.setProtocol(protocol);
        return request;
    }
}
