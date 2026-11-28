/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import org.restlet.data.Method;
import org.restlet.data.Reference;
import org.restlet.data.Status;

/** Tests the redirection helpers of {@link Response}, including the 308 one (#1746). */
class ResponseRedirectionTestCase {

    private static Response newResponse() {
        return new Response(new Request(Method.POST, "http://localhost/old"));
    }

    @Test
    void redirectPermanent_answers301() {
        Response response = newResponse();

        response.redirectPermanent("http://localhost/new");

        assertEquals(Status.REDIRECTION_PERMANENT, response.getStatus());
    }

    @Test
    void redirectPermanentStrict_withUri_answers308WithTheLocation() {
        Response response = newResponse();

        response.redirectPermanentStrict("http://localhost/new");

        assertEquals(Status.REDIRECTION_PERMANENT_STRICT, response.getStatus());
        assertEquals("http://localhost/new", response.getLocationRef().toString());
    }

    @Test
    void redirectPermanentStrict_withReference_answers308WithTheLocation() {
        Response response = newResponse();

        response.redirectPermanentStrict(new Reference("http://localhost/new"));

        assertEquals(Status.REDIRECTION_PERMANENT_STRICT, response.getStatus());
        assertEquals("http://localhost/new", response.getLocationRef().toString());
    }

    @Test
    void redirectPermanentStrict_withRelativeUri_isResolvedAgainstTheRequest() {
        Response response = newResponse();

        response.redirectPermanentStrict("/new");

        assertEquals("http://localhost/new", response.getLocationRef().getTargetRef().toString());
    }
}
