/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.resource;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.logging.Level;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.Uniform;
import org.restlet.data.ChallengeRequest;
import org.restlet.data.Conditions;
import org.restlet.data.CookieSetting;
import org.restlet.data.Dimension;
import org.restlet.data.Form;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.data.Reference;
import org.restlet.data.ServerInfo;
import org.restlet.data.Status;
import org.restlet.engine.resource.AnnotationInfo;
import org.restlet.engine.resource.AnnotationUtils;
import org.restlet.engine.resource.MethodAnnotationInfo;
import org.restlet.engine.resource.VariantInfo;
import org.restlet.representation.Representation;
import org.restlet.representation.RepresentationInfo;
import org.restlet.representation.Variant;
import org.restlet.routing.Filter;
import org.restlet.routing.Router;
import org.restlet.security.Role;
import org.restlet.service.ConverterService;
import org.restlet.util.Series;

/**
 * Base class for server-side resources. It acts as a wrapper to a given call, including the
 * incoming {@link Request} and the outgoing {@link Response}.<br>
 * <br>
 * It's life cycle is managed by a {@link Finder} created either explicitly or more likely
 * implicitly when your {@link ServerResource} subclass is attached to a {@link Filter} or a {@link
 * Router} via the {@link Filter#setNext(Class)} or {@link Router#attach(String, Class)} methods for
 * example. After instantiation using the default constructor, the final {@link #init(Context,
 * Request, Response)} method is invoked, setting the context, request, and response. You can
 * intercept this by overriding the {@link #doInit()} method. Then, if the response status is still
 * a success, the {@link #handle()} method is invoked to actually handle the call. Finally, the
 * final {@link #release()} method is invoked to do the necessary cleanup, which you can intercept
 * by overriding the {@link #doRelease()} method. During this life cycle, if any exception is
 * caught, then the {@link #doCatch(Throwable)} method is invoked.<br>
 * <br>
 * Note that when an annotated method manually sets the response entity, if this entity is
 * available, then it will be preserved and the result of the annotated method ignored.<br>
 * <br>
 * In addition, there are two ways to declare representation variants, one is based on the {@link
 * #getVariants()} method and another one on the annotated methods. Both approaches can't, however,
 * be used at the same time for now.<br>
 * <br>
 * Concurrency note: contrary to the {@link org.restlet.Uniform} class and its main {@link Restlet}
 * subclass where a single instance can handle several calls concurrently, one instance of {@link
 * ServerResource} is created for each call handled and accessed by only one thread at a time.
 *
 * @author Jerome Louvel
 */
public abstract class ServerResource extends Resource {

    /** Indicates if annotations are supported. */
    private volatile boolean annotated;

    /** Indicates if conditional handling is enabled. */
    private volatile boolean conditional;

    /** The description. */
    private volatile String description;

    /** Indicates if the identified resource exists. */
    private volatile boolean existing;

    /**
     * Indicates if the preconditions are ignored when the status set while retrieving the
     * validators is neither a success nor 412.
     */
    private volatile boolean ignoringPreconditionsOnNonSuccess;

    /** The display name. */
    private volatile String name;

    /** Indicates if content negotiation of response entities is enabled. */
    private volatile boolean negotiated;

    /** Modifiable list of variants. */
    private volatile List<Variant> variants;

    /**
     * Initializer block to ensure that the basic properties are initialized consistently across
     * constructors.
     */
    {
        this.annotated = true;
        this.conditional = true;
        this.existing = true;
        this.ignoringPreconditionsOnNonSuccess = false;
        this.negotiated = true;
        this.variants = null;
    }

    /**
     * Default constructor. Note that the {@link #init(Context, Request, Response)}() method will be
     * invoked right after the creation of the resource.
     */
    protected ServerResource() {}

    /**
     * Ask the connector to abort the related network connection, for example, immediately closing
     * the socket.
     */
    public void abort() {
        getResponse().abort();
    }

    /**
     * Asks the response to immediately commit making it ready to be sent back to the client. Note
     * that all server connectors don't necessarily support this feature.
     */
    public void commit() {
        getResponse().commit();
    }

    /**
     * Deletes the resource and all its representations. This method is only invoked if content
     * negotiation has been disabled as indicated by the {@link #isNegotiated()}, otherwise the
     * {@link #delete(Variant)} method is invoked.<br>
     * <br>
     * The default behavior is to set the response status to {@link
     * org.restlet.data.Status#CLIENT_ERROR_METHOD_NOT_ALLOWED}.
     *
     * @return The optional response entity.
     * @throws ResourceException
     * @see <a href="http://www.w3.org/Protocols/rfc2616/rfc2616-sec9.html#sec9.7" >HTTP DELETE
     *     method</a>
     */
    protected Representation delete() throws ResourceException {
        Representation result = null;
        MethodAnnotationInfo annotationInfo = getAnnotation(Method.DELETE);

        if (annotationInfo != null) {
            result = doHandle(annotationInfo, null);
        } else {
            doError(Status.CLIENT_ERROR_METHOD_NOT_ALLOWED);
        }

        return result;
    }

    /**
     * Deletes the resource and all its representations. A variant parameter is passed to indicate
     * which representation should be returned, if any.<br>
     * <br>
     * This method is only invoked if content negotiation has been enabled as indicated by the
     * {@link #isNegotiated()}, otherwise the {@link #delete()} method is invoked.<br>
     * <br>
     * The default behavior is to set the response status to {@link
     * org.restlet.data.Status#CLIENT_ERROR_METHOD_NOT_ALLOWED}.
     *
     * @param variant The variant of the response entity.
     * @return The optional response entity.
     * @throws ResourceException
     * @see #get(Variant)
     * @see <a href="http://www.w3.org/Protocols/rfc2616/rfc2616-sec9.html#sec9.7" >HTTP DELETE
     *     method</a>
     */
    protected Representation delete(Variant variant) throws ResourceException {
        Representation result = null;

        if (variant instanceof VariantInfo variantInfo) {
            result = doHandle(variantInfo.getAnnotationInfo(), variant);
        } else {
            doError(Status.CLIENT_ERROR_METHOD_NOT_ALLOWED);
        }

        return result;
    }

    /**
     * Describes the available variants to help client-side content negotiation. Return null by
     * default.
     *
     * @return The description of available variants.
     */
    protected Representation describeVariants() {
        return null;

        // The list of all variants is transmitted to the client
        // final ReferenceList refs = new ReferenceList(variants.size());
        // for (final Variant variant : variants) {
        // if (variant.getIdentifier() != null) {
        // refs.add(variant.getIdentifier());
        // }
        // }
        //
        // result = refs.getTextRepresentation();
        // return result;
    }

    /**
     * Invoked when an error or an exception is caught during initialization, handling, or
     * releasing. By default, updates the response's status with the result of {@link
     * org.restlet.service.StatusService#toStatus(Throwable, Resource)}.
     *
     * @param throwable The caught error or exception.
     */
    @Override
    protected void doCatch(Throwable throwable) {
        final Level level;
        Status status = getStatusService().toStatus(throwable, this);

        if (status.isServerError()) {
            level = Level.SEVERE;
        } else if (status.isConnectorError()) {
            level = Level.INFO;
        } else if (status.isClientError()) {
            level = Level.FINE;
        } else {
            level = Level.INFO;
        }

        getLogger().log(level, "Exception or error caught in server resource", throwable);

        if (getResponse() != null) {
            getResponse().setStatus(status);
            Representation errorEntity = getStatusService().toRepresentation(status, this);
            getResponse().setEntity(errorEntity);
        }
    }

