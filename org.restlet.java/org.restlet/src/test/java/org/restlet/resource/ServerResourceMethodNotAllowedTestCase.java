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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.restlet.data.Method;
import org.restlet.data.Status;
import org.restlet.data.Tag;
import org.restlet.engine.Engine;
import org.restlet.representation.Representation;
import org.restlet.representation.RepresentationInfo;
import org.restlet.representation.StringRepresentation;

/**
 * Tests that a method that the resource does not support answers 405 (Method Not Allowed) and not
 * 412 (Precondition Failed) or 428 (Precondition Required) (#1752): RFC 9110 section 13.2.1
 * requires a server to ignore the preconditions when the response without them would be neither a
 * success nor a 412.
 */
class ServerResourceMethodNotAllowedTestCase {

    private static final Tag CURRENT = new Tag("current", false);

    private static final Tag OTHER = new Tag("other", false);

    private static Representation current() {
        StringRepresentation result = new StringRepresentation("body");
        result.setTag(CURRENT);
        return result;
    }

    /** Annotated resource that only reads. */
    public static class ReadOnlyResource extends ServerResource {

        @Get
        public Representation read() {
            return current();
        }
    }

    /** Annotated resource that reads and replaces. */
    public static class ReadWriteResource extends ServerResource {

        int putCount;

        @Get
        public Representation read() {
            return current();
        }

        @Put
        public Representation replace(Representation entity) {
            putCount++;
            return new StringRepresentation("put-result");
        }
    }

    /** Classic resource: it overrides {@code get()} and declares nothing. */
    static class ClassicResource extends ServerResource {

        @Override
        protected Representation get() {
            return current();
        }
    }

    /** Classic resource whose developer declares the supported methods. */
    static class DeclaringClassicResource extends ClassicResource {

        @Override
        public void updateAllowedMethods() {
            getAllowedMethods().clear();
            getAllowedMethods().addAll(Set.of(Method.GET, Method.HEAD));
        }
    }

    /** The recipe of the Javadoc of {@code getPreconditionStatus}: 428 for a write. */
    public static class ConditionalWritesResource extends ReadOnlyResource {

        private boolean isWrite() {
            return Method.PUT.equals(getMethod())
                    || Method.PATCH.equals(getMethod())
                    || Method.DELETE.equals(getMethod());
        }

        @Override
        protected boolean hasPreconditions() {
            return super.hasPreconditions() || isWrite();
        }

        @Override
        protected Status getPreconditionStatus(RepresentationInfo info) {
            if (isWrite() && !getConditions().hasSome()) {
                return Status.CLIENT_ERROR_PRECONDITION_REQUIRED;
            }
            return super.getPreconditionStatus(info);
        }
    }

    /** Same recipe on a resource that supports PUT. */
    public static class WritableConditionalResource extends ConditionalWritesResource {

        @Put
        public Representation replace(Representation entity) {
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

    private static <T extends ServerResource> T handled(T resource, Method method, Tag ifMatch) {
        ServerResourcePreconditionsTestCase.init(resource, method);
        resource.setNegotiated(false);
        if (ifMatch != null) {
            resource.getConditions().setMatch(List.of(ifMatch));
        }
        resource.handle();
        return resource;
    }

    // ---------------------------------------------------------------------------------------
    // The method is not declared: 405 wins over the failing precondition
    // ---------------------------------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {"PUT", "DELETE", "POST", "PATCH"})
    void failingIfMatch_onAMethodTheResourceDoesNotSupport_answers405(String method) {
        ReadOnlyResource resource = handled(new ReadOnlyResource(), Method.valueOf(method), OTHER);

        assertEquals(Status.CLIENT_ERROR_METHOD_NOT_ALLOWED, resource.getStatus(), method);
    }

    @Test
    void failingIfNoneMatchAll_onAMethodTheResourceDoesNotSupport_answers405() {
        ReadOnlyResource resource =
                ServerResourcePreconditionsTestCase.init(new ReadOnlyResource(), Method.PUT);
        resource.getConditions().setNoneMatch(List.of(Tag.ALL));

        resource.handle();

        assertEquals(Status.CLIENT_ERROR_METHOD_NOT_ALLOWED, resource.getStatus());
    }

    @Test
    void the405_listsTheSupportedMethods() {
        ReadOnlyResource resource = handled(new ReadOnlyResource(), Method.PUT, OTHER);

        assertTrue(resource.getAllowedMethods().contains(Method.GET));
        assertFalse(resource.getAllowedMethods().contains(Method.PUT));
    }

    @Test
    void the428Recipe_onAMethodTheResourceDoesNotSupport_answers405() {
        ConditionalWritesResource resource =
                handled(new ConditionalWritesResource(), Method.PUT, null);

        assertEquals(Status.CLIENT_ERROR_METHOD_NOT_ALLOWED, resource.getStatus());
    }

    @Test
    void aClassicResourceThatDeclaresItsMethods_gets405() {
        DeclaringClassicResource resource =
                handled(new DeclaringClassicResource(), Method.PUT, OTHER);

        assertEquals(Status.CLIENT_ERROR_METHOD_NOT_ALLOWED, resource.getStatus());
    }

    // ---------------------------------------------------------------------------------------
    // Guards: nothing changes where the method is supported or where nothing is declared
    // ---------------------------------------------------------------------------------------

    @Test
    void failingIfMatch_onASupportedMethod_stillAnswers412WithoutAnAllowHeader() {
        ReadWriteResource resource = handled(new ReadWriteResource(), Method.PUT, OTHER);

        assertEquals(Status.CLIENT_ERROR_PRECONDITION_FAILED, resource.getStatus());
        assertEquals(0, resource.putCount);
        assertTrue(resource.getAllowedMethods().isEmpty(), "no Allow on a 412");
    }

    @Test
    void matchingIfMatch_onASupportedMethod_performsTheWrite() {
        ReadWriteResource resource = handled(new ReadWriteResource(), Method.PUT, CURRENT);

        assertEquals(1, resource.putCount);
    }

    @Test
    void get_withMatchingIfNoneMatch_stillAnswers304() {
        ReadWriteResource resource =
                ServerResourcePreconditionsTestCase.init(new ReadWriteResource(), Method.GET);
        resource.getConditions().setNoneMatch(List.of(CURRENT));

        resource.handle();

        assertEquals(Status.REDIRECTION_NOT_MODIFIED, resource.getStatus());
    }

    /** The framework does not discover overridden methods: nothing declared, nothing changes. */
    @Test
    void aClassicResourceThatDeclaresNothing_keepsAnswering412() {
        ClassicResource resource = handled(new ClassicResource(), Method.PUT, OTHER);

        assertEquals(Status.CLIENT_ERROR_PRECONDITION_FAILED, resource.getStatus());
    }

    @Test
    void the428Recipe_onASupportedMethod_stillAnswers428() {
        WritableConditionalResource resource =
                handled(new WritableConditionalResource(), Method.PUT, null);

        assertEquals(Status.CLIENT_ERROR_PRECONDITION_REQUIRED, resource.getStatus());
    }

    @Test
    void withoutPreconditions_aMethodTheResourceDoesNotSupport_stillAnswers405() {
        ReadOnlyResource resource = handled(new ReadOnlyResource(), Method.PUT, null);

        assertEquals(Status.CLIENT_ERROR_METHOD_NOT_ALLOWED, resource.getStatus());
    }
}
