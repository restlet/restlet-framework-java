/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.security;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.logging.Level;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.ChallengeRequest;
import org.restlet.data.ChallengeResponse;
import org.restlet.data.ChallengeScheme;
import org.restlet.data.ClientInfo;
import org.restlet.data.Status;
import org.restlet.engine.security.HttpBasicHelper;

/**
 * Authenticator based on a challenge scheme. This is typically used to support the HTTP BASIC and
 * DIGEST challenge schemes.
 *
 * @see ChallengeScheme
 * @see ChallengeRequest
 * @see ChallengeResponse
 * @author Jerome Louvel
 */
public class ChallengeAuthenticator extends Authenticator {

    /**
     * The charset of the HTTP Basic credentials, advertised in the challenge when it is UTF-8 (RFC
     * 7617).
     */
    private volatile Charset credentialsCharset = StandardCharsets.UTF_8;

    /**
     * The charset used when the HTTP Basic credentials are not valid in the credentials charset, or
     * null for none.
     */
    private volatile Charset credentialsFallbackCharset = StandardCharsets.ISO_8859_1;

    /** The authentication realm. */
    private volatile String realm;

    /**
     * Indicates if a new challenge should be sent when invalid credentials are received (true by
     * default to conform to HTTP recommendations).
     */
    private volatile boolean rechallenging;

    /** The expected challenge scheme. */
    private final ChallengeScheme scheme;

    /** The credentials verifier. */
    private volatile Verifier verifier;

    /**
     * Constructor using the context's default verifier.
     *
     * @param context The context.
     * @param optional Indicates if the authentication success is optional.
     * @param challengeScheme The authentication scheme to use.
     * @param realm The authentication realm.
     * @see #ChallengeAuthenticator(Context, boolean, ChallengeScheme, String, Verifier)
     */
    public ChallengeAuthenticator(
            Context context, boolean optional, ChallengeScheme challengeScheme, String realm) {
        this(
                context,
                optional,
                challengeScheme,
                realm,
                (context != null) ? context.getDefaultVerifier() : null);
    }

    /**
     * Constructor.
     *
     * @param context The context.
     * @param optional Indicates if the authentication success is optional.
     * @param challengeScheme The authentication scheme to use.
     * @param realm The authentication realm.
     * @param verifier The credentials' verifier.
     */
    public ChallengeAuthenticator(
            Context context,
            boolean optional,
            ChallengeScheme challengeScheme,
            String realm,
            Verifier verifier) {
        super(context, optional);
        this.realm = realm;
        this.rechallenging = true;
        this.scheme = challengeScheme;
        this.verifier = verifier;
    }

    /**
     * Constructor setting the optional property to false.
     *
     * @param context The context.
     * @param challengeScheme The authentication scheme to use.
     * @param realm The authentication realm.
     * @see #ChallengeAuthenticator(Context, boolean, ChallengeScheme, String, Verifier)
     */
    public ChallengeAuthenticator(Context context, ChallengeScheme challengeScheme, String realm) {
        this(context, false, challengeScheme, realm);
    }