    /**
     * Handles a call by first verifying the optional request conditions and continue the processing
     * if possible. Note that to evaluate those conditions, {@link #getInfo()} or {@link
     * #getInfo(Variant)} methods might be invoked, whatever the method of the call is: a
     * conditional PUT, POST or DELETE first retrieves the validators (tag and modification date) of
     * the current representation. As {@link #getInfo()} calls {@link #get()} by default, override
     * it to return a lighter {@link RepresentationInfo} when building the representation is costly.
     * <br>
     * <br>
     * RFC 9110 section 13.2.1 requires the conditions to be ignored if the status set while
     * retrieving the validators is neither a success (2xx) nor 412 (Precondition Failed), as errors
     * and redirections take precedence over the preconditions. This is only done if {@link
     * #isIgnoringPreconditionsOnNonSuccess()} is true, which is not the default.<br>
     * <br>
     * A resource that supports the method but not GET (for example an annotated {@code @Put} only,
     * or one that declares its methods with {@link #updateAllowedMethods()}) cannot be read, so no
     * validator is known: the preconditions are evaluated as for a resource with no known
     * representation ({@code If-Match} fails with 412, {@code If-None-Match} passes). To get real
     * conditional writes on such a resource, override {@link #getInfo()} to provide the validators.
     * <br>
     * <br>
     * To add a precondition, override {@link #hasPreconditions()} and {@link
     * #getPreconditionStatus(RepresentationInfo)} rather than this method.
     *
     * @return The response entity.
     * @throws ResourceException
     */
    protected Representation doConditionalHandle() throws ResourceException {

        if (!hasPreconditions()) {
            return isNegotiated() ? doNegotiatedHandle() : doHandle();
        }

        Representation result = null;

        RepresentationInfo resultInfo = null;
        if (existing) {
            resultInfo = retrieveValidatorsAndEvaluate();
        } else {
            doConditionalHandle(resultInfo);
        }

        if ((Method.GET.equals(getMethod()) || Method.HEAD.equals(getMethod()))
                && resultInfo instanceof Representation representation) {
            result = representation;
        } else if ((getStatus() != null) && getStatus().isSuccess()) {
            // Conditions were passed successfully, continue the normal processing.
            if (isNegotiated()) {
                // Reset the list of variants, as the method differs.
                getVariants().clear();
                result = doNegotiatedHandle();
            } else {
                result = doHandle();
            }
        }

        return result;
    }

    /**
     * Retrieves the validators of the current representation of an existing resource and evaluates
     * the preconditions against them.
     *
     * @return The current representation, or null if it could not be retrieved.
     */
    private RepresentationInfo retrieveValidatorsAndEvaluate() {
        Status before = getStatus();
        RepresentationInfo resultInfo = doGetInfoAndHandleErrors();

        if (resultInfo != null) {
            doConditionalHandle(resultInfo);
        } else if (isGetNotAllowed()) {
            // The resource supports the method but cannot be read, so no validator is known
            // (#1753): the 405 of the missing GET does not concern this request. The
            // preconditions are evaluated as for a resource with no known representation.
            setStatus(before);
            getAllowedMethods().clear();
            doConditionalHandle((RepresentationInfo) null);
        }

        return resultInfo;
    }

    /**
     * Handles a call by first verifying the optional request conditions.
     *
     * @param resultInfo The resource's representation.
     */
    private void doConditionalHandle(final RepresentationInfo resultInfo) {
        Status current = getStatus();

        if (isIgnoringPreconditionsOnNonSuccess()
                && current != null
                && !current.isSuccess()
                && !Status.CLIENT_ERROR_PRECONDITION_FAILED.equals(current)) {
            // RFC 9110 section 13.2.1: the preconditions are ignored when the response
            // without them is not a success (or 412), such as an error or a redirection
            // that the resource has already set.
            return;
        }

        Status status = getPreconditionStatus(resultInfo);

        if (status != null) {
            if (status.isError()) {
                // RFC 9110 section 13.2.1: a failure that does not depend on the preconditions,
                // such as a method that the resource does not support, takes precedence.
                doError(
                        isDeclaredUnsupported(getMethod())
                                ? Status.CLIENT_ERROR_METHOD_NOT_ALLOWED
                                : status);
            } else {
                setStatus(status);
            }
        }
    }

    /**
     * Indicates that retrieving the validators answered 405 because the resource declares that it
     * does not support GET, for a request whose method is not GET nor HEAD.
     *
     * @return True if the validators cannot be retrieved for that reason.
     */
    private boolean isGetNotAllowed() {
        return Status.CLIENT_ERROR_METHOD_NOT_ALLOWED.equals(getStatus())
                && !Method.GET.equals(getMethod())
                && !Method.HEAD.equals(getMethod())
                && isDeclaredUnsupported(Method.GET);
    }

    /**
     * Indicates if the resource declares the supported methods (see {@link
     * #updateAllowedMethods()}) and the given method is not one of them. A resource that declares
     * nothing, such as one that overrides the methods of this class without annotating them, is not
     * guessed at: the method is then not considered as unsupported.
     *
     * @param method The request method.
     * @return True if the supported methods are declared and do not contain the method.
     */
    private boolean isDeclaredUnsupported(Method method) {
        Set<Method> allowed = getAllowedMethods();

        if (allowed == null) {
            return false;
        }

        // Keep the allowed methods as they were: they are only written for a 405.
        Set<Method> previous = new HashSet<>(allowed);

        try {
            updateAllowedMethods();
            Set<Method> declared = getAllowedMethods();
            return !declared.isEmpty() && !declared.contains(method);
        } finally {
            Set<Method> current = getAllowedMethods();
            current.clear();
            current.addAll(previous);
        }
    }

    /**
     * Indicates if the request carries preconditions to evaluate before handling the call. If so,
     * the validators of the current representation are retrieved (see {@link #getInfo()}) and
     * passed to {@link #getPreconditionStatus(RepresentationInfo)}.<br>
     * <br>
     * By default, it tests the standard conditional headers of the request (see {@link
     * #getConditions()}). Override it, together with {@link
     * #getPreconditionStatus(RepresentationInfo)}, to evaluate other preconditions.
     *
     * @return True if there are preconditions to evaluate.
     */
    protected boolean hasPreconditions() {
        Conditions conditions = getConditions();
        return conditions != null && conditions.hasSome();
    }

    /**
     * Evaluates the preconditions of the request against the current representation of the resource
     * (RFC 9110 section 13.2). Only invoked if {@link #hasPreconditions()} is true.<br>
     * <br>
     * By default, it evaluates the standard conditional headers of the request (see {@link
     * org.restlet.data.Conditions#getStatus(Method, RepresentationInfo)}). To add a precondition,
     * call this method from the override and evaluate the extra one if the standard ones hold.<br>
     * <br>
     * <b>Example:</b> a resource requiring conditional writes, to avoid the "lost update" problem,
     * answers 428 (Precondition Required, RFC 6585) to a write that has no precondition:
     *
     * <pre>
     * &#64;Override
     * protected boolean hasPreconditions() {
     *     return super.hasPreconditions() || isWrite();
     * }
     *
     * &#64;Override
     * protected Status getPreconditionStatus(RepresentationInfo info) {
     *     if (isWrite() &amp;&amp; !getConditions().hasSome()) {
     *         return Status.CLIENT_ERROR_PRECONDITION_REQUIRED;
     *     }
     *     return super.getPreconditionStatus(info);
     * }
     * </pre>
     *
     * Note that the validators of the resource are retrieved before this method is invoked (see
     * {@link #getInfo()}), so the 428 costs one call to it.<br>
     * <br>
     * If the status returned is an error but the resource declares its supported methods (see
     * {@link #updateAllowedMethods()}) without the method of the request, the answer is {@link
     * Status#CLIENT_ERROR_METHOD_NOT_ALLOWED} instead: RFC 9110 section 13.2.1 gives precedence to
     * the failures that do not depend on the preconditions. It is the case of the annotated
     * methods, which are the declaration by default. A resource that overrides the methods of this
     * class instead of annotating them declares nothing, and is not guessed at: it can override
     * {@link #updateAllowedMethods()} to declare them.
     *
     * @param resultInfo The current representation of the resource, or null if the resource does
     *     not exist.
     * @return Null if the preconditions hold, otherwise the status to answer, for example {@link
     *     Status#CLIENT_ERROR_PRECONDITION_FAILED} or {@link Status#REDIRECTION_NOT_MODIFIED}.
     */
    protected Status getPreconditionStatus(RepresentationInfo resultInfo) {
        Conditions conditions = getConditions();
        return conditions == null ? null : conditions.getStatus(getMethod(), resultInfo);
    }

