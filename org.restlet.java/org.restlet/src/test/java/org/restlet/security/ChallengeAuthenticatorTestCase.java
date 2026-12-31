/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.ChallengeScheme;
import org.restlet.data.Status;

/** Unit tests of the results of the verifier in {@link ChallengeAuthenticator}. */
class ChallengeAuthenticatorTestCase {

    /** Issue #1974: the result was ignored, so that the response had a 200 status. */
    @Test
    void authenticate_unsupportedOrUnexpectedResult_refusesTheCredentials() {
        for (int result : new int[] {Verifier.RESULT_UNSUPPORTED, 42}) {
            Response rechallenged = authenticate(result, false, true);
            assertEquals(Status.CLIENT_ERROR_UNAUTHORIZED, rechallenged.getStatus());
            assertEquals(1, rechallenged.getChallengeRequests().size());

            Response forbidden = authenticate(result, false, false);
            assertEquals(Status.CLIENT_ERROR_FORBIDDEN, forbidden.getStatus());
            assertTrue(forbidden.getChallengeRequests().isEmpty());

            Response optional = authenticate(result, true, true);
            assertEquals(Status.SUCCESS_OK, optional.getStatus());
            assertTrue(optional.getChallengeRequests().isEmpty());
        }
    }

    private static Response authenticate(int result, boolean optional, boolean rechallenging) {
        ChallengeAuthenticator authenticator =
                new ChallengeAuthenticator(
                        null,
                        optional,
                        ChallengeScheme.HTTP_BASIC,
                        "realm",
                        (request, response) -> result);
        authenticator.setRechallenging(rechallenging);
        Response response = new Response(new Request());
        assertFalse(authenticator.authenticate(response.getRequest(), response));
        return response;
    }
}
