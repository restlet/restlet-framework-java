/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp;

/**
 * One {@code subscriptions/listen} stream, as an {@link McpSubscription.Listener} is given it once
 * the stream was acknowledged, before the acknowledgment is written: the application sends
 * notifications to that stream alone, such as the current state of the tasks it agreed to,
 * completes the stream once it has nothing more to send, and learns when the stream ends, however
 * it ends. The methods may be called from any thread. Experimental.
 */
public interface McpListenStream {

    /**
     * Sends a notification to this stream only, after its acknowledgment, as a {@link
     * McpServerAdapter#getChanges() broadcast} one would reach it: checked against the adapter's
     * subscriptions, its params converted at once, and, on a slow stream, replacing a pending
     * notification, broadcast or sent, of the same method, field, scope, {@link
     * McpNotification#element() element} and {@link McpNotification#key() key}: built as the
     * broadcast ones are, such as {@code forElement(taskId).coalescedBy(taskId)}.
     *
     * @param notification The notification, which the stream's acknowledged subscriptions must
     *     honour.
     * @return True if the stream took it, false once the stream ended or {@link #complete()
     *     completes}.
     * @throws IllegalArgumentException If the adapter would refuse to broadcast the notification,
     *     or the stream's acknowledged subscriptions don't honour it.
     */
    boolean send(McpNotification notification);

    /**
     * Ends the stream gracefully, as at its {@link McpRequestContext#setStreamExpiry expiry}, but
     * only once the notifications it took were written: it takes no more, and then ends with the
     * completion result of {@code subscriptions/listen}, followed over stdio by the {@code
     * notifications/cancelled} the protocol requires of a server ending a stream. Its expiry or
     * check may still end it first, dropping what it has pending. The stream is the same for every
     * field it was honoured for, so completing it ends them all. Completing a stream twice, or one
     * that ended, does nothing.
     */
    void complete();

    /**
     * Whether the stream still takes notifications: false once it ended, or once {@link
     * #complete()} was called.
     *
     * @return True while the stream is open.
     */
    boolean isOpen();

    /**
     * Runs an action once the stream ended, however it ended: completed, at its expiry, its check
     * refusing, cancelled by the client, the client gone, or the adapter stopped. It runs once, on
     * the thread ending the stream, or at once on the calling thread if the stream already ended;
     * an action that throws is logged and doesn't keep the others from running.
     *
     * @param action The action.
     */
    void onEnd(Runnable action);
}
