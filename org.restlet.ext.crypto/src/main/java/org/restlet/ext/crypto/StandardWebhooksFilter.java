/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.crypto;

import java.io.IOException;
import java.util.Objects;
import java.util.logging.Level;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.Status;
import org.restlet.routing.Filter;

/**
 * Filter verifying the incoming webhooks per Standard Webhooks before they reach the next Restlet.
 * The request entity is buffered to be verified, so the next Restlet can still read it. A request
 * failing verification is answered with a 401 (Unauthorized) status, one whose entity is larger
 * than {@link #getMaxEntitySize()} with a 413 (Content Too Large) status, and one whose entity
 * can't be read with a 400 (Bad Request) status. The reason of a refusal is logged at the FINE
 * level, not returned to the sender.
 *
 * <p>A request carrying a {@value StandardWebhooks#HEADER_CHALLENGE} header is an endpoint
 * verification request, not a webhook: unless {@link #setAnswerChallenges(boolean)
 * answerChallenges} is false, the filter answers it itself, with the {@value
 * StandardWebhooks#HEADER_CHALLENGE_RESPONSE} header and a 204 (No Content) status, and doesn't
 * hand it to the next Restlet (see {@link StandardWebhooks#answerChallenge(Request, Response)}).
 *
 * @see StandardWebhooks
 */
public class StandardWebhooksFilter extends Filter {

    /** The default max size of a verified entity: 1 MiB. */
    public static final long DEFAULT_MAX_ENTITY_SIZE = 1024L * 1024L;

    /** The verifier. */
    private final StandardWebhooks verifier;

    /** The max size of a verified entity, or -1 for no limit. */
    private volatile long maxEntitySize = DEFAULT_MAX_ENTITY_SIZE;

    /** Whether endpoint verification challenges are answered. */
    private volatile boolean answerChallenges = true;

    /**
     * Constructor.
     *
     * @param context The context.
     * @param verifier The verifier, holding the secrets.
     */
    public StandardWebhooksFilter(Context context, StandardWebhooks verifier) {
        this(context, null, verifier);
    }

    /**
     * Constructor.
     *
     * @param context The context.
     * @param next The next Restlet.
     * @param verifier The verifier, holding the secrets.
     */
    public StandardWebhooksFilter(Context context, Restlet next, StandardWebhooks verifier) {
        super(context, next);
        this.verifier = Objects.requireNonNull(verifier, "verifier");
    }

    @Override
    protected int beforeHandle(Request request, Response response) {
        if (isAnswerChallenges() && verifier.answerChallenge(request, response)) {
            return STOP;
        }

        try {
            verifier.verify(request, getMaxEntitySize());
            return CONTINUE;
        } catch (WebhookVerificationException e) {
            getLogger().log(Level.FINE, "Webhook verification failed", e);
            response.setStatus(Status.CLIENT_ERROR_UNAUTHORIZED);
        } catch (StandardWebhooks.EntityTooLargeException e) {
            getLogger().log(Level.FINE, "Webhook entity too large to be verified", e);
            response.setStatus(Status.CLIENT_ERROR_REQUEST_ENTITY_TOO_LARGE);
        } catch (IOException e) {
            getLogger().log(Level.FINE, "Unable to read the webhook entity", e);
            response.setStatus(Status.CLIENT_ERROR_BAD_REQUEST);
        }
        return STOP;
    }

    /**
     * Returns the max size in bytes of a verified entity, or -1 for no limit. Defaults to {@link
     * #DEFAULT_MAX_ENTITY_SIZE}.
     *
     * @return The max size of a verified entity.
     */
    public long getMaxEntitySize() {
        return maxEntitySize;
    }

    /**
     * Returns the verifier.
     *
     * @return The verifier.
     */
    public StandardWebhooks getVerifier() {
        return verifier;
    }

    /**
     * Indicates whether endpoint verification challenges are answered by the filter. Defaults to
     * true. When false, a challenge request is verified and handled as any other request.
     *
     * @return True if endpoint verification challenges are answered.
     */
    public boolean isAnswerChallenges() {
        return answerChallenges;
    }

    /**
     * Indicates whether endpoint verification challenges are answered by the filter.
     *
     * @param answerChallenges True if endpoint verification challenges are answered.
     */
    public void setAnswerChallenges(boolean answerChallenges) {
        this.answerChallenges = answerChallenges;
    }

    /**
     * Sets the max size in bytes of a verified entity, or -1 for no limit. The entity is held in
     * memory to be verified.
     *
     * @param maxEntitySize The max size of a verified entity.
     */
    public void setMaxEntitySize(long maxEntitySize) {
        if (maxEntitySize < -1) {
            throw new IllegalArgumentException("The max entity size must be -1 or more");
        }
        this.maxEntitySize = maxEntitySize;
    }
}