    /**
     * Returns a descriptor of the response entity returned by a negotiated {@link Method#GET} call.
     *
     * @return The response entity.
     */
    private RepresentationInfo doGetInfoAndHandleErrors() {
        RepresentationInfo resultInfo = null;

        if (isNegotiated()) {
            Variant preferredVariant = getPreferredVariant(getVariants(Method.GET));

            if (preferredVariant == null && getConnegService().isStrict()) {
                doError(Status.CLIENT_ERROR_NOT_ACCEPTABLE);
            } else {
                resultInfo = doGetInfo(preferredVariant);
            }
        } else {
            resultInfo = doGetInfo();
        }

        if (resultInfo == null) {
            if ((getStatus() == null)
                    || (getStatus().isSuccess()
                            && !Status.SUCCESS_NO_CONTENT.equals(getStatus()))) {
                doError(Status.CLIENT_ERROR_NOT_FOUND);
            } else {
                // Keep the current status as the developer might
                // prefer a special status like 'method not authorized'.
            }
        }

        return resultInfo;
    }

    /** By default, it sets the status on the response. */
    @Override
    protected void doError(Status errorStatus) {
        setStatus(errorStatus);
    }

    /**
     * Returns a descriptor of the response entity returned by a {@link Method#GET} call.
     *
     * @return The response entity.
     * @throws ResourceException
     */
    private RepresentationInfo doGetInfo() throws ResourceException {
        final RepresentationInfo result;

        MethodAnnotationInfo annotationInfo = getAnnotation(Method.GET);

        if (annotationInfo != null) {
            result = doHandle(annotationInfo, null);
        } else {
            result = getInfo();
        }

        return result;
    }

    /**
     * Returns a descriptor of the response entity returned by a negotiated {@link Method#GET} call.
     *
     * @param variant The selected variant descriptor.
     * @return The response entity descriptor.
     * @throws ResourceException
     */
    private RepresentationInfo doGetInfo(Variant variant) throws ResourceException {
        final RepresentationInfo result;

        if (variant != null) {
            result =
                    switch (variant) {
                        case VariantInfo variantInfo ->
                                doHandle(variantInfo.getAnnotationInfo(), variant);
                        case RepresentationInfo representationInfo -> representationInfo;
                        default -> getInfo(variant);
                    };
        } else {
            result = doGetInfo();
        }

        return result;
    }

    /**
     * Effectively handles a call without content negotiation of the response entity. The default
     * behavior is to dispatch the call to one of the {@link #get()}, {@link #post(Representation)},
     * {@link #put(Representation)}, {@link #delete()}, {@link #head()} or {@link #options()}
     * methods.
     *
     * @return The response entity.
     * @throws ResourceException
     */
    protected Representation doHandle() throws ResourceException {
        Representation result = null;
        Method method = getMethod();

        if (method == null) {
            setStatus(Status.CLIENT_ERROR_BAD_REQUEST, "No method specified");
        } else {
            if (method.equals(Method.PUT)) {
                result = put(getRequestEntity());
            } else if (method.equals(Method.PATCH)) {
                result = patch(getRequestEntity());
            } else if (isExisting()) {
                if (method.equals(Method.GET)) {
                    result = get();
                } else if (method.equals(Method.POST)) {
                    result = post(getRequestEntity());
                } else if (method.equals(Method.DELETE)) {
                    result = delete();
                } else if (method.equals(Method.HEAD)) {
                    result = head();
                } else if (method.equals(Method.OPTIONS)) {
                    result = options();
                } else {
                    result = doHandle(method, getQuery(), getRequestEntity());
                }
            } else {
                doError(Status.CLIENT_ERROR_NOT_FOUND);
            }
        }

        return result;
    }

    /**
     * Effectively handles a call with content negotiation of the response entity using an annotated
     * method.
     *
     * @param annotationInfo The annotation descriptor.
     * @param variant The response variant expected (can be null).
     * @return The response entity.
     * @throws ResourceException
     */
    protected Representation doHandle(MethodAnnotationInfo annotationInfo, Variant variant)
            throws ResourceException {
        Representation result = null;
        Class<?>[] parameterTypes = annotationInfo.getJavaInputTypes();

        // Invoke the annotated method and get the resulting object.
        Object resultObject;

        try {
            if (parameterTypes.length > 0) {
                Object[] parameters = getParameters(parameterTypes, variant);
                resultObject = annotationInfo.getJavaMethod().invoke(this, parameters);
            } else {
                resultObject = annotationInfo.getJavaMethod().invoke(this);
            }

            if (resultObject != null) {
                result = toRepresentation(resultObject, variant);
            }

        } catch (IllegalArgumentException | IllegalAccessException | IOException e) {
            throw new ResourceException(e);
        } catch (InvocationTargetException e) {
            if (e.getTargetException() instanceof ResourceException resourceException) {
                throw resourceException;
            }

            throw new ResourceException(e.getTargetException());
        }

        return result;
    }

    /** Computes the parameters based on the given variant and the method's parameter types. */
    private Object[] getParameters(final Class<?>[] parameterTypes, final Variant variant) {
        final List<Object> parameters = new ArrayList<>();

        Object parameter;
        for (Class<?> parameterType : parameterTypes) {
            if (Variant.class.equals(parameterType)) {
                parameters.add(variant);
            } else {
                if (getRequestEntity() != null
                        && getRequestEntity().isAvailable()
                        && getRequestEntity().getSize() != 0) {
                    // Assume there is content to be read.
                    // NB: it does not handle the case where the size is
                    // unknown, but there is no content.
                    parameter = toObject(getRequestEntity(), parameterType);

                    if (parameter == null) {
                        throw new ResourceException(Status.CLIENT_ERROR_UNSUPPORTED_MEDIA_TYPE);
                    }
                } else {
                    parameter = null;
                }

                parameters.add(parameter);
            }
        }
        return parameters.toArray();
    }

    /**
     * Handles a call and checks the request's method and entity. If the method is not supported,
     * the response status is set to {@link
     * org.restlet.data.Status#CLIENT_ERROR_METHOD_NOT_ALLOWED}. If the request's entity is no
     * supported, the response status is set to {@link Status#CLIENT_ERROR_UNSUPPORTED_MEDIA_TYPE}.
     *
     * @param method The request method.
     * @param query The query parameters.
     * @param entity The request entity (can be null, or unavailable).
     * @return The response entity.
     */
    private Representation doHandle(Method method, Form query, Representation entity)
            throws ResourceException {
        Representation result = null;

        if (getAnnotation(method) != null) {
            // We know the method is supported, let's check the entity.
            MethodAnnotationInfo annotationInfo = getAnnotation(method, query, entity);

            if (annotationInfo != null) {
                result = doHandle(annotationInfo, null);
            } else {
                // The request entity is not supported.
                doError(Status.CLIENT_ERROR_UNSUPPORTED_MEDIA_TYPE);
            }
        } else {
            doError(Status.CLIENT_ERROR_METHOD_NOT_ALLOWED);
        }

        return result;
    }

