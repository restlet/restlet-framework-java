/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.websocket;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import org.restlet.util.ReconnectListener;
import org.restlet.util.ReconnectPolicy;

/**
 * A WebSocket client session that opens again when it drops, as a {@link ReconnectPolicy} says,
 * running an opening hook on each new session, for example to send the subscription messages of the
 * feed again. Used like a session, with blocking calls: {@link #receive()} reconnects when the
 * session closes, and returns null once closed or given up. Attempts are counted from the last
 * message received.
 *
 * <p>A session the server closes with {@link WebSocketSession#NORMAL_CLOSURE} or {@link
 * WebSocketSession#GOING_AWAY} is opened again as well, unless the policy's predicate refuses a
 * null failure; one this side closes, with {@link #close()}, is not. A handshake the server refuses
 * fails with an {@link org.restlet.util.UnexpectedResponseException} among its causes, carrying the
 * status, which the default policy doesn't retry for a client error such as 401, 403 or 404. Nor
 * does it retry an {@link org.restlet.engine.connector.AddressRefusedException}, when the address
 * filter of the client refuses the address of the server.
 */
public final class ReconnectingWebSocket implements AutoCloseable {

    /** Runs on each new session before it is used, such as to send subscription messages. */
    @FunctionalInterface
    public interface Opener {

        /**
         * Prepares a new session.
         *
         * @param session The session, just opened.
         * @param reconnected Whether it replaces a dropped one.
         * @throws IOException If the session can't be prepared: it is closed, and treated as a
         *     failed attempt.
         */
        void open(WebSocketSession session, boolean reconnected) throws IOException;
    }

    private final WebSocketClient client;

    private final URI uri;

    private final List<String> subprotocols;

    private final Supplier<Map<String, String>> headers;

    private final ReconnectPolicy policy;

    private final ReconnectListener listener;

    private final Opener opener;

    private final Object lock = new Object();

    private volatile WebSocketSession session;

    private volatile boolean closed;

    private boolean givenUp;

    /** The attempts made since the last message received. */
    private int attempts;

    private ReconnectingWebSocket(
            WebSocketClient client,
            URI uri,
            List<String> subprotocols,
            Supplier<Map<String, String>> headers,
            ReconnectPolicy policy,
            ReconnectListener listener,
            Opener opener) {
        this.client = client;
        this.uri = uri;
        this.subprotocols = List.copyOf(subprotocols);
        this.headers = headers;
        this.policy = policy;
        this.listener = listener == null ? ReconnectListener.NONE : listener;
        this.opener = opener;
    }

    /**
     * Opens a session, retrying as the policy says when the first attempt fails.
     *
     * @param client The WebSocket client, started if needed.
     * @param uri The "ws" or "wss" URI.
     * @param subprotocols The subprotocols to offer, in preference order.
     * @param headers Supplies the additional handshake request headers on each attempt, so that
     *     credentials such as a bearer token can be refreshed.
     * @param policy The reconnection policy.
     * @param listener Told of connections, drops and the end of attempts, or null.
     * @param opener Runs on each new session, or null.
     * @return The open session.
     * @throws IOException The last failure, once the policy gives up.
     */
    public static ReconnectingWebSocket connect(
            WebSocketClient client,
            URI uri,
            List<String> subprotocols,
            Supplier<Map<String, String>> headers,
            ReconnectPolicy policy,
            ReconnectListener listener,
            Opener opener)
            throws IOException {
        ReconnectingWebSocket socket =
                new ReconnectingWebSocket(
                        Objects.requireNonNull(client, "client"),
                        Objects.requireNonNull(uri, "uri"),
                        Objects.requireNonNull(subprotocols, "subprotocols"),
                        Objects.requireNonNull(headers, "headers"),
                        Objects.requireNonNull(policy, "policy"),
                        listener,
                        opener);
        try {
            if (!socket.install(socket.open(false))) {
                return socket;
            }
            socket.listener.onConnect(0);
        } catch (IOException first) {
            if (!socket.reconnect(first, false)) {
                throw first;
            }
        }
        return socket;
    }

    /**
     * Returns the current session, which a reconnection replaces.
     *
     * @return The session, or null once closed or given up.
     */
    public WebSocketSession getSession() {
        return closed ? null : session;
    }

