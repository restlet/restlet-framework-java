/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.crypto;

import java.io.Serial;

/**
 * Thrown when a webhook fails verification: a header is missing or malformed, its timestamp is
 * outside the tolerance, or no signature matches.
 *
 * @see StandardWebhooks
 */
public class WebhookVerificationException extends Exception {

    @Serial private static final long serialVersionUID = 1L;

    /**
     * Constructor.
     *
     * @param message The reason of the failure.
     */
    public WebhookVerificationException(String message) {
        super(message);
    }
}
