/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.engine.connector;

import java.io.IOException;

/**
 * Signals that the peer reset an HTTP/2 stream with an RST_STREAM frame before the exchange
 * completed. The client connector reports it, instead of a closed connection, as the cause of the
 * communication error of the response, of a failed response body read, and of the request's
 * disconnect signal, so that a protocol layered on HTTP/2, such as gRPC, can map its error code.
 */
public final class StreamResetException extends IOException {

    private static final long serialVersionUID = 1L;

    /** The error code of the RST_STREAM frame. */
    private final long errorCode;

    /**
     * Constructor.
     *
     * @param message The detail message.
     * @param errorCode The error code of the RST_STREAM frame, as defined by RFC 9113 section 7,
     *     such as 0x8 for CANCEL.
     */
    public StreamResetException(String message, long errorCode) {
        super(message);
        this.errorCode = errorCode;
    }

    /**
     * Returns the error code of the RST_STREAM frame, as defined by RFC 9113 section 7, such as 0x7
     * for REFUSED_STREAM or 0x8 for CANCEL. Codes unknown to RFC 9113 are reported as received.
     *
     * @return The error code of the RST_STREAM frame.
     */
    public long getErrorCode() {
        return errorCode;
    }
}
