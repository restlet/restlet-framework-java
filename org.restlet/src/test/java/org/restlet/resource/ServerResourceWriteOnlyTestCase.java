/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.resource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.data.Method;
import org.restlet.data.Status;
import org.restlet.data.Tag;
import org.restlet.engine.Engine;
import org.restlet.representation.Representation;
import org.restlet.representation.RepresentationInfo;
import org.restlet.representation.StringRepresentation;

/**
 * Tests the conditional writes to a resource that cannot be read (#1753): the 405 of the missing
 * GET must not hide a PUT that the resource supports. Without validators, the preconditions are
 * evaluated as for a resource with no known representation.
 */
class ServerResourceWriteOnlyTestCase {

    private static final Tag CURRENT = new Tag("current", false);

    private static final Tag OTHER = new Tag("other", false);

    /** Annotated resource that only writes. */
    public static class WriteOnlyResource extends ServerResource {

        int putCount;

        @Put
        public Representation replace(Representation entity) {
            putCount++;
            return new StringRepresentation("put-result");
        }
    }

    /** Write-only resource that provides its validators through the light hook. */
    public static class WriteOnlyWithInfoResource extends WriteOnlyResource {

        @Override
        protected RepresentationInfo getInfo() {
            return new RepresentationInfo((org.restlet.data.MediaType) null, CURRENT);
        }
    }

    /** Write-only resource whose developer sets his own error when asked for the validators. */
    public static class WriteOnlyWithOwnErrorResource extends WriteOnlyResource {

        @Override
        protected Representation get() {
            setStatus(Status.SERVER_ERROR_SERVICE_UNAVAILABLE);
            return null;
        }
    }

    /** Classic resource: it overrides {@code put()} and declares nothing. */
    static class ClassicWriteOnlyResource extends ServerResource {

        int putCount;

        @Override
        protected Representation put(Representation entity) {
            putCount++;
            return new StringRepresentation("put-result");
        }
    }

    @BeforeEach
    void setUpEach() {
        Engine.clearThreadLocalVariables();
        Engine.register();
    }

    @AfterEach
    void tearDownEach() {
        Engine.clearThreadLocalVariables();
    }

    private static <T extends ServerResource> T put(
            T resource, List<Tag> match, List<Tag> noneMatch) {
        ServerResourcePreconditionsTestCase.init(resource, Method.PUT);
        resource.setNegotiated(false);
        if (match != null) {
            resource.getConditions().setMatch(match);
        }
        if (noneMatch != null) {
            resource.getConditions().setNoneMatch(noneMatch);
        }
        resource.handle();
        return resource;
    }

    // ---------------------------------------------------------------------------------------
    // The resource supports PUT but cannot be read: no validator is known
    // ---------------------------------------------------------------------------------------

    @Test
    void ifMatch_onAWriteOnlyResource_answers412NotTheGet405() {
        WriteOnlyResource resource = put(new WriteOnlyResource(), List.of(OTHER), null);

        assertEquals(Status.CLIENT_ERROR_PRECONDITION_FAILED, resource.getStatus());
        assertEquals(0, resource.putCount);
    }

    @Test
    void ifNoneMatchAll_onAWriteOnlyResource_performsTheWrite() {
        WriteOnlyResource resource = put(new WriteOnlyResource(), null, List.of(Tag.ALL));

        assertTrue(resource.getStatus().isSuccess(), String.valueOf(resource.getStatus()));
        assertEquals(1, resource.putCount);
    }

    @Test
    void ifNoneMatchWithATag_onAWriteOnlyResource_performsTheWrite() {
        WriteOnlyResource resource = put(new WriteOnlyResource(), null, List.of(OTHER));

        assertTrue(resource.getStatus().isSuccess(), String.valueOf(resource.getStatus()));
        assertEquals(1, resource.putCount);
    }

    // ---------------------------------------------------------------------------------------
    // Guards
    // ---------------------------------------------------------------------------------------

    @Test
    void withoutPreconditions_aWriteOnlyResource_performsTheWrite() {
        WriteOnlyResource resource = put(new WriteOnlyResource(), null, null);

        assertTrue(resource.getStatus().isSuccess(), String.valueOf(resource.getStatus()));
        assertEquals(1, resource.putCount);
    }

    @Test
    void aWriteOnlyResourceThatProvidesItsValidators_evaluatesThem() {
        WriteOnlyWithInfoResource matching =
                put(new WriteOnlyWithInfoResource(), List.of(CURRENT), null);
        WriteOnlyWithInfoResource other =
                put(new WriteOnlyWithInfoResource(), List.of(OTHER), null);

        assertTrue(matching.getStatus().isSuccess(), String.valueOf(matching.getStatus()));
        assertEquals(1, matching.putCount);
        assertEquals(Status.CLIENT_ERROR_PRECONDITION_FAILED, other.getStatus());
        assertEquals(0, other.putCount);
    }

    /** An error that the developer sets while the validators are retrieved is kept (#129). */
    @Test
    void anErrorSetByTheResourceItself_isKept() {
        WriteOnlyWithOwnErrorResource resource =
                put(new WriteOnlyWithOwnErrorResource(), List.of(OTHER), null);

        assertEquals(Status.SERVER_ERROR_SERVICE_UNAVAILABLE, resource.getStatus());
        assertEquals(0, resource.putCount);
    }

    /** The framework does not discover overridden methods: nothing declared, nothing changes. */
    @Test
    void aClassicWriteOnlyResourceThatDeclaresNothing_keepsAnswering405() {
        ClassicWriteOnlyResource resource =
                put(new ClassicWriteOnlyResource(), List.of(OTHER), null);

        assertEquals(Status.CLIENT_ERROR_METHOD_NOT_ALLOWED, resource.getStatus());
        assertEquals(0, resource.putCount);
    }
}