    /**
     * Authenticates the call, relying on the verifier to check the credentials provided (in general
     * an identifier and secret couple). If the credentials are valid, the next Restlet attached is
     * invoked.<br>
     * <br>
     * If the credentials are missing, then {@link #challenge(Response, boolean)} is invoked.<br>
     * <br>
     * If the credentials are invalid and if the "rechallenge" property is true then {@link
     * #challenge(Response, boolean)} is invoked. Otherwise, {@link #forbid(Response)} is invoked.
     * <br>
     * The same applies if the identifier is unknown, if the credentials are unsupported or if the
     * verifier returns an unexpected result.<br>
     * <br>
     * If the credentials are stale, then {@link #challenge(Response, boolean)} is invoked with the
     * "stale" parameter to true.<br>
     * <br>
     * If the authentication is optional, none of these methods is invoked. Otherwise, they replace
     * the status that the verifier may have set on the response.<br>
     * <br>
     * At the end of the process, the {@link ClientInfo#setAuthenticated(boolean)} method is
     * invoked.
     */
    @Override
    protected boolean authenticate(Request request, Response response) {
        boolean result = false;
        boolean loggable = request.isLoggable() && getLogger().isLoggable(Level.FINE);

        if (getVerifier() != null) {
            decodeBasicCredentials(request);

            switch (getVerifier().verify(request, response)) {
                case Verifier.RESULT_VALID:
                    // Valid credentials provided
                    result = true;

                    if (loggable) {
                        ChallengeResponse challengeResponse = request.getChallengeResponse();

                        if (challengeResponse != null) {
                            getLogger()
                                    .fine(
                                            "Authentication succeeded. Valid credentials provided for identifier: "
                                                    + request.getChallengeResponse().getIdentifier()
                                                    + ".");
                        } else {
                            getLogger()
                                    .fine("Authentication succeeded. Valid credentials provided.");
                        }
                    }
                    break;
                case Verifier.RESULT_MISSING:
                    // No credentials provided
                    if (loggable) {
                        getLogger().fine("Authentication failed. No credentials provided.");
                    }

                    if (!isOptional()) {
                        challenge(response, false);
                    }
                    break;
                case Verifier.RESULT_INVALID:
                    // Invalid credentials provided
                    if (loggable) {
                        getLogger().fine("Authentication failed. Invalid credentials provided.");
                    }

                    if (!isOptional()) {
                        if (isRechallenging()) {
                            challenge(response, false);
                        } else {
                            forbid(response);
                        }
                    }
                    break;
                case Verifier.RESULT_STALE:
                    if (loggable) {
                        getLogger().fine("Authentication failed. Stale credentials provided.");
                    }

                    if (!isOptional()) {
                        challenge(response, true);
                    }
                    break;
                case Verifier.RESULT_UNKNOWN:
                    if (loggable) {
                        getLogger().fine("Authentication failed. Identifier is unknown.");
                    }

                    if (!isOptional()) {
                        if (isRechallenging()) {
                            challenge(response, false);
                        } else {
                            forbid(response);
                        }
                    }
                    break;
                default:
                    // Unsupported credentials provided, or unexpected result of the verifier
                    if (loggable) {
                        getLogger()
                                .fine("Authentication failed. Unsupported credentials provided.");
                    }

                    if (!isOptional()) {
                        if (isRechallenging()) {
                            challenge(response, false);
                        } else {
                            forbid(response);
                        }
                    }
            }
        } else {
            getLogger().warning("Authentication failed. No verifier provided.");
            response.setStatus(
                    Status.SERVER_ERROR_INTERNAL, "Authentication failed. No verifier provided.");
        }

        return result;
    }

    /**
     * Challenges the client by adding a challenge request to the response and by setting the status
     * to {@link Status#CLIENT_ERROR_UNAUTHORIZED}.
     *
     * @param response The response to modify.
     * @param stale Indicates if the new challenge is due to a stale response.
     */
    public void challenge(Response response, boolean stale) {
        boolean loggable = response.getRequest().isLoggable() && getLogger().isLoggable(Level.FINE);

        if (loggable) {
            getLogger().log(Level.FINE, "An authentication challenge was requested.");
        }

        response.setStatus(Status.CLIENT_ERROR_UNAUTHORIZED);
        response.getChallengeRequests().add(createChallengeRequest(stale));
    }

    /**
     * Creates a new challenge request.
     *
     * @param stale Indicates if the new challenge is due to a stale response.
     * @return A new challenge request.
     */
    protected ChallengeRequest createChallengeRequest(boolean stale) {
        ChallengeRequest result = new ChallengeRequest(getScheme(), getRealm());

        if (ChallengeScheme.HTTP_BASIC.equals(getScheme())
                && StandardCharsets.UTF_8.equals(getCredentialsCharset())) {
            // RFC 7617 section 2.1: the only charset that can be advertised is UTF-8
            result.getParameters().add("charset", "UTF-8");
        }

        return result;
    }

    /**
     * Rejects the call due to a failed authentication or authorization. This can be overridden to
     * change the default behavior, for example, to display an error page. By default, if
     * authentication is required, the challenge method is invoked, otherwise the call status is set
     * to CLIENT_ERROR_FORBIDDEN.
     *
     * @param response The reject response.
     */
    public void forbid(Response response) {
        boolean loggable = response.getRequest().isLoggable() && getLogger().isLoggable(Level.FINE);

        if (loggable) {
            getLogger()
                    .log(
                            Level.FINE,
                            "Authentication or authorization failed for this URI: {0}",
                            response.getRequest().getResourceRef());
        }

        response.setStatus(Status.CLIENT_ERROR_FORBIDDEN);
    }

