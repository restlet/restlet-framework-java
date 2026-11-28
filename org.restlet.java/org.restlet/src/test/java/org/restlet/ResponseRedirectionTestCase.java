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
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.restlet.data.Method;
import org.restlet.data.Reference;
import org.restlet.data.Status;
import org.restlet.resource.ServerResource;
import org.restlet.routing.Redirector;
import org.restlet.routing.Router;
import org.restlet.routing.TemplateRoute;
import org.restlet.util.WrapperResponse;

/**
 * Tests the redirection helpers of {@link Response}, {@link WrapperResponse},
 * {@link ServerResource} and {@link Router}, including the 308 ones (#1746).
 */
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

    @Test
    void wrapperResponse_delegatesRedirectPermanentStrict() {
        Response wrapped = newResponse();
        WrapperResponse wrapper = new WrapperResponse(wrapped);

        wrapper.redirectPermanentStrict("http://localhost/strict");
        assertEquals(Status.REDIRECTION_PERMANENT_STRICT, wrapped.getStatus());

        wrapper.redirectPermanentStrict(new Reference("http://localhost/strict2"));
        assertEquals(Status.REDIRECTION_PERMANENT_STRICT, wrapped.getStatus());
        assertEquals("http://localhost/strict2", wrapped.getLocationRef().toString());
    }

    @Test
    void serverResource_redirectPermanentStrict_setsLocationAnd308() {
        ServerResource resource = new ServerResource() {
        };
        Response response = newResponse();
        resource.init(new Context(), response.getRequest(), response);

        resource.redirectPermanentStrict("http://localhost/target");
        assertEquals(Status.REDIRECTION_PERMANENT_STRICT, response.getStatus());
        assertEquals("http://localhost/target", response.getLocationRef().toString());

        resource.redirectPermanentStrict(new Reference("http://localhost/target2"));
        assertEquals("http://localhost/target2", response.getLocationRef().toString());
    }

    @Test
    void router_redirectPermanentStrict_attachesRedirectorWithPermanentStrictMode() {
        Router router = new Router(new Context());

        TemplateRoute route = router.redirectPermanentStrict("/old", "/new");

        assertTrue(route.getNext() instanceof Redirector);
        assertEquals(Redirector.MODE_CLIENT_PERMANENT_STRICT,
                ((Redirector) route.getNext()).getMode());
    }
}
