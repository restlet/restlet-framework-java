/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp.internal;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Collection;
import java.util.List;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * The Standard Webhooks signature of MCP Events deliveries: {@code v1,} and the base64 HMAC-SHA256
 * of {@code webhook-id.webhook-timestamp.body} under the decoded {@code whsec_} secret, several
 * signatures separated by spaces during a secret rotation. Internal to the MCP extension.
 *
 * <p>TODO(#1875): sign through the ext.crypto Standard Webhooks signer once it lands on 3.0.
 */
public final class McpWebhookSignature {
    /** The prefix of a Standard Webhooks symmetric secret. */
    public static final String PREFIX = "whsec_";

    /** Padded standard base64, as Standard Webhooks secrets are written. */
    private static final Pattern BASE64 =
            Pattern.compile(
                    "(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=|[A-Za-z0-9+/]{4})");

    private McpWebhookSignature() {}

    /**
     * Whether a value is a Standard Webhooks secret as SEP-3415 requires it: {@code whsec_} and the
     * base64 of 24 to 64 bytes.
     *
     * @param secret The value, or null.
     * @return True if valid.
     */
    public static boolean isValidSecret(String secret) {
        if (secret == null || !secret.startsWith(PREFIX)) {
            return false;
        }
        String encoded = secret.substring(PREFIX.length());
        if (!BASE64.matcher(encoded).matches()) {
            return false;
        }
        int length = Base64.getDecoder().decode(encoded).length;
        return length >= 24 && length <= 64;
    }

    /**
     * The {@code webhook-signature} header of a message.
     *
     * @param secrets The secrets signing it, current first.
     * @param webhookId The {@code webhook-id}.
     * @param timestamp The {@code webhook-timestamp}, in seconds.
     * @param body The raw body.
     * @return The header value.
     */
    public static String sign(List<String> secrets, String webhookId, long timestamp, byte[] body) {
        StringBuilder header = new StringBuilder();
        for (String secret : secrets) {
            if (!header.isEmpty()) {
                header.append(' ');
            }
            header.append("v1,").append(sign(secret, webhookId, timestamp, body));
        }
        return header.toString();
    }

    /**
     * The secret under which a {@code webhook-signature} header holds a {@code v1} signature of a
     * message, compared in constant time.
     *
     * @param header The header value, or null.
     * @param secrets The secrets to try, valid ones.
     * @param webhookId The {@code webhook-id}.
     * @param timestamp The {@code webhook-timestamp}, in seconds.
     * @param body The raw body.
     * @return The first secret that verifies, or null.
     */
    public static String match(
            String header,
            Collection<String> secrets,
            String webhookId,
            long timestamp,
            byte[] body) {
        if (header == null) {
            return null;
        }
        String[] signatures = header.trim().split(" +");
        for (String secret : secrets) {
            byte[] expected =
                    sign(secret, webhookId, timestamp, body).getBytes(StandardCharsets.US_ASCII);
            for (String signature : signatures) {
                if (signature.startsWith("v1,")
                        && MessageDigest.isEqual(
                                expected,
                                signature.substring(3).getBytes(StandardCharsets.US_ASCII))) {
                    return secret;
                }
            }
        }
        return null;
    }

    private static String sign(String secret, String webhookId, long timestamp, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(
                    new SecretKeySpec(
                            Base64.getDecoder().decode(secret.substring(PREFIX.length())),
                            "HmacSHA256"));
            mac.update((webhookId + "." + timestamp + ".").getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(mac.doFinal(body));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is unavailable", e);
        }
    }
}