    /**
     * Blocks until the next message, opening the session again when it dropped.
     *
     * @return The next message, or null once closed or given up.
     * @throws IOException The last failure, when the policy gives up after one.
     */
    public WebSocketMessage receive() throws IOException {
        while (!closed) {
            WebSocketSession current = session;
            if (current == null) {
                return null;
            }
            WebSocketMessage message;
            IOException failure = null;
            try {
                message = current.receive();
            } catch (InterruptedIOException e) {
                throw e;
            } catch (IOException e) {
                message = null;
                failure = e;
            }
            if (message != null) {
                attempts = 0;
                return message;
            }
            if (closed) {
                return null;
            }
            if (failure == null && current.isOpen()) {
                continue;
            }
            if (!reconnect(failure != null ? failure : dropCause(current), true)) {
                return null;
            }
        }
        return null;
    }

    /**
     * Sends a text message on the current session.
     *
     * @param text The text.
     * @throws IOException If the session is closed or the write fails; the message is not sent
     *     again on the next session.
     */
    public void send(String text) throws IOException {
        current().sendText(text);
    }

    /**
     * Sends a message on the current session.
     *
     * @param message The message.
     * @throws IOException If the session is closed or the write fails; the message is not sent
     *     again on the next session.
     */
    public void send(WebSocketMessage message) throws IOException {
        current().send(message);
    }

    /**
     * Closes the current session normally, and stops reconnecting.
     *
     * @throws IOException If the wait for the close handshake is interrupted.
     */
    @Override
    public void close() throws IOException {
        closed = true;
        synchronized (lock) {
            lock.notifyAll();
        }
        WebSocketSession current = session;
        if (current != null) {
            current.close();
        }
    }

    private WebSocketSession current() throws IOException {
        WebSocketSession current = session;
        if (closed || current == null) {
            throw new IOException("The WebSocket session is closed");
        }
        return current;
    }

    /** Why a session closed: null when the server closed it normally. */
    private static Throwable dropCause(WebSocketSession dropped) {
        int code = dropped.getCloseCode();
        if (code == WebSocketSession.NORMAL_CLOSURE || code == WebSocketSession.GOING_AWAY) {
            return null;
        }
        return new IOException(
                "The WebSocket session closed with status "
                        + code
                        + (dropped.getCloseReason() == null
                                ? ""
                                : ": " + dropped.getCloseReason()));
    }

    /**
     * Opens a new session as the policy says.
     *
     * @param cause Why the last session ended or failed to open, null when closed normally.
     * @param connected Whether a session was open, rather than failing to open at first.
     * @return True once open; false once closed or given up after a normal close.
     * @throws IOException The last failure, when the policy gives up after one.
     */
    private boolean reconnect(Throwable cause, boolean connected) throws IOException {
        if (connected) {
            listener.onDisconnect(cause);
        }
        Throwable last = cause;
        while (!closed) {
            int attempt = ++attempts;
            if (!policy.shouldRetry(attempt, last)) {
                giveUp(last);
                if (last instanceof IOException failure) {
                    throw failure;
                }
                return false;
            }
            if (!await(policy.delay(attempt).toMillis())) {
                return false;
            }
            try {
                if (!install(open(connected))) {
                    return false;
                }
                listener.onConnect(attempt);
                return true;
            } catch (InterruptedIOException e) {
                giveUp(e);
                throw e;
            } catch (IOException e) {
                last = e;
            }
        }
        return false;
    }

    private void giveUp(Throwable last) {
        synchronized (lock) {
            givenUp = true;
        }
        session = null;
        listener.onGiveUp(last);
    }

    /**
     * Makes a new session the current one, unless closed meanwhile: close() may have missed it.
     *
     * @return False once closed.
     */
    private boolean install(WebSocketSession opened) throws IOException {
        session = opened;
        if (closed) {
            opened.close();
            return false;
        }
        return true;
    }

    /** Opens a session and runs the opener on it. */
    private WebSocketSession open(boolean reconnected) throws IOException {
        Map<String, String> sent = headers.get();
        WebSocketSession opened =
                client.connect(
                        uri, subprotocols, sent == null ? Map.of() : new LinkedHashMap<>(sent));
        if (opener != null) {
            try {
                opener.open(opened, reconnected);
            } catch (IOException | RuntimeException e) {
                opened.close(WebSocketSession.INTERNAL_ERROR, null);
                throw e instanceof IOException io ? io : new IOException(e);
            }
        }
        return opened;
    }

    private boolean await(long delayMs) throws IOException {
        synchronized (lock) {
            long deadline = System.nanoTime() + delayMs * 1_000_000L;
            long remaining = delayMs;
            while (!closed && !givenUp && remaining > 0) {
                try {
                    lock.wait(remaining);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException("Interrupted while waiting to reconnect");
                }
                remaining = (deadline - System.nanoTime()) / 1_000_000L;
            }
            return !closed;
        }
    }
}
