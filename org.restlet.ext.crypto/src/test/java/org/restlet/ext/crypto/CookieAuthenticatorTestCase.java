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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.restlet.Application;
import org.restlet.Component;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.ChallengeResponse;
import org.restlet.data.ChallengeScheme;
import org.restlet.data.CookieSetting;
import org.restlet.data.Form;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.data.Status;
import org.restlet.resource.ClientResource;
import org.restlet.resource.ResourceException;
import org.restlet.security.MapVerifier;

/**
 * Unit test for the {@link CookieAuthenticator} class.
 *
 * @author Jerome Louvel
 */
class CookieAuthenticatorTestCase {

    public static class CookieGuardedApplication extends Application {

        @Override
        public Restlet createInboundRoot() {
            CookieAuthenticator co =
                    new CookieAuthenticator(
                            getContext(), false, "My cookie realm", "MyExtraSecretKey".getBytes());

            MapVerifier mapVerifier = new MapVerifier();
            mapVerifier.getLocalSecrets().put("scott", "tiger".toCharArray());
            co.setVerifier(mapVerifier);

            Restlet hr =
                    new Restlet() {

                        @Override
                        public void handle(Request request, Response response) {
                            response.setEntity("Hello, world!", MediaType.TEXT_PLAIN);
                        }
                    };

            co.setNext(hr);
            return co;
        }
    }

    @Test
    void testCookieAuth1() {
        CookieGuardedApplication cga = new CookieGuardedApplication();
        Component c = new Component();
        c.getDefaultHost().attachDefault(cga);
        ClientResource cr = new ClientResource("http://toto.com/");
        cr.setNext(c);

        // 1) Attempt to connect without credentials
        ResourceException re = assertThrows(ResourceException.class, cr::get);
        assertEquals(Status.CLIENT_ERROR_UNAUTHORIZED, re.getStatus());

        // 2) Attempt to log in with wrong credentials
        ClientResource loginCr = cr.getChild("/login");
        Form loginForm = new Form();
        loginForm.add("login", "scott");
        loginForm.add("password", "titi");

        ResourceException exception =
                assertThrows(ResourceException.class, () -> loginCr.post(loginForm));
        assertEquals(Status.CLIENT_ERROR_UNAUTHORIZED, exception.getStatus());

        // 3) Login with right credentials
        loginForm.set("password", "tiger");
        loginCr.post(loginForm);
        assertEquals(Status.SUCCESS_OK, loginCr.getStatus());

        CookieSetting cs = loginCr.getCookieSettings().getFirst("Credentials");
        assertNotNull(cs, "No cookie credentials found");

        // 4) Retry connect with the right credentials
        cr.getCookies().add(cs.getName(), cs.getValue());
        assertEquals("Hello, world!", cr.get(String.class));

        // 5) Logout
        ClientResource logoutCr = cr.getChild("/logout");
        logoutCr.get();
        assertEquals(Status.SUCCESS_OK, logoutCr.getStatus());
        cs = logoutCr.getCookieSettings().getFirst("Credentials");
        assertEquals(0, cs.getMaxAge());
    }

    @Test
    void login_withTargetUri_redirectsWithoutCallingNextRestlet() {
        AtomicInteger nextCalls = new AtomicInteger();
        CookieAuthenticator co =
                new CookieAuthenticator(null, false, "realm", "MyExtraSecretKey".getBytes());
        MapVerifier mapVerifier = new MapVerifier();
        mapVerifier.getLocalSecrets().put("scott", "tiger".toCharArray());
        co.setVerifier(mapVerifier);
        co.setNext(
                new Restlet() {
                    @Override
                    public void handle(Request request, Response response) {
                        nextCalls.incrementAndGet();
                        response.setStatus(Status.SUCCESS_OK);
                    }
                });

        Request request = new Request(Method.POST, "http://toto.com/login?targetUri=/home");
        Form form = new Form();
        form.add("login", "scott");
        form.add("password", "tiger");
        request.getResourceRef().setBaseRef("http://toto.com");
        request.setEntity(form.getWebRepresentation());
        Response response = new Response(request);
        co.handle(request, response);

        assertEquals(Status.REDIRECTION_SEE_OTHER, response.getStatus());
        assertNotNull(response.getLocationRef());
        assertNotNull(response.getCookieSettings().getFirst("Credentials"));
        assertEquals(0, nextCalls.get());
    }