    /**
     * Effectively handles a call with content negotiation of the response entity. The default
     * behavior is to dispatch the call to one of the {@link #get(Variant)}, {@link
     * #post(Representation, Variant)}, {@link #put(Representation, Variant)}, {@link
     * #delete(Variant)}, {@link #head(Variant)} or {@link #options(Variant)} methods.
     *
     * @param variant The response variant expected.
     * @return The response entity.
     * @throws ResourceException
     */
    protected Representation doHandle(Variant variant) throws ResourceException {
        Method method = getMethod();
        if (method == null) {
            setStatus(Status.CLIENT_ERROR_BAD_REQUEST, "No method specified");
            return null;
        }

        if (Method.PUT.equals(method)) {
            return put(getRequestEntity(), variant);
        } else if (Method.PATCH.equals(method)) {
            return patch(getRequestEntity(), variant);
        } else if (isExisting()) {
            return handleExistingResource(method, variant);
        } else {
            doError(Status.CLIENT_ERROR_NOT_FOUND);
        }

        return null;
    }

    /** Returns the resource's representation assuming it exists. */
    private Representation handleExistingResource(final Method method, final Variant variant) {
        if (Method.GET.equals(method)) {
            return (variant instanceof Representation representation)
                    ? representation
                    : get(variant);
        } else if (Method.POST.equals(method)) {
            return post(getRequestEntity(), variant);
        } else if (Method.DELETE.equals(method)) {
            return delete(variant);
        } else if (Method.HEAD.equals(method)) {
            return (variant instanceof Representation representation)
                    ? representation
                    : head(variant);
        } else if (Method.OPTIONS.equals(method)) {
            return (variant instanceof Representation representation)
                    ? representation
                    : options(variant);
        } else if (variant instanceof VariantInfo variantInfo) {
            return doHandle(variantInfo.getAnnotationInfo(), variant);
        } else {
            doError(Status.CLIENT_ERROR_METHOD_NOT_ALLOWED);
        }
        return null;
    }

    /**
     * Effectively handles a call with content negotiation of the response entity. The default
     * behavior is to dispatch the call to call a matching annotated method or one of the {@link
     * #get(Variant)}, {@link #post(Representation, Variant)}, {@link #put(Representation,
     * Variant)}, {@link #delete(Variant)}, {@link #head(Variant)} or {@link #options(Variant)}
     * methods.<br>
     * <br>
     * If no acceptable variant is found, the {@link
     * org.restlet.data.Status#CLIENT_ERROR_NOT_ACCEPTABLE} status is set.
     *
     * @return The response entity.
     * @throws ResourceException
     */
    protected Representation doNegotiatedHandle() throws ResourceException {
        Representation result = null;

        if ((getVariants() != null) && (!getVariants().isEmpty())) {
            Variant preferredVariant = getPreferredVariant(getVariants());

            if (preferredVariant == null) {
                // No variant was found matching the client preferences
                doError(Status.CLIENT_ERROR_NOT_ACCEPTABLE);
                result = describeVariants();
            } else {
                // Update the variant dimensions used for content
                // negotiation
                updateDimensions();
                result = doHandle(preferredVariant);
            }
        } else {
            // No variant declared for this method.
            result = doHandle();
        }

        return result;
    }

    /**
     * Returns a full representation. This method is only invoked if content negotiation has been
     * disabled as indicated by the {@link #isNegotiated()} , otherwise the {@link #get(Variant)}
     * method is invoked.<br>
     * <br>
     * The default behavior is to set the response status to {@link
     * org.restlet.data.Status#CLIENT_ERROR_METHOD_NOT_ALLOWED}.
     *
     * @return The resource's representation.
     * @throws ResourceException
     * @see <a href= "http://www.w3.org/Protocols/rfc2616/rfc2616-sec9.html#sec9.3">HTTP GET
     *     method</a>
     */
    protected Representation get() throws ResourceException {
        Representation result = null;
        MethodAnnotationInfo annotationInfo = getAnnotation(Method.GET);

        if (annotationInfo != null) {
            result = doHandle(annotationInfo, null);
        } else {
            doError(Status.CLIENT_ERROR_METHOD_NOT_ALLOWED);
        }

        return result;
    }

    /**
     * Returns a full representation for a given variant. A variant parameter is passed to indicate
     * which representation should be returned, if any.<br>
     * <br>
     * This method is only invoked if content negotiation has been enabled as indicated by the
     * {@link #isNegotiated()}, otherwise the {@link #get()} method is invoked.<br>
     * <br>
     * The default behavior is to set the response status to {@link
     * org.restlet.data.Status#CLIENT_ERROR_METHOD_NOT_ALLOWED}.<br>
     *
     * @param variant The variant whose full representation must be returned.
     * @return The resource's representation.
     * @throws ResourceException
     * @see #get(Variant)
     */
    protected Representation get(Variant variant) throws ResourceException {
        Representation result = null;

        if (variant instanceof VariantInfo variantInfo) {
            result = doHandle(variantInfo.getAnnotationInfo(), variant);
        } else {
            doError(Status.CLIENT_ERROR_METHOD_NOT_ALLOWED);
        }

        return result;
    }

    /**
     * Returns the first annotation descriptor matching the given method.
     *
     * @param method The method to match.
     * @return The annotation descriptor.
     */
    protected MethodAnnotationInfo getAnnotation(Method method) {
        return getAnnotation(method, getQuery(), null);
    }

    /**
     * Returns the first annotation descriptor matching the given method.
     *
     * @param method The method to match.
     * @param query The query parameters.
     * @param entity The request entity or null.
     * @return The annotation descriptor.
     */
    protected MethodAnnotationInfo getAnnotation(Method method, Form query, Representation entity) {
        if (isAnnotated()) {
            return AnnotationUtils.getInstance()
                    .getMethodAnnotation(
                            getAnnotations(),
                            method,
                            query,
                            entity,
                            getMetadataService(),
                            getConverterService());
        }

        return null;
    }

    /**
     * Returns the annotation descriptors.
     *
     * @return The annotation descriptors.
     */
    protected List<AnnotationInfo> getAnnotations() {
        return isAnnotated() ? AnnotationUtils.getInstance().getAnnotations(getClass()) : null;
    }

    /**
     * Returns the attribute value by looking up the given name in the request attributes maps. The
     * toString() method is then invoked on the attribute value. This is typically used for
     * variables that are declared in the URI template used to route the call to this resource.
     *
     * @param name The attribute name.
     * @return The request attribute value.
     */
    public String getAttribute(String name) {
        Object value = getRequestAttributes().get(name);
        return (value == null) ? null : value.toString();
    }

    /**
     * Returns the description.
     *
     * @return The description
     */
    public String getDescription() {
        return this.description;
    }

    /**
     * Returns information about the resource's representation. This metadata is important for
     * conditional method processing. The advantage over the complete {@link Representation} class
     * is that it is much lighter to create. This method is only invoked if content negotiation has
     * been disabled as indicated by the {@link #isNegotiated()}, otherwise the {@link
     * #getInfo(Variant)} method is invoked.<br>
     * <br>
     * The default behavior is to invoke the {@link #get()} method.
     *
     * @return Information about the resource's representation.
     * @throws ResourceException
     */
    protected RepresentationInfo getInfo() throws ResourceException {
        return get();
    }

    /**
     * Returns information about the resource's representation. This metadata is important for
     * conditional method processing. The advantage over the complete {@link Representation} class
     * is that it is much lighter to create. A variant parameter is passed to indicate which
     * representation should be returned, if any.<br>
     * <br>
     * This method is only invoked if content negotiation has been enabled as indicated by the
     * {@link #isNegotiated()}, otherwise the {@link #getInfo(Variant)} method is invoked.<br>
     * <br>
     * The default behavior is to invoke the {@link #get(Variant)} method.
     *
     * @param variant The variant whose representation information must be returned.
     * @return Information about the resource's representation.
     * @throws ResourceException
     */
    protected RepresentationInfo getInfo(Variant variant) throws ResourceException {
        return get(variant);
    }