    /**
     * Decodes again the HTTP Basic credentials with the charsets of this authenticator, when they
     * differ from the default decoding (UTF-8, then ISO-8859-1).
     *
     * @param request The request holding the challenge response.
     */
    private void decodeBasicCredentials(Request request) {
        ChallengeResponse cr = request.getChallengeResponse();

        if (cr != null
                && ChallengeScheme.HTTP_BASIC.equals(cr.getScheme())
                && cr.getRawValue() != null
                && (!StandardCharsets.UTF_8.equals(credentialsCharset)
                        || !StandardCharsets.ISO_8859_1.equals(credentialsFallbackCharset))) {
            try {
                HttpBasicHelper.parseCredentials(
                        cr, credentialsCharset, credentialsFallbackCharset);
            } catch (IllegalArgumentException e) {
                getLogger().log(Level.INFO, "Unable to decode the HTTP Basic credential", e);
                cr.setIdentifier(null);
                cr.setSecret((char[]) null);
            }
        }
    }

    /**
     * Returns the charset of the HTTP Basic credentials. Defaults to UTF-8.
     *
     * @return The credentials charset.
     * @see #setCredentialsCharset(Charset)
     */
    public Charset getCredentialsCharset() {
        return credentialsCharset;
    }

    /**
     * Returns the charset used when the HTTP Basic credentials are not valid in the credentials
     * charset. Defaults to ISO-8859-1.
     *
     * @return The fallback charset, or null if there is none.
     */
    public Charset getCredentialsFallbackCharset() {
        return credentialsFallbackCharset;
    }

    /**
     * Returns the authentication realm.
     *
     * @return The authentication realm.
     */
    public String getRealm() {
        return this.realm;
    }

    /**
     * Returns the authentication challenge scheme.
     *
     * @return The authentication challenge scheme.
     */
    public ChallengeScheme getScheme() {
        return scheme;
    }

    /**
     * Returns the credentials verifier.
     *
     * @return The credentials verifier.
     */
    public Verifier getVerifier() {
        return verifier;
    }

    /**
     * Indicates if a new challenge should be sent when invalid credentials are received (true by
     * default to conform to HTTP recommendations). If set to false, upon reception of invalid
     * credentials, the method {@link #forbid(Response)} will be called.
     *
     * @return True if invalid credentials result in a new challenge.
     */
    public boolean isRechallenging() {
        return this.rechallenging;
    }

    /**
     * Sets the charset of the HTTP Basic credentials (RFC 7617 section 2.1). The credentials are
     * read with it, and the challenge advertises {@code charset="UTF-8"} when it is UTF-8, the only
     * value allowed by the RFC. Defaults to UTF-8.
     *
     * @param credentialsCharset The credentials charset.
     */
    public void setCredentialsCharset(Charset credentialsCharset) {
        this.credentialsCharset = Objects.requireNonNull(credentialsCharset);
    }

    /**
     * Sets the charset used when the HTTP Basic credentials are not valid in the credentials
     * charset, as clients that predate RFC 7617 send ISO-8859-1. Defaults to ISO-8859-1. Use null
     * to reject such credentials.
     *
     * @param credentialsFallbackCharset The fallback charset, or null for none.
     */
    public void setCredentialsFallbackCharset(Charset credentialsFallbackCharset) {
        this.credentialsFallbackCharset = credentialsFallbackCharset;
    }

    /**
     * Sets the authentication realm.
     *
     * @param realm The authentication realm.
     */
    public void setRealm(String realm) {
        this.realm = realm;
    }

    /**
     * Indicates if a new challenge should be sent when invalid credentials are received.
     *
     * @param rechallenging True if invalid credentials result in a new challenge.
     * @see #isRechallenging()
     */
    public void setRechallenging(boolean rechallenging) {
        this.rechallenging = rechallenging;
    }

    /**
     * Sets the credentials' verifier.
     *
     * @param verifier The credentials' verifier.
     */
    public void setVerifier(Verifier verifier) {
        this.verifier = verifier;
    }
}
