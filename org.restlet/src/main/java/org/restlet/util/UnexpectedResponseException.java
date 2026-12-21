/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.util;

import java.io.IOException;
import java.util.Objects;
import org.restlet.data.MediaType;
import org.restlet.data.Status;

/**
 * A server answered with something other than the long-lived connection asked for: an error status,
 * such as 401 or 503, or a successful one with the wrong media type. {@link
 * ReconnectPolicy#isRetryable(Throwable)} reads its status to decide whether to try again.
 */
public class UnexpectedResponseException extends IOException {

    private static final long serialVersionUID = 1L;

    /** The status of the response. */
    private final transient Status status;

    /** The media type of the response entity, or null without one. */
    private final transient MediaType mediaType;

    /**
     * Creates an exception.
     *
     * @param message The detail message.
     * @param status The status of the response.
     * @param mediaType The media type of the response entity, or null without one.
     */
    public UnexpectedResponseException(String message, Status status, MediaType mediaType) {
        this(message, status, mediaType, null);
    }

    /**
     * Creates an exception with a cause.
     *
     * @param message The detail message.
     * @param status The status of the response.
     * @param mediaType The media type of the response entity, or null without one.
     * @param cause The cause, or null.
     */
    public UnexpectedResponseException(
            String message, Status status, MediaType mediaType, Throwable cause) {
        super(message, cause);
        this.status = Objects.requireNonNull(status, "status");
        this.mediaType = mediaType;
    }

    /**
     * Returns the status of the response.
     *
     * @return The status.
     */
    public Status getStatus() {
        return status;
    }

    /**
     * Returns the media type of the response entity.
     *
     * @return The media type, or null without an entity.
     */
    public MediaType getMediaType() {
        return mediaType;
    }
}