    /**
     * Returns the display name.
     *
     * @return The display name.
     */
    public String getName() {
        return this.name;
    }

    /**
     * Returns the callback invoked after sending the response.
     *
     * @return The callback invoked after sending the response.
     */
    public Uniform getOnSent() {
        return getResponse().getOnSent();
    }

    /**
     * Returns the preferred variant among a list of available variants. The selection is based on
     * the client preferences using the {@link
     * org.restlet.service.ConnegService#getPreferredVariant(List, Request,
     * org.restlet.service.MetadataService)} method.
     *
     * @param variants The available variants.
     * @return The preferred variant.
     */
    protected Variant getPreferredVariant(List<Variant> variants) {
        Variant result = null;

        // If variants were found, select the best matching one
        if ((variants != null) && (!variants.isEmpty())) {
            result =
                    getConnegService()
                            .getPreferredVariant(variants, getRequest(), getMetadataService());
        }

        return result;
    }

    /**
     * Retrieves an existing role or creates a new one if needed based on its name. Note that a null
     * description will be set if the role has to be created.
     *
     * @param name The role name to find or create.
     * @return The role found or created.
     */
    public Role getRole(String name) {
        return Role.get(getApplication(), name);
    }

    /**
     * Returns a modifiable list of exposed variants for the current request method. You can declare
     * variants manually by updating the result list, by overriding this method. By default, the
     * variants will be provided based on annotated methods.
     *
     * @return The modifiable list of variants.
     * @throws IOException
     */
    public List<Variant> getVariants() {
        return getVariants(getMethod());
    }

    /**
     * Returns a modifiable list of exposed variants for the given method. You can declare variants
     * manually by updating the result list, by overriding this method. By default, the variants
     * will be provided based on annotated methods.
     *
     * @param method The method.
     * @return The modifiable list of variants.
     */
    protected List<Variant> getVariants(final Method method) {

        if (this.variants == null && isAnnotated() && hasAnnotations()) {
            this.variants =
                    getVariantsFromAnnotations((Method.HEAD.equals(method)) ? Method.GET : method);
        } else if (this.variants == null) {
            this.variants = new ArrayList<>();
        }

        return this.variants;
    }

    /**
     * Returns the list of possible variants for the given method. The variants are extracted from
     * the method annotations.
     */
    private List<Variant> getVariantsFromAnnotations(Method method) {
        final List<Variant> result = new ArrayList<>();

        for (AnnotationInfo annotationInfo : getAnnotations()) {
            if (annotationInfo instanceof final MethodAnnotationInfo methodAnnotationInfo) {
                final boolean methodAnnotationIsCompatible =
                        methodAnnotationInfo.isCompatible(
                                method,
                                getQuery(),
                                getRequestEntity(),
                                getMetadataService(),
                                getConverterService());

                if (methodAnnotationIsCompatible) {
                    final List<Variant> responseVariants =
                            methodAnnotationInfo.getResponseVariants(
                                    getMetadataService(), getConverterService());

                    if (responseVariants == null) {
                        continue;
                    }

                    float score = getAffinityScoreWithInputEntity(methodAnnotationInfo);

                    for (Variant variant : responseVariants) {
                        final VariantInfo variantInfo =
                                new VariantInfo(variant, methodAnnotationInfo);
                        variantInfo.setInputScore(score);
                        result.add(variantInfo);
                    }
                }
            }
        }

        return result;
    }

    /** Compute an affinity score between this annotation and the input entity. */
    private float getAffinityScoreWithInputEntity(final MethodAnnotationInfo methodAnnotationInfo) {
        float score = 0.5f;
        if ((getRequest().getEntity() != null) && getRequest().getEntity().isAvailable()) {
            final MediaType requestEntityMediaType = getRequest().getEntity().getMediaType();
            final List<MediaType> amts =
                    getMetadataService().getAllMediaTypes(methodAnnotationInfo.getInput());

            if (amts == null) {
                return score;
            }
            for (MediaType amt : amts) {
                if (amt.equals(requestEntityMediaType)) {
                    return 1.0f; // maximal score, return fast
                } else if (amt.includes(requestEntityMediaType)) {
                    score = 0.8f;
                } else if (amt.isCompatible(requestEntityMediaType)) {
                    score = Math.max(0.6f, score);
                }
            }
        } else if (methodAnnotationInfo.getInput() == null
                || methodAnnotationInfo.getInput().isEmpty()) {
            // the annotation does not declare input media type
            return 1.0f;
        } else if (methodAnnotationInfo.getJavaInputTypes() == null
                || methodAnnotationInfo.getJavaInputTypes().length == 0) {
            // the annotated method does not require an entity
            return 0.9f;
        }
        return score;
    }

    /**
     * Handles any call to this resource. The default implementation checks the {@link
     * #isConditional()} and {@link #isNegotiated()} method to determine which one of the {@link
     * #doConditionalHandle()}, {@link #doNegotiatedHandle()} and {@link #doHandle()} methods should
     * be invoked. It also catches any {@link ResourceException} thrown and updates the response
     * status using the {@link #setStatus(Status, Throwable, String)} method.<br>
     * <br>
     * After handling, if the status is set to {@link
     * org.restlet.data.Status#CLIENT_ERROR_METHOD_NOT_ALLOWED}, then {@link
     * #updateAllowedMethods()} is invoked to give the resource a chance to inform the client about
     * the allowed methods.
     *
     * @return The response entity, but this method is still responsible for setting the response
     *     entity.
     */
    @Override
    public Representation handle() {
        // If the resource is not available after initialization and if this a
        // retrieval method, then return a "not found" response.
        if (!isExisting() && getMethod().isSafe()) {
            doError(Status.CLIENT_ERROR_NOT_FOUND);
            return null;
        }

        Representation result = null;
        try {
            if (isConditional()) {
                result = doConditionalHandle();
            } else if (isNegotiated()) {
                result = doNegotiatedHandle();
            } else {
                result = doHandle();
            }

            if (result != null) {
                // If the user manually set the entity, keep it
                getResponse().setEntity(result);
            }

        } catch (Exception e) {
            doCatch(e);
        } finally {
            if (Status.CLIENT_ERROR_METHOD_NOT_ALLOWED.equals(getStatus())) {
                updateAllowedMethods();
            } else if (Status.SUCCESS_OK.equals(getStatus())
                    && (getResponseEntity() == null || !getResponseEntity().isAvailable())) {
                getLogger()
                        .fine(
                                "A response with a 200 (Ok) status should have an entity. "
                                        + "Changing the status to 204 (No content).");
                setStatus(Status.SUCCESS_NO_CONTENT);
            }
        }

        return result;
    }

    /**
     * Indicates if annotations were defined on this resource.
     *
     * @return True if annotations were defined on this resource.
     */
    protected boolean hasAnnotations() {
        return (getAnnotations() != null) && (!getAnnotations().isEmpty());
    }

    /**
     * Returns a representation whose metadata will be returned to the client. This method is only
     * invoked if content negotiation has been disabled as indicated by the {@link #isNegotiated()},
     * otherwise the {@link #head(Variant)} method is invoked.<br>
     * <br>
     * The default behavior is to set the response status to {@link
     * org.restlet.data.Status#CLIENT_ERROR_METHOD_NOT_ALLOWED}.
     *
     * @return The resource's representation.
     * @throws ResourceException
     * @see <a href= "http://www.w3.org/Protocols/rfc2616/rfc2616-sec9.html#sec9.3">HTTP GET
     *     method</a>
     */
    protected Representation head() throws ResourceException {
        return get();
    }