    private static final String UNREADABLE_COOKIE = "bm90LWEtY29va2ll";

    @Test
    void login_withUnreadableCookie_usesTheFormCredentials() {
        CookieAuthenticator guard = newGuard();
        Request request = newLoginRequest("scott", "tiger");
        request.getCookies().add(guard.getCookieName(), UNREADABLE_COOKIE);

        Response response = handle(guard, request);

        assertEquals(Status.SUCCESS_OK, response.getStatus());
        assertEquals("scott", request.getClientInfo().getUser().getIdentifier());
    }

    @Test
    void login_withTheCookieOfAnotherUser_switchesUser() throws Exception {
        CookieAuthenticator guard = newGuard();
        Request request = newLoginRequest("alice", "wonderland");
        request.getCookies().add(guard.getCookieName(), newCookie(guard, "scott", "tiger"));

        Response response = handle(guard, request);

        assertEquals("alice", request.getClientInfo().getUser().getIdentifier());
        String cookie = response.getCookieSettings().getFirstValue(guard.getCookieName());
        assertEquals("alice", guard.parseCredentials(cookie).getIdentifier());
    }

    @Test
    void login_withWrongPasswordAndValidCookie_isRefused() throws Exception {
        CookieAuthenticator guard = newGuard();
        Request request = newLoginRequest("scott", "wrong");
        request.getCookies().add(guard.getCookieName(), newCookie(guard, "scott", "tiger"));

        Response response = handle(guard, request);

        assertEquals(Status.CLIENT_ERROR_UNAUTHORIZED, response.getStatus());
        assertNull(response.getCookieSettings().getFirst(guard.getCookieName()));
    }

    @Test
    void request_withUnreadableCookie_keepsTheOtherCredentials() {
        CookieAuthenticator guard = newGuard();
        Request request = new Request(Method.GET, "http://toto.com/private");
        request.getResourceRef().setBaseRef("http://toto.com");
        request.setChallengeResponse(
                new ChallengeResponse(ChallengeScheme.HTTP_BASIC, "scott", "tiger"));
        request.getCookies().add(guard.getCookieName(), UNREADABLE_COOKIE);

        Response response = handle(guard, request);

        assertEquals(Status.SUCCESS_OK, response.getStatus());
    }

    private static CookieAuthenticator newGuard() {
        CookieAuthenticator guard =
                new CookieAuthenticator(null, false, "realm", "MyExtraSecretKey".getBytes());
        MapVerifier verifier = new MapVerifier();
        verifier.getLocalSecrets().put("scott", "tiger".toCharArray());
        verifier.getLocalSecrets().put("alice", "wonderland".toCharArray());
        guard.setVerifier(verifier);
        guard.setNext(new Restlet() {});
        return guard;
    }

    private static Request newLoginRequest(String identifier, String secret) {
        Request request = new Request(Method.POST, "http://toto.com/login");
        request.getResourceRef().setBaseRef("http://toto.com");
        Form form = new Form();
        form.add("login", identifier);
        form.add("password", secret);
        request.setEntity(form.getWebRepresentation());
        return request;
    }

    private static String newCookie(CookieAuthenticator guard, String identifier, String secret)
            throws Exception {
        return guard.formatCredentials(
                new ChallengeResponse(ChallengeScheme.HTTP_COOKIE, identifier, secret));
    }

    private static Response handle(CookieAuthenticator guard, Request request) {
        Response response = new Response(request);
        guard.handle(request, response);
        return response;
    }
}
