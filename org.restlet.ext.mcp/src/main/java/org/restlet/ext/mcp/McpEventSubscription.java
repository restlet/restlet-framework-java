/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * A webhook subscription of the MCP Events extension, as an {@link McpEventSubscriptionStore} keeps
 * it. Its key is {@code (principal, url, name, arguments)}, from which its {@code id} derives; a
 * record exists only once its endpoint was verified. Experimental.
 *
 * @param id The derived identifier, sent as {@code X-MCP-Subscription-Id}: a routing handle, not a
 *     capability.
 * @param principal The authenticated subject that subscribed.
 * @param name The event name.
 * @param arguments The subscription arguments, as the client sent them.
 * @param url The callback URL.
 * @param secret The current {@code whsec_} signing secret. A store keeping subscriptions at rest
 *     should encrypt it.
 * @param previousSecret The secret it replaced, still signing alongside it, or null.
 * @param previousSecretUntil Until when the previous secret signs too, or null.
 * @param expiresAt When the subscription expires unless refreshed, or null for no expiry.
 * @param createdAt When it was created.
 * @param cursor The position delivery reached, from which it resumes after a restart, or null.
 */
public record McpEventSubscription(
        String id,
        String principal,
        String name,
        Map<String, Object> arguments,
        String url,
        String secret,
        String previousSecret,
        Instant previousSecretUntil,
        Instant expiresAt,
        Instant createdAt,
        String cursor) {

    /** Creates a subscription. */
    public McpEventSubscription {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(principal, "principal");
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(url, "url");
        Objects.requireNonNull(secret, "secret");
        Objects.requireNonNull(createdAt, "createdAt");
        arguments =
                Collections.unmodifiableMap(
                        new LinkedHashMap<>(arguments == null ? Map.of() : arguments));
    }

    /**
     * Whether the subscription expired at an instant.
     *
     * @param now The instant.
     * @return True once its expiry passed.
     */
    public boolean isExpired(Instant now) {
        return expiresAt != null && !now.isBefore(expiresAt);
    }

    /**
     * The secrets signing a delivery at an instant: the current one, then the previous one during
     * its grace window.
     *
     * @param now The instant.
     * @return The secrets, current first.
     */
    public java.util.List<String> signingSecrets(Instant now) {
        return previousSecret != null
                        && previousSecretUntil != null
                        && now.isBefore(previousSecretUntil)
                ? java.util.List.of(secret, previousSecret)
                : java.util.List.of(secret);
    }

    /**
     * This subscription with a new expiry.
     *
     * @param value The expiry, or null for none.
     * @return A copy of this subscription.
     */
    public McpEventSubscription withExpiry(Instant value) {
        return new McpEventSubscription(
                id,
                principal,
                name,
                arguments,
                url,
                secret,
                previousSecret,
                previousSecretUntil,
                value,
                createdAt,
                cursor);
    }

    /**
     * This subscription signing with a new secret, the current one still signing until a given
     * instant. The same secret changes nothing.
     *
     * @param value The new secret.
     * @param graceUntil Until when the replaced secret signs too.
     * @return A copy of this subscription.
     */
    public McpEventSubscription withSecret(String value, Instant graceUntil) {
        if (secret.equals(value)) {
            return this;
        }
        return new McpEventSubscription(
                id,
                principal,
                name,
                arguments,
                url,
                value,
                secret,
                graceUntil,
                expiresAt,
                createdAt,
                cursor);
    }

    /**
     * This subscription at another delivery position.
     *
     * @param value The position, or null.
     * @return A copy of this subscription.
     */
    public McpEventSubscription withCursor(String value) {
        return new McpEventSubscription(
                id,
                principal,
                name,
                arguments,
                url,
                secret,
                previousSecret,
                previousSecretUntil,
                expiresAt,
                createdAt,
                value);
    }

    @Override
    public String toString() {
        // Never the secrets.
        return "McpEventSubscription[id=" + id + ", name=" + name + ", url=" + url + "]";
    }
}