    /**
     * Returns a representation whose metadata will be returned to the client. A variant parameter
     * is passed to indicate which representation should be returned, if any.<br>
     * <br>
     * This method is only invoked if content negotiation has been enabled as indicated by the
     * {@link #isNegotiated()}, otherwise the {@link #head()} method is invoked.<br>
     * <br>
     * The default implementation directly returns the variant if it is already an instance of
     * {@link Representation}. In other cases, you need to override this method to provide your own
     * implementation. *
     *
     * @param variant The variant whose full representation must be returned.
     * @return The resource's representation.
     * @throws ResourceException
     * @see #get(Variant)
     */
    protected Representation head(Variant variant) throws ResourceException {
        return get(variant);
    }

    /**
     * Indicates if annotations are supported. The default value is true.
     *
     * @return True if annotations are supported.
     */
    public boolean isAnnotated() {
        return annotated;
    }

    /**
     * Indicates if the response should be automatically committed. When processing a request on the
     * server-side, setting this property to 'false' lets you ask the server connector to wait
     * before sending the response back to the client when the initial calling thread returns. This
     * will let you do further updates to the response and manually calling {@link #commit()} later
     * on, using another thread.
     *
     * @return True if the response should be automatically committed.
     */
    public boolean isAutoCommitting() {
        return getResponse().isAutoCommitting();
    }

    /**
     * Indicates if the response has already been committed.
     *
     * @return True if the response has already been committed.
     */
    public boolean isCommitted() {
        return getResponse().isCommitted();
    }

    /**
     * Indicates if conditional handling is enabled. The default value is true.
     *
     * @return True if conditional handling is enabled.
     */
    public boolean isConditional() {
        return conditional;
    }

    /**
     * Indicates if the identified resource exists. The default value is true.
     *
     * @return True if the identified resource exists.
     */
    public boolean isExisting() {
        return existing;
    }

    /**
     * Indicates if the preconditions of the request are ignored when the status set while
     * retrieving the validators of the current representation, by {@link #get()} or {@link
     * #getInfo()}, is neither a success (2xx) nor 412 (Precondition Failed). Errors and
     * redirections set by the resource then take precedence over a 304 or a 412 (RFC 9110 section
     * 13.2.1). The default value is false.
     *
     * @return True if the preconditions are ignored after a non-success status.
     * @see #doConditionalHandle()
     */
    public boolean isIgnoringPreconditionsOnNonSuccess() {
        return ignoringPreconditionsOnNonSuccess;
    }

    /**
     * Indicates if the authenticated client user associated with the current request is in the
     * given role name.
     *
     * @param roleName The role name to test.
     * @return True if the authenticated subject is in the given role.
     */
    public boolean isInRole(String roleName) {
        return getClientInfo().getRoles().contains(getRole(roleName));
    }

    /**
     * Indicates if content negotiation of response entities is enabled. The default value is true.
     *
     * @return True if content negotiation of response entities is enabled.
     */
    public boolean isNegotiated() {
        return this.negotiated;
    }

    /**
     * Indicates the communication options available for this resource. This method is only invoked
     * if content negotiation has been disabled as indicated by the {@link #isNegotiated()},
     * otherwise the {@link #options(Variant)} method is invoked.<br>
     * <br>
     * The default behavior is to set the response status to {@link
     * org.restlet.data.Status#CLIENT_ERROR_METHOD_NOT_ALLOWED}.
     *
     * @return The optional response entity.
     */
    protected Representation options() throws ResourceException {
        Representation result = null;
        MethodAnnotationInfo annotationInfo = getAnnotation(Method.OPTIONS);

        // Updates the list of allowed methods
        updateAllowedMethods();

        if (annotationInfo != null) {
            result = doHandle(annotationInfo, null);
        } else {
            doError(Status.CLIENT_ERROR_METHOD_NOT_ALLOWED);
        }

        return result;
    }

    /**
     * Indicates the communication options available for this resource. A variant parameter is
     * passed to indicate which representation should be returned, if any.<br>
     * <br>
     * This method is only invoked if content negotiation has been enabled as indicated by the
     * {@link #isNegotiated()}, otherwise the {@link #options()} method is invoked.<br>
     * <br>
     * The default behavior is to set the response status to {@link
     * org.restlet.data.Status#CLIENT_ERROR_METHOD_NOT_ALLOWED}.<br>
     *
     * @param variant The variant of the response entity.
     * @return The optional response entity.
     * @see #get(Variant)
     */
    protected Representation options(Variant variant) throws ResourceException {
        Representation result = null;

        // Updates the list of allowed methods
        updateAllowedMethods();

        if (variant instanceof VariantInfo variantInfo) {
            result = doHandle(variantInfo.getAnnotationInfo(), variant);
        } else {
            doError(Status.CLIENT_ERROR_METHOD_NOT_ALLOWED);
        }

        return result;
    }

    /**
     * Apply a patch entity to the current representation of the resource retrieved by calling
     * {@link #get()}. By default, the {@link ConverterService#applyPatch(Representation,
     * Representation)} method is used and then the {@link #put(Representation)} method called.
     *
     * @param entity The patch entity to apply.
     * @return The optional result entity.
     * @throws ResourceException
     * @see <a href="https://tools.ietf.org/html/rfc5789">HTTP PATCH method</a>
     */
    protected Representation patch(Representation entity) throws ResourceException {
        AnnotationInfo annotationInfo;
        try {
            annotationInfo = getAnnotation(Method.PATCH);
            if (annotationInfo != null) {
                return doHandle(Method.PATCH, getQuery(), entity);
            } else {
                // Default implementation
                return put(getConverterService().applyPatch(get(), entity));
                // doError(Status.CLIENT_ERROR_METHOD_NOT_ALLOWED);
            }
        } catch (IOException e) {
            throw new ResourceException(e);
        }
    }

    /**
     * Apply a patch entity to the current representation of the resource retrieved by calling
     * {@link #get()}. By default, the {@link ConverterService#applyPatch(Representation,
     * Representation)} method is used and then the {@link #put(Representation, Variant)} method
     * called.
     *
     * @param entity The patch entity to apply.
     * @param variant The variant of the response entity.
     * @return The optional result entity.
     * @throws ResourceException
     * @see <a href="https://tools.ietf.org/html/rfc5789">HTTP PATCH method</a>
     */
    protected Representation patch(Representation entity, Variant variant)
            throws ResourceException {
        Representation result = null;

        try {
            if (variant instanceof VariantInfo variantInfo) {
                result = doHandle(variantInfo.getAnnotationInfo(), variant);
            } else {
                // Default implementation
                result = put(getConverterService().applyPatch(get(), entity), variant);
                // doError(Status.CLIENT_ERROR_METHOD_NOT_ALLOWED);
            }
        } catch (IOException e) {
            throw new ResourceException(e);
        }
        return result;
    }

    /**
     * Posts a representation to the resource at the target URI reference. This method is only
     * invoked if content negotiation has been disabled as indicated by the {@link #isNegotiated()},
     * otherwise the {@link #post(Representation, Variant)} method is invoked.<br>
     * <br>
     * The default behavior is to set the response status to {@link
     * org.restlet.data.Status#CLIENT_ERROR_METHOD_NOT_ALLOWED}.
     *
     * @param entity The posted entity.
     * @return The optional response entity.
     * @throws ResourceException
     * @see #get(Variant)
     * @see <a href= "http://www.w3.org/Protocols/rfc2616/rfc2616-sec9.html#sec9.5">HTTP POST
     *     method</a>
     */
    protected Representation post(Representation entity) throws ResourceException {
        return doHandle(Method.POST, getQuery(), entity);
    }

