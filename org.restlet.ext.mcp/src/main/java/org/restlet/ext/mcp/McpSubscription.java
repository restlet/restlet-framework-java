/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

/**
 * A subscription field an application honours on {@code subscriptions/listen} streams, for {@link
 * McpServerAdapter#getSubscriptions()}, beyond the tools, prompts and resources changes the adapter
 * honours itself: the field its {@link McpNotification}s are sent on. When a client asks for the
 * field, the honour function decides the value the stream is acknowledged with, or refuses the
 * field.
 *
 * <p>A scoped field's notifications must each be {@link McpNotification#scopedTo scoped}, and an
 * unscoped field's must not be: the adapter refuses to publish them otherwise, since an unscoped
 * notification would reach every stream of a scoped field, and a scoped one on an unscoped field
 * every stream asking for its scope.
 *
 * <p>A field may also have a {@link Listener}, given each stream the field was honoured for once
 * the stream was acknowledged, to send that stream its own notifications and end it, such as a
 * stream of the Tasks extension sending the current state of the tasks it agreed to, then
 * completing once they all ended. Experimental.
 *
 * @param field The subscription field, such as {@code io.modelcontextprotocol/tasks}.
 * @param honour Decides the honoured value: for a scoped field, the stream's scope.
 * @param scoped Whether the field's notifications are scoped.
 * @param listener Given each stream the field was honoured for, or null.
 */
public record McpSubscription(String field, Honour honour, boolean scoped, Listener listener) {

    /** Decides whether, and with which value, a stream's request for the field is honoured. */
    @FunctionalInterface
    public interface Honour {
        /**
         * Honours a request for the field.
         *
         * @param context The listening request's context, with its principal.
         * @param requested The value the client asked for, not null.
         * @return The honoured value, or null to refuse the field.
         */
        Object honour(McpRequestContext context, Object requested);
    }

    /** Given each stream a field was honoured for, once the stream was acknowledged. */
    @FunctionalInterface
    public interface Listener {
        /**
         * Starts serving a stream the field was honoured for, once acknowledged and before the
         * acknowledgment is written, so that the client never sees the acknowledgment before the
         * listener ran: what it sends, such as the current state of each task the stream agreed to,
         * follows the acknowledgment and replaces, on a slow stream, a pending broadcast
         * notification of the same coalescing identity, see {@link McpListenStream#send}. It runs
         * on the thread serving the stream, which waits for it, so it must be quick, such as
         * sending a few notifications or registering the stream where the application finds it
         * again; one that throws is logged, and the stream goes on. A stream honoured for several
         * fields with a listener gives each the same handle, so completing it from one listener
         * ends it for the other fields too.
         *
         * @param context The listening request's context, as the honour function saw it.
         * @param honoured The value the field was acknowledged with, not null.
         * @param stream The stream.
         */
        void listening(McpRequestContext context, Object honoured, McpListenStream stream);
    }

    /**
     * Creates a subscription without listener.
     *
     * @param field The subscription field.
     * @param honour Decides the honoured value.
     * @param scoped Whether the field's notifications are scoped.
     */
    public McpSubscription(String field, Honour honour, boolean scoped) {
        this(field, honour, scoped, null);
    }

    /**
     * Creates a subscription.
     *
     * @param field The subscription field.
     * @param honour Decides the honoured value.
     * @param scoped Whether the field's notifications are scoped.
     * @param listener Given each stream the field was honoured for, or null.
     */
    public McpSubscription {
        Objects.requireNonNull(field, "field");
        Objects.requireNonNull(honour, "honour");
        if (field.isBlank()) {
            throw new IllegalArgumentException("An MCP subscription field must not be blank");
        }
    }

    /**
     * Returns this subscription giving each stream the field was honoured for to a listener.
     *
     * @param value The listener.
     * @return A copy of this subscription.
     */
    public McpSubscription withListener(Listener value) {
        return new McpSubscription(
                field, honour, scoped, Objects.requireNonNull(value, "listener"));
    }

    /**
     * A field honoured as the client asked for it, for notifications every stream may receive.
     *
     * @param field The subscription field.
     * @return The subscription.
     */
    public static McpSubscription of(String field) {
        return new McpSubscription(field, (context, requested) -> requested, false);
    }

    /**
     * A field honoured with the scope of the listening principal, for notifications only that
     * principal's streams may receive: publish them {@link McpNotification#scopedTo scoped to}
     * {@link #principalScope(String)} of their principal. The field is refused to a stream without
     * principal. The scope is a digest, so the acknowledgment doesn't carry the principal in clear;
     * a client can't ask for another principal's scope, since the adapter decides it.
     *
     * @param field The subscription field.
     * @return The subscription.
     */
    public static McpSubscription scopedToPrincipal(String field) {
        return new McpSubscription(
                field,
                (context, requested) ->
                        context.principal().map(McpSubscription::principalScope).orElse(null),
                true);
    }

    /**
     * The scope of a principal's streams, see {@link #scopedToPrincipal(String)}.
     *
     * @param principal The principal.
     * @return The scope: a SHA-256 digest, in hex.
     */
    public static String principalScope(String principal) {
        Objects.requireNonNull(principal, "principal");
        try {
            byte[] digest =
                    MessageDigest.getInstance("SHA-256")
                            .digest(("p:" + principal).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }
}
