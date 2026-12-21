/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp.internal;

import java.util.Base64;
import java.util.Collection;
import java.util.regex.Pattern;
import org.restlet.ext.crypto.DigestUtils;
import org.restlet.ext.crypto.StandardWebhooks;

/**
 * Adapts the ext.crypto {@link StandardWebhooks} signer to MCP Events (SEP-3415): checks secrets as
 * SEP-3415 requires them, and tells which of several secrets signed a message, so that a receiver
 * can bind it to a subscription. Internal to the MCP extension.
 */
public final class McpWebhookSignature {

    /** Padded standard base64, as Standard Webhooks secrets are written. */
    private static final Pattern BASE64 =
            Pattern.compile(
                    "(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=|[A-Za-z0-9+/]{4})");

    private McpWebhookSignature() {}

    /**
     * Whether a value is a Standard Webhooks secret as SEP-3415 requires it: {@code whsec_} and the
     * base64 of 24 to 64 bytes. Stricter than {@link StandardWebhooks#decodeSecret(String)}, which
     * makes the prefix and the padding optional.
     *
     * @param secret The value, or null.
     * @return True if valid.
     */
    public static boolean isValidSecret(String secret) {
        if (secret == null || !secret.startsWith(StandardWebhooks.SECRET_PREFIX)) {
            return false;
        }
        String encoded = secret.substring(StandardWebhooks.SECRET_PREFIX.length());
        if (!BASE64.matcher(encoded).matches()) {
            return false;
        }
        int length = Base64.getDecoder().decode(encoded).length;
        return length >= 24 && length <= 64;
    }

    /**
     * The secret under which a {@code webhook-signature} header holds a {@code v1} signature of a
     * message: each secret signs the message through {@link StandardWebhooks#sign(String, long,
     * byte[])}, and its signature is compared with each one of the header in constant time.
     *
     * @param header The header value, or null.
     * @param secrets The secrets to try, valid ones.
     * @param webhookId The {@code webhook-id}.
     * @param timestamp The {@code webhook-timestamp}, in seconds.
     * @param body The raw body.
     * @return The first secret that verifies, or null, as for an empty {@code webhook-id}, which
     *     Standard Webhooks doesn't sign.
     */
    public static String match(
            String header,
            Collection<String> secrets,
            String webhookId,
            long timestamp,
            byte[] body) {
        if (header == null || webhookId == null || webhookId.isEmpty()) {
            return null;
        }
        String[] signatures = header.trim().split(" +");
        for (String secret : secrets) {
            String expected = new StandardWebhooks(secret).sign(webhookId, timestamp, body);
            for (String signature : signatures) {
                if (DigestUtils.isEqual(expected, signature)) {
                    return secret;
                }
            }
        }
        return null;
    }
}