    /**
     * Posts a representation to the resource at the target URI reference. A variant parameter is
     * passed to indicate which representation should be returned, if any.<br>
     * <br>
     * This method is only invoked if content negotiation has been enabled as indicated by the
     * {@link #isNegotiated()}, otherwise the {@link #post(Representation)} method is invoked.<br>
     * <br>
     * The default behavior is to set the response status to {@link
     * org.restlet.data.Status#CLIENT_ERROR_METHOD_NOT_ALLOWED}.<br>
     *
     * @param entity The posted entity.
     * @param variant The variant of the response entity.
     * @return The optional result entity.
     * @throws ResourceException
     * @see <a href="http://www.w3.org/Protocols/rfc2616/rfc2616-sec9.html#sec9.5" >HTTP POST
     *     method</a>
     */
    protected Representation post(Representation entity, Variant variant) throws ResourceException {
        Representation result = null;

        if (variant instanceof VariantInfo variantInfo) {
            result = doHandle(variantInfo.getAnnotationInfo(), variant);
        } else {
            doError(Status.CLIENT_ERROR_METHOD_NOT_ALLOWED);
        }

        return result;
    }

    /**
     * Creates or updates a resource with the given representation as a new state to be stored. This
     * method is only invoked if content negotiation has been disabled as indicated by the {@link
     * #isNegotiated()}, otherwise the {@link #put(Representation, Variant)} method is invoked.<br>
     * <br>
     * The default behavior is to set the response status to {@link
     * org.restlet.data.Status#CLIENT_ERROR_METHOD_NOT_ALLOWED}.
     *
     * @param entity The representation to store.
     * @return The optional result entity.
     * @throws ResourceException
     * @see <a href= "http://www.w3.org/Protocols/rfc2616/rfc2616-sec9.html#sec9.6">HTTP PUT
     *     method</a>
     */
    protected Representation put(Representation entity) throws ResourceException {
        return doHandle(Method.PUT, getQuery(), entity);
    }

    /**
     * Creates or updates a resource with the given representation as a new state to be stored. A
     * variant parameter is passed to indicate which representation should be returned, if any.<br>
     * <br>
     * This method is only invoked if content negotiation has been enabled as indicated by the
     * {@link #isNegotiated()}, otherwise the {@link #put(Representation)} method is invoked.<br>
     * <br>
     * The default behavior is to set the response status to {@link
     * org.restlet.data.Status#CLIENT_ERROR_METHOD_NOT_ALLOWED}.<br>
     *
     * @param representation The representation to store.
     * @param variant The variant of the response entity.
     * @return The optional result entity.
     * @throws ResourceException
     * @see #get(Variant)
     * @see <a href="http://www.w3.org/Protocols/rfc2616/rfc2616-sec9.html#sec9.6" >HTTP PUT
     *     method</a>
     */
    protected Representation put(Representation representation, Variant variant)
            throws ResourceException {
        Representation result = null;

        if (variant instanceof VariantInfo variantInfo) {
            result = doHandle(variantInfo.getAnnotationInfo(), variant);
        } else {
            doError(Status.CLIENT_ERROR_METHOD_NOT_ALLOWED);
        }

        return result;
    }

    /**
     * Permanently redirects the client to a target URI (301). A user agent may change the method of
     * the new request: see {@link #redirectPermanentStrict(Reference)}.
     *
     * @param targetRef The target URI reference.
     */
    public void redirectPermanent(Reference targetRef) {
        if (getResponse() != null) {
            getResponse().redirectPermanent(targetRef);
        }
    }

    /**
     * Permanently redirects the client to a target URI (301). A user agent may change the method of
     * the new request: see {@link #redirectPermanentStrict(String)}.<br>
     * <br>
     * If you pass a relative target URI, it will be resolved with the current base reference of the
     * request's resource reference (see {@link Request#getResourceRef()} and {@link
     * Reference#getBaseRef()}.
     *
     * @param targetUri The target URI.
     */
    public void redirectPermanent(String targetUri) {
        if (getResponse() != null) {
            getResponse().redirectPermanent(targetUri);
        }
    }

    /**
     * Permanently redirects the client to a target URI (308). The client must repeat the request to
     * the new URI with the same method and content.
     *
     * @param targetRef The target URI reference.
     */
    public void redirectPermanentStrict(Reference targetRef) {
        if (getResponse() != null) {
            getResponse().redirectPermanentStrict(targetRef);
        }
    }

    /**
     * Permanently redirects the client to a target URI (308). The client must repeat the request to
     * the new URI with the same method and content.<br>
     * <br>
     * If you pass a relative target URI, it will be resolved with the current base reference of the
     * request's resource reference (see {@link Request#getResourceRef()} and {@link
     * Reference#getBaseRef()}.
     *
     * @param targetUri The target URI.
     */
    public void redirectPermanentStrict(String targetUri) {
        if (getResponse() != null) {
            getResponse().redirectPermanentStrict(targetUri);
        }
    }

    /**
     * Redirects the client to a different URI that SHOULD be retrieved using a GET method on that
     * resource. This method exists primarily to allow the output of a POST-activated script to
     * redirect the user agent to a selected resource. The new URI is not a substitute reference for
     * the originally requested resource.
     *
     * @param targetRef The target reference.
     */
    public void redirectSeeOther(Reference targetRef) {
        if (getResponse() != null) {
            getResponse().redirectSeeOther(targetRef);
        }
    }

    /**
     * Redirects the client to a different URI that SHOULD be retrieved using a GET method on that
     * resource. This method exists primarily to allow the output of a POST-activated script to
     * redirect the user agent to a selected resource. The new URI is not a substitute reference for
     * the originally requested resource.<br>
     * <br>
     * If you pass a relative target URI, it will be resolved with the current base reference of the
     * request's resource reference (see {@link Request#getResourceRef()} and {@link
     * Reference#getBaseRef()}.
     *
     * @param targetUri The target URI.
     */
    public void redirectSeeOther(String targetUri) {
        if (getResponse() != null) {
            getResponse().redirectSeeOther(targetUri);
        }
    }

    /**
     * Temporarily redirects the client to a target URI. The client is expected to reuse the same
     * method for the new request.
     *
     * @param targetRef The target reference.
     */
    public void redirectTemporary(Reference targetRef) {
        if (getResponse() != null) {
            getResponse().redirectTemporary(targetRef);
        }
    }

    /**
     * Temporarily redirects the client to a target URI. The client is expected to reuse the same
     * method for the new request.<br>
     * <br>
     * If you pass a relative target URI, it will be resolved with the current base reference of the
     * request's resource reference (see {@link Request#getResourceRef()} and {@link
     * Reference#getBaseRef()}.
     *
     * @param targetUri The target URI.
     */
    public void redirectTemporary(String targetUri) {
        if (getResponse() != null) {
            getResponse().redirectTemporary(targetUri);
        }
    }

    /**
     * Sets the set of methods allowed on the requested resource. The set instance set must be
     * thread-safe (use {@link CopyOnWriteArraySet} for example.
     *
     * @param allowedMethods The set of methods allowed on the requested resource.
     * @see Response#setAllowedMethods(Set)
     */
    public void setAllowedMethods(Set<Method> allowedMethods) {
        if (getResponse() != null) {
            getResponse().setAllowedMethods(allowedMethods);
        }
    }

    /**
     * Indicates if annotations are supported. The default value is true.
     *
     * @param annotated Indicates if annotations are supported.
     */
    public void setAnnotated(boolean annotated) {
        this.annotated = annotated;
    }

    /**
     * Sets the response attribute value.
     *
     * @param name The attribute name.
     * @param value The attribute to set.
     */
    public void setAttribute(String name, Object value) {
        getResponseAttributes().put(name, value);
    }

    /**
     * Indicates if the response should be automatically committed.
     *
     * @param autoCommitting True if the response should be automatically committed
     */
    public void setAutoCommitting(boolean autoCommitting) {
        getResponse().setAutoCommitting(autoCommitting);
    }

    /**
     * Sets the list of authentication requests sent by an origin server to a client. The list
     * instance set must be thread-safe (use {@link CopyOnWriteArrayList} for example.
     *
     * @param requests The list of authentication requests sent by an origin server to a client.
     * @see Response#setChallengeRequests(List)
     */
    public void setChallengeRequests(List<ChallengeRequest> requests) {
        if (getResponse() != null) {
            getResponse().setChallengeRequests(requests);
        }
    }

    /**
     * Indicates if the response has already been committed.
     *
     * @param committed True if the response has already been committed.
     */
    public void setCommitted(boolean committed) {
        getResponse().setCommitted(committed);
    }

    /**
     * Indicates if conditional handling is enabled. The default value is true.
     *
     * @param conditional True if conditional handling is enabled.
     */
    public void setConditional(boolean conditional) {
        this.conditional = conditional;
    }

    /**
     * Sets the cookie settings provided by the server.
     *
     * @param cookieSettings The cookie settings provided by the server.
     * @see Response#setCookieSettings(Series)
     */
    public void setCookieSettings(Series<CookieSetting> cookieSettings) {
        if (getResponse() != null) {
            getResponse().setCookieSettings(cookieSettings);
        }
    }

    /**
     * Sets the description.
     *
     * @param description The description.
     */
    public void setDescription(String description) {
        this.description = description;
    }

    /**
     * Sets the set of dimensions on which the response entity may vary. The set instance set must
     * be thread-safe (use {@link CopyOnWriteArraySet} for example.
     *
     * @param dimensions The set of dimensions on which the response entity may vary.
     * @see Response#setDimensions(Set)
     */
    public void setDimensions(Set<Dimension> dimensions) {
        if (getResponse() != null) {
            getResponse().setDimensions(dimensions);
        }
    }

    /**
     * Indicates if the identified resource exists. The default value is true.
     *
     * @param exists Indicates if the identified resource exists.
     */
    public void setExisting(boolean exists) {
        this.existing = exists;
    }

    /**
     * Indicates if the preconditions of the request are ignored when the status set while
     * retrieving the validators of the current representation is neither a success (2xx) nor 412
     * (Precondition Failed). The default value is false.
     *
     * @param ignoring True if the preconditions are ignored after a non-success status.
     * @see #isIgnoringPreconditionsOnNonSuccess()
     */
    public void setIgnoringPreconditionsOnNonSuccess(boolean ignoring) {
        this.ignoringPreconditionsOnNonSuccess = ignoring;
    }

    /**
     * Sets the reference that the client should follow for redirections or resource creations.
     *
     * @param locationRef The reference to set.
     * @see Response#setLocationRef(Reference)
     */
    public void setLocationRef(Reference locationRef) {
        if (getResponse() != null) {
            getResponse().setLocationRef(locationRef);
        }
    }

    /**
     * Sets the reference that the client should follow for redirections or resource creations. If
     * you pass a relative location URI, it will be resolved with the current base reference of the
     * request's resource reference (see {@link Request#getResourceRef()} and {@link
     * Reference#getBaseRef()}).
     *
     * @param locationUri The URI to set.
     * @see Response#setLocationRef(String)
     */
    public void setLocationRef(String locationUri) {
        if (getResponse() != null) {
            getResponse().setLocationRef(locationUri);
        }
    }

    /**
     * Sets the display name.
     *
     * @param name The display name.
     */
    public void setName(String name) {
        this.name = name;
    }

    /**
     * Indicates if content negotiation of response entities is enabled. The default value is true.
     *
     * @param negotiateContent True if content negotiation of response entities is enabled.
     */
    public void setNegotiated(boolean negotiateContent) {
        this.negotiated = negotiateContent;
    }

    /**
     * Sets the callback invoked after sending the response.
     *
     * @param onSentCallback The callback invoked after sending the response.
     */
    public void setOnSent(Uniform onSentCallback) {
        getResponse().setOnSent(onSentCallback);
    }

    /**
     * Sets the list of proxy authentication requests sent by an origin server to a client. The list
     * instance set must be thread-safe (use {@link CopyOnWriteArrayList} for example.
     *
     * @param requests The list of proxy authentication requests sent by an origin server to a
     *     client.
     * @see Response#setProxyChallengeRequests(List)
     */
    public void setProxyChallengeRequests(List<ChallengeRequest> requests) {
        if (getResponse() != null) {
            getResponse().setProxyChallengeRequests(requests);
        }
    }

    /**
     * Sets the server-specific information.
     *
     * @param serverInfo The server-specific information.
     * @see Response#setServerInfo(ServerInfo)
     */
    public void setServerInfo(ServerInfo serverInfo) {
        if (getResponse() != null) {
            getResponse().setServerInfo(serverInfo);
        }
    }

    /**
     * Sets the status.
     *
     * @param status The status to set.
     * @see Response#setStatus(Status)
     */
    public void setStatus(Status status) {
        if (getResponse() != null) {
            getResponse().setStatus(status);
        }
    }

    /**
     * Sets the status.
     *
     * @param status The status to set.
     * @param message The status message.
     * @see Response#setStatus(Status, String)
     */
    public void setStatus(Status status, String message) {
        if (getResponse() != null) {
            getResponse().setStatus(status, message);
        }
    }

    /**
     * Sets the status.
     *
     * @param status The status to set.
     * @param throwable The related error or exception.
     * @see Response#setStatus(Status, Throwable)
     */
    public void setStatus(Status status, Throwable throwable) {
        if (getResponse() != null) {
            getResponse().setStatus(status, throwable);
        }
    }

    /**
     * Sets the status.
     *
     * @param status The status to set.
     * @param throwable The related error or exception.
     * @param message The status message.
     * @see Response#setStatus(Status, Throwable, String)
     */
    public void setStatus(Status status, Throwable throwable, String message) {
        if (getResponse() != null) {
            getResponse().setStatus(status, throwable, message);
        }
    }

    /**
     * Invoked when the list of allowed methods needs to be updated. The {@link
     * #getAllowedMethods()} or the {@link #setAllowedMethods(Set)} methods should be used. The
     * default implementation lists the annotated methods.<br>
     * <br>
     * This is the declaration of the methods that the resource supports: it is written in the
     * "Allow" header of a 405 response, and a request that fails its preconditions with a method
     * that is not declared is answered with a 405 instead (see {@link
     * #getPreconditionStatus(RepresentationInfo)}). An empty declaration means that nothing is
     * declared. A resource that overrides the methods of this class (such as {@link
     * #put(Representation)}) instead of annotating them should override this method to declare
     * them.
     */
    public void updateAllowedMethods() {
        getAllowedMethods().clear();
        List<AnnotationInfo> annotations = getAnnotations();

        if (annotations != null) {
            for (AnnotationInfo annotationInfo : annotations) {
                if (annotationInfo instanceof final MethodAnnotationInfo methodAnnotationInfo) {
                    getAllowedMethods().add(methodAnnotationInfo.getRestletMethod());
                }
            }
        }

        if (getAllowedMethods().contains(Method.GET)) {
            getAllowedMethods().add(Method.HEAD);
        }
    }

    /**
     * Update the dimensions that were used for content negotiation. By default, it adds the {@link
     * Dimension#CHARACTER_SET}, {@link Dimension#ENCODING}, {@link Dimension#LANGUAGE}and {@link
     * Dimension#MEDIA_TYPE} constants.
     */
    protected void updateDimensions() {
        getDimensions().add(Dimension.CHARACTER_SET);
        getDimensions().add(Dimension.ENCODING);
        getDimensions().add(Dimension.LANGUAGE);
        getDimensions().add(Dimension.MEDIA_TYPE);
    }
}
