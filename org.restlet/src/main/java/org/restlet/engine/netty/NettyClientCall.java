/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.engine.netty;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.proxy.HttpProxyHandler.HttpProxyConnectException;
import io.netty.util.concurrent.ScheduledFuture;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.PushbackInputStream;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import org.restlet.Uniform;
import org.restlet.data.ChallengeResponse;
import org.restlet.data.Header;
import org.restlet.data.Method;
import org.restlet.data.Protocol;
import org.restlet.data.Reference;
import org.restlet.data.Status;
import org.restlet.engine.connector.AddressRefusedException;
import org.restlet.engine.connector.ConnectorHelper;
import org.restlet.engine.connector.StreamResetException;
import org.restlet.engine.header.HeaderConstants;
import org.restlet.engine.header.HeaderUtils;
import org.restlet.representation.InputRepresentation;
import org.restlet.representation.Representation;
import org.restlet.service.ConnectorService;
import org.restlet.util.Series;

/**
 * HTTP client exchange based on Netty, mapping a Restlet request and response to Netty messages.
 * The calling thread waits until the response head is received; on HTTP/2, the request body is
 * written concurrently. The response body is then streamed from the connection.
 *
 * <p>This class is internal to the Netty connectors.
 */
class NettyClientCall {

    static final String ASYNC_REQUEST_BODY_ATTRIBUTE = "org.restlet.engine.netty.asyncRequestBody";

    /** The parent helper. */
    private final NettyClientHelper helper;

    /** The request method name. */
    private final String method;

    /** The request target (origin form, or absolute form for a forward proxy). */
    private final String target;

    /** The target host. */
    private final String targetHost;

    /** The target port. */
    private final int targetPort;

    /** Indicates whether the exchange is secured with TLS. */
    private final boolean secure;

    /** The transport route to the origin, or null for TCP and the configured proxies. */
    private final NettyClientTransport.Route route;

    /** The "Proxy-Authorization" header value for the CONNECT request of a tunnel, if any. */
    private volatile String tunnelProxyAuthorization;

    /** The identity of the tunnel proxy credentials, if any, keeping tunnels apart per user. */
    private volatile String tunnelProxyIdentity;

    /** The request headers. */
    private final Series<Header> requestHeaders = new Series<>(Header.class);

    /** Raw request headers that the connector derives from the entity or connection. */
    private static final Set<String> FRAMING_HEADERS =
            Set.of(
                    "content-length",
                    "transfer-encoding",
                    "connection",
                    "keep-alive",
                    "proxy-connection",
                    "upgrade",
                    "te",
                    "trailer");

    /** The lower-case names of the raw request headers written. */
    private final Set<String> rawHeaderNames = new java.util.HashSet<>();

    /** The response headers. */
    private final Series<Header> responseHeaders = new Series<>(Header.class);

    private final ReentrantLock lock = new ReentrantLock();

    private final Condition headReceived = lock.newCondition();

    private final Condition requestSentCondition = lock.newCondition();

    private final ReentrantLock responseCallbackLock = new ReentrantLock();

    /** The kind of channel carrying the exchange, set by the helper when it is acquired. */
    private volatile StreamKind kind = StreamKind.HTTP1;

    /** The channel carrying the exchange. */
    private volatile Channel channel;

    /** The response body stream. */
    private volatile ChannelInputStream body;

    /** The response being updated by this exchange. */
    private volatile org.restlet.Response response;

    private volatile org.restlet.Request currentRequest;

    /** The request trailers to send after the request entity. */
    private volatile Series<Header> requestTrailers = new Series<>(Header.class);

    /** The response status code. */
    private volatile int statusCode;

    /** The response reason phrase. */
    private volatile String reasonPhrase;

    /** The HTTP version of the response (for example "1.1" or "2.0"), or null. */
    private volatile String responseVersion;

    /** Indicates whether the response head was received. */
    private boolean head;

    /** The failure before the response head, if any. */
    private Throwable failure;

    /** The failure while writing the request body, if any. */
    private Throwable requestFailure;

    /** Indicates whether the peer reset the HTTP/2 stream with an RST_STREAM frame. */
    private volatile boolean streamReset;

    /** Signals whether the background writer or the redirect handler releases the entity. */
    private volatile CompletableFuture<Boolean> releaseRequestEntity;

    private final AtomicBoolean forceEntityRelease = new AtomicBoolean();

    private final AtomicBoolean cancelled = new AtomicBoolean();

    private boolean responseCallbackDispatched;

    private boolean responseFailureCallbackDispatched;

    private Throwable responseFailure;

    /** Indicates whether the request was fully sent. */
    private boolean requestSent;

    /** Indicates whether the response was fully received. */
    private boolean responseComplete;

    /**
     * Indicates whether the end of the response body is known: received, or announced by a zero
     * "Content-Length" header.
     */
    private boolean bodyEnded;

    /** Indicates whether the connection can carry another exchange. */
    private boolean reusable = true;

    /** Indicates whether the channel was released. */
    private boolean released;

    /** The empty multiplexed response entity to release once the response completes. */
    private Representation pendingEmptyEntity;

    /** The {@link System#nanoTime()} by which the call must end, or 0 for none. */
    private volatile long deadline;

    /** The task failing the exchange at its deadline, or null. */
    private volatile ScheduledFuture<?> deadlineTask;

    /**
     * Constructor.
     *
     * @param helper The parent HTTP client helper.
     * @param method The method name.
     * @param resourceRef The absolute target resource reference.
     * @param target The request target sent on the wire.
     * @param secure True for HTTPS.
     */
    NettyClientCall(
            NettyClientHelper helper,
            String method,
            Reference resourceRef,
            String target,
            boolean secure) {
        this(helper, method, resourceRef, target, secure, null);
    }

    /**
     * Constructor.
     *
     * @param helper The parent HTTP client helper.
     * @param method The method name.
     * @param resourceRef The absolute target resource reference.
     * @param target The request target sent on the wire.
     * @param secure True for HTTPS.
     * @param route The transport route to the origin, or null for TCP and the proxies.
     */
    NettyClientCall(
            NettyClientHelper helper,
            String method,
            Reference resourceRef,
            String target,
            boolean secure,
            NettyClientTransport.Route route) {
        this.helper = helper;
        this.method = method;
        this.target = target;
        this.targetHost = resourceRef.getHostDomain();
        int port = resourceRef.getHostPort();
        int defaultPort = secure ? 443 : 80;
        this.targetPort = (port == -1) ? defaultPort : port;
        this.secure = secure;
        this.route = route;
    }

    /**
     * Sets the deadline of the call, by which the whole exchange, up to the end of the response
     * entity, must end.
     *
     * @param deadline The {@link System#nanoTime()} by which the call must end, or 0 for none.
     */
    void setDeadline(long deadline) {
        this.deadline = deadline;
    }

    /**
     * Returns a timeout bounded by the time left until the deadline of the call.
     *
     * @param timeoutMs The timeout in milliseconds, 0 for none.
     * @return The bounded timeout in milliseconds, 0 for none.
     * @throws SocketTimeoutException If the deadline has passed.
     */
    long timeout(long timeoutMs) throws SocketTimeoutException {
        long end = this.deadline;
        if (end == 0) {
            return timeoutMs;
        }
        long left = end - System.nanoTime();
        if (left <= 0) {
            throw newDeadlineException();
        }
        long leftMs = Math.max(1, TimeUnit.NANOSECONDS.toMillis(left));
        return (timeoutMs > 0) ? Math.min(timeoutMs, leftMs) : leftMs;
    }

    /**
     * Indicates whether the call has a deadline.
     *
     * @return True if the call has a deadline.
     */
    boolean hasDeadline() {
        return this.deadline != 0;
    }

    /**
     * Indicates whether the deadline of the call has passed.
     *
     * @return True if the call has a deadline that has passed.
     */
    private boolean isPastDeadline() {
        long end = this.deadline;
        return (end != 0) && (end - System.nanoTime() <= 0);
    }

    /**
     * Returns the failure of a call whose deadline passed.
     *
     * @return The failure.
     */
    SocketTimeoutException newDeadlineException() {
        return new SocketTimeoutException(
                "The request timeout of " + helper.getRequestTimeout() + " ms elapsed");
    }

    /**
     * Fails the exchange when its deadline passes, unless it already ended: the response entity
     * then fails to be read, and the connection is closed.
     */
    private void expire() {
        lock.lock();
        try {
            if (released || (responseComplete && requestSent)) {
                return;
            }
        } finally {
            lock.unlock();
        }
        completeEntityRelease();
        onFailure(newDeadlineException());
    }

    /** Cancels the task failing the exchange at its deadline, once the exchange ended. */
    private void cancelDeadline() {
        ScheduledFuture<?> task = this.deadlineTask;
        if (task != null) {
            task.cancel(false);
        }
    }

    /**
     * Sets the kind of channel carrying the exchange.
     *
     * @param kind The kind of channel.
     */
    void setStreamKind(StreamKind kind) {
        this.kind = kind;
    }

    String getTargetHost() {
        return targetHost;
    }

    int getTargetPort() {
        return targetPort;
    }

    boolean isConfidential() {
        return secure;
    }

    /**
     * Returns the transport route to the origin, chosen when the exchange was created.
     *
     * @return The route, or null for TCP and the configured proxies.
     */
    NettyClientTransport.Route getRoute() {
        return route;
    }

    /**
     * Returns the "Proxy-Authorization" header value to send with the CONNECT request of a new
     * tunnel, if any.
     *
     * @return The header value or null.
     */
    String getTunnelProxyAuthorization() {
        return tunnelProxyAuthorization;
    }

    /**
     * Returns the identity of the credentials sent to the tunnel proxy, if any.
     *
     * @return The identity or null.
     */
    String getTunnelProxyIdentity() {
        return tunnelProxyIdentity;
    }

    /**
     * Indicates whether the exchange goes through a CONNECT tunnel of the HTTP proxy. A routed
     * exchange never does.
     */
    private boolean isTunneled() {
        return (route == null) && secure && (helper.getProxy(true, targetHost) != null);
    }

    /**
     * Indicates whether the exchange is sent to an HTTP forward proxy. A routed exchange never is.
     */
    private boolean isForwardProxied() {
        return (route == null) && !secure && (helper.getProxy(false, targetHost) != null);
    }

    /**
     * Moves the "Proxy-Authorization" header out of the request headers of a tunneled exchange: the
     * proxy only sees the CONNECT request, the request headers go to the origin server.
     *
     * @param request The Restlet request.
     */
    /**
     * Writes the headers of the {@link HeaderConstants#ATTRIBUTE_RAW_REQUEST_HEADERS} attribute,
     * each name replacing the values produced from the Restlet API.
     */
    private void addRawHeaders(org.restlet.Request request) {
        if (!(request.getAttributes().get(HeaderConstants.ATTRIBUTE_RAW_REQUEST_HEADERS)
                instanceof Series<?> raw)) {
            return;
        }
        for (Object item : raw) {
            if (item instanceof Header header) {
                String name = header.getName().toLowerCase(Locale.ROOT);
                if (!FRAMING_HEADERS.contains(name)) {
                    if (rawHeaderNames.add(name)) {
                        requestHeaders.removeAll(header.getName(), true);
                    }
                    requestHeaders.add(header.getName(), header.getValue());
                }
            }
        }
    }

    private void moveTunnelProxyAuthorization(org.restlet.Request request) {
        String authorization =
                requestHeaders.getFirstValue(HeaderConstants.HEADER_PROXY_AUTHORIZATION, true);
        if (authorization == null) {
            return;
        }
        requestHeaders.removeAll(HeaderConstants.HEADER_PROXY_AUTHORIZATION, true);
        this.tunnelProxyAuthorization = authorization;
        this.tunnelProxyIdentity = fingerprint(authorization, request.getProxyChallengeResponse());
    }

    /**
     * Returns a fingerprint of the proxy credentials, identifying the tunnels they can reuse. It
     * covers the secret or raw value, so that different credentials never share a tunnel, but not
     * the values changing with each request (e.g. Digest nonces). It is a SHA-256 hash, so the pool
     * keys don't retain the credentials in clear.
     *
     * @param authorization The "Proxy-Authorization" header value.
     * @param credentials The proxy credentials of the request, or null.
     * @return The fingerprint.
     */
    static String fingerprint(String authorization, ChallengeResponse credentials) {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }

        if (credentials == null) {
            update(digest, authorization);
        } else {
            update(digest, credentials.getScheme().getName());
            update(digest, credentials.getRawValue());
            update(digest, credentials.getIdentifier());
            update(digest, credentials.getSecret());
            update(digest, credentials.getRealm());
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static void update(MessageDigest digest, String value) {
        update(digest, (value == null) ? null : value.toCharArray());
    }

    private static void update(MessageDigest digest, char[] value) {
        if (value == null) {
            digest.update((byte) 0);
        } else {
            digest.update((byte) 1);
            ByteBuffer bytes = StandardCharsets.UTF_8.encode(CharBuffer.wrap(value));
            digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.remaining()).flip());
            digest.update(bytes);
        }
    }

    /**
     * Sends the request and updates the response. Asynchronous requests invoke their "onSent" and
     * "onResponse" callbacks once the response is updated.
     *
     * @param request The Restlet request.
     * @param response The Restlet response to update.
     */
    void handle(org.restlet.Request request, org.restlet.Response response) {
        this.response = response;
        this.currentRequest = request;
        request.setAbortAction(this::cancel);
        this.requestTrailers = request.getTrailers();
        HeaderUtils.addGeneralHeaders(request, requestHeaders);
        if (request.getEntity() != null) {
            HeaderUtils.addEntityHeaders(request.getEntity(), requestHeaders);
        }
        // NOTE: This must stay at the end because the AWS challenge scheme requires access to all
        // HTTP headers
        HeaderUtils.addRequestHeaders(request, requestHeaders);
        addRawHeaders(request);
        if (isTunneled()) {
            moveTunnelProxyAuthorization(request);
        } else if (!isForwardProxied()) {
            // Direct, SOCKS or routed connection: the proxy credentials must not reach the origin.
            requestHeaders.removeAll(HeaderConstants.HEADER_PROXY_AUTHORIZATION, true);
        }

        long end = this.deadline;
        if (end != 0) {
            // Cancelled once the exchange ends; a call already past its deadline fails at once.
            this.deadlineTask = helper.schedule(this::expire, Math.max(0, end - System.nanoTime()));
        }

        Status status = sendRequest(request);
        updateResponse(response, status);

        if (request.isAsynchronous()) {
            Uniform onSent = request.getOnSent();
            if (onSent != null) {
                onSent.handle(request, response);
            }
            dispatchInitialResponseCallback(request, response);
        }
    }

    private void dispatchInitialResponseCallback(
            org.restlet.Request request, org.restlet.Response response) {
        Uniform callback = request.getOnResponse();
        if (callback == null) {
            return;
        }
        responseCallbackLock.lock();
        try {
            Throwable failureAfterHead = getResponseFailure();
            if (failureAfterHead != null) {
                response.setStatus(Status.CONNECTOR_ERROR_COMMUNICATION, failureAfterHead);
                responseFailureCallbackDispatched = true;
            }
            responseCallbackDispatched = true;
            invokeResponseCallback(callback, request, response);
        } finally {
            responseCallbackLock.unlock();
        }
    }

    private void dispatchResponseFailureCallback(Throwable cause) {
        org.restlet.Request request = currentRequest;
        org.restlet.Response currentResponse = response;
        if (request == null || currentResponse == null) {
            return;
        }
        Uniform callback = request.getOnResponse();
        if (callback == null) {
            // The status was returned to a synchronous caller and is kept: the failure reaches the
            // response entity stream only.
            return;
        }
        if (responseCallbackLock.isHeldByCurrentThread()) {
            Thread.startVirtualThread(() -> dispatchResponseFailureCallback(cause));
            return;
        }
        responseCallbackLock.lock();
        try {
            // Otherwise, the initial callback, not dispatched yet, reports the failure.
            if (responseCallbackDispatched && !responseFailureCallbackDispatched) {
                responseFailureCallbackDispatched = true;
                currentResponse.setStatus(Status.CONNECTOR_ERROR_COMMUNICATION, cause);
                invokeResponseCallback(callback, request, currentResponse);
            }
        } finally {
            responseCallbackLock.unlock();
        }
    }

    private void invokeResponseCallback(
            Uniform callback, org.restlet.Request request, org.restlet.Response response) {
        try {
            callback.handle(request, response);
        } catch (RuntimeException e) {
            helper.getLogger()
                    .log(
                            Level.WARNING,
                            "Unexpected error or exception inside the user call back",
                            e);
        }
    }

    private Throwable getResponseFailure() {
        lock.lock();
        try {
            return responseFailure;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Sends the request and waits for the response head.
     *
     * @param request The Restlet request.
     * @return The response status, or a connector error status.
     */
    private Status sendRequest(org.restlet.Request request) {
        Status result;
        Representation entity = request.isEntityAvailable() ? request.getEntity() : null;
        ConnectorService connectorService = ConnectorHelper.getConnectorService();
        if (connectorService != null) {
            connectorService.beforeSend(entity);
        }

        boolean backgroundWriterStarted = false;
        try {
            if (cancelled.get()) {
                throw new IOException("Request cancelled by client");
            }
            attachChannel(helper.acquire(this));
            backgroundWriterStarted = sendRequestBody(request, entity, connectorService);
            awaitHead();
            result = new Status(statusCode, reasonPhrase);
            finishRequestBody(request, result, backgroundWriterStarted);
        } catch (HttpProxyConnectException e) {
            result = handleProxyConnectFailure(e);
        } catch (AddressRefusedException e) {
            result = handleConnectFailure(e);
        } catch (ConnectException e) {
            // A wait cut short by the deadline is reported as such.
            result =
                    isPastDeadline()
                            ? handleCommunicationFailure(deadlineFailure(e))
                            : handleConnectFailure(e);
        } catch (IOException e) {
            result =
                    handleCommunicationFailure(
                            (isPastDeadline() && !(e instanceof SocketTimeoutException))
                                    ? deadlineFailure(e)
                                    : e);
        } catch (RuntimeException e) {
            result = handleInternalFailure(e);
        } finally {
            if (!backgroundWriterStarted) {
                releaseRequestEntityAfterSend(request, entity, connectorService);
            }
        }

        return result;
    }

    /**
     * Attaches the acquired channel, unless the exchange was cancelled during the acquisition, in
     * which case the channel is released at once.
     *
     * @param ch The acquired channel.
     * @throws IOException If the exchange was cancelled.
     */
    private void attachChannel(Channel ch) throws IOException {
        boolean alreadyReleased;
        Throwable cause;
        lock.lock();
        try {
            this.channel = ch;
            alreadyReleased = released;
            cause = failure;
        } finally {
            lock.unlock();
        }
        if (alreadyReleased) {
            helper.release(ch, false);
            // Such as the deadline that passed during the acquisition.
            throw (cause instanceof IOException ioe)
                    ? ioe
                    : new IOException("Request cancelled by client");
        }
    }

    private boolean sendRequestBody(
            org.restlet.Request request, Representation entity, ConnectorService connectorService)
            throws IOException {
        if (kind != StreamKind.HTTP2 || entity == null || entity.getSize() == 0) {
            writeRequest(entity);
            return false;
        }

        CompletableFuture<Boolean> releaseEntity = new CompletableFuture<>();
        releaseRequestEntity = releaseEntity;
        request.getAttributes().put(ASYNC_REQUEST_BODY_ATTRIBUTE, Boolean.TRUE);
        Thread.startVirtualThread(
                () -> {
                    try {
                        writeRequest(entity);
                    } catch (IOException | RuntimeException e) {
                        if (streamReset) {
                            // The write failed on the stream the peer reset, possibly after its
                            // whole response (RFC 9113, section 8.1), whose last frames may still
                            // wait to be read: the stream's closure, once they are, ends the
                            // exchange with that response or with the reset.
                            onRequestFailure(e);
                        } else {
                            onFailure(e);
                        }
                    } finally {
                        if (releaseEntity.join() || forceEntityRelease.get()) {
                            entity.release();
                        }
                        if (connectorService != null) {
                            connectorService.afterSend(entity);
                        }
                    }
                });
        return true;
    }

    private void finishRequestBody(
            org.restlet.Request request, Status result, boolean backgroundWriterStarted)
            throws IOException {
        if (!backgroundWriterStarted) {
            return;
        }
        boolean followRedirect =
                helper.isFollowRedirects() && !request.isAsynchronous() && result.isRedirection();
        releaseRequestEntity.complete(!followRedirect);
        if (followRedirect) {
            awaitRequestSent();
        }
    }

    /**
     * Returns the failure of a call whose deadline passed, caused by another failure.
     *
     * @param cause The other failure.
     * @return The failure.
     */
    private SocketTimeoutException deadlineFailure(IOException cause) {
        SocketTimeoutException result = newDeadlineException();
        result.initCause(cause);
        return result;
    }

    private Status handleConnectFailure(ConnectException cause) {
        currentRequest.notifyDisconnect(cause);
        completeEntityRelease();
        helper.logFailure(
                (cause instanceof AddressRefusedException refused)
                        ? "The address filter refused " + refused.getAddress()
                        : "Unable to connect to the remote HTTP server",
                cause);
        abort();
        if (cause instanceof AddressRefusedException) {
            // Described by the refusal, not by the generic description of the status.
            return new Status(Status.CONNECTOR_ERROR_CONNECTION, cause, null, cause.getMessage());
        }
        return new Status(Status.CONNECTOR_ERROR_CONNECTION, cause);
    }

    /**
     * Handles the refusal of the HTTP proxy to open a CONNECT tunnel. A challenge for proxy
     * credentials is returned as a 407 response, like for a forward proxy, so the caller can
     * provide or fix the proxy credentials.
     */
    private Status handleProxyConnectFailure(HttpProxyConnectException cause) {
        HttpHeaders headers = cause.headers();
        if ((headers == null) || !headers.contains(HttpHeaderNames.PROXY_AUTHENTICATE)) {
            return handleConnectFailure(cause);
        }

        completeEntityRelease();
        helper.logFailure("The HTTP proxy requires authentication to open a tunnel", cause);
        abort();
        // Only the challenges are kept: the body of the refusal is discarded, so its entity
        // headers would not describe the response.
        for (String challenge : headers.getAll(HttpHeaderNames.PROXY_AUTHENTICATE)) {
            responseHeaders.add(HeaderConstants.HEADER_PROXY_AUTHENTICATE, challenge);
        }
        return Status.CLIENT_ERROR_PROXY_AUTHENTIFICATION_REQUIRED;
    }

    private Status handleCommunicationFailure(IOException cause) {
        currentRequest.notifyDisconnect(cause);
        completeEntityRelease();
        helper.logFailure(
                "An error occurred during the communication with the remote HTTP server", cause);
        abort();
        return new Status(Status.CONNECTOR_ERROR_COMMUNICATION, cause);
    }

    private Status handleInternalFailure(RuntimeException cause) {
        currentRequest.notifyDisconnect(cause);
        completeEntityRelease();
        helper.logFailure("An unexpected error occurred while sending the request", cause);
        abort();
        return new Status(Status.CONNECTOR_ERROR_INTERNAL, cause);
    }

    private void releaseRequestEntityAfterSend(
            org.restlet.Request request, Representation entity, ConnectorService connectorService) {
        // A repeatable entity is kept for a possible redirect (307/308) and released by the helper
        // once the redirects are followed.
        if (entity != null
                && (entity.isTransient()
                        || !helper.isFollowRedirects()
                        || request.isAsynchronous())) {
            entity.release();
        }
        if (connectorService != null) {
            connectorService.afterSend(entity);
        }
    }

    private void completeEntityRelease() {
        forceEntityRelease.set(true);
        CompletableFuture<Boolean> releaseEntity = releaseRequestEntity;
        if (releaseEntity != null) {
            releaseEntity.complete(true);
        }
    }

    private void awaitRequestSent() throws IOException {
        long timeout = helper.getIdleTimeout();
        lock.lock();
        try {
            long remaining =
                    (timeout > 0) ? TimeUnit.MILLISECONDS.toNanos(timeout) : Long.MAX_VALUE;
            while (!requestSent && requestFailure == null) {
                if (timeout > 0) {
                    if (remaining <= 0) {
                        throw new InterruptedIOException("Timed out waiting for the request body");
                    }
                    remaining = requestSentCondition.awaitNanos(remaining);
                } else {
                    requestSentCondition.await();
                }
            }
            if (requestFailure != null) {
                throw (requestFailure instanceof IOException ioe)
                        ? ioe
                        : new IOException("Unable to write the request body", requestFailure);
            }
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted while waiting for the request body");
        } finally {
            lock.unlock();
        }
    }

    /**
     * Updates the Restlet response with the status, headers and entity received.
     *
     * @param response The Restlet response.
     * @param status The response status.
     */
    private void updateResponse(org.restlet.Response response, Status status) {
        response.setStatus(status);
        response.getServerInfo().setAddress(targetHost);
        response.getServerInfo().setPort(targetPort);
        if (responseVersion != null) {
            response.setProtocol(Protocol.valueOf(secure ? "https" : "http", responseVersion));
        }
        response.getAttributes().put(HeaderConstants.ATTRIBUTE_HEADERS, responseHeaders);

        try {
            HeaderUtils.copyResponseTransportHeaders(responseHeaders, response);
        } catch (RuntimeException e) {
            helper.getLogger()
                    .log(Level.FINE, "Unable to process the headers of the HTTP response.", e);
            response.setStatus(Status.CONNECTOR_ERROR_INTERNAL, e);
        }

        Representation entity = getResponseEntity(response.getStatus());
        response.setEntity(entity);

        if (entity != null && (entity.isEmpty() || !hasBody(response.getStatus()))) {
            if (kind.isStream()
                    && hasBody(response.getStatus())
                    && deferEmptyEntityRelease(entity)) {
                // Releasing now would reset the stream and lose any trailers still to come.
                return;
            }
            entity.release();
            if (Status.SUCCESS_RESET_CONTENT.equals(response.getStatus())
                    || response.getStatus().isInformational()) {
                response.setEntity(null);
            }
        }
    }

    /**
     * Defers the release of an empty multiplexed response entity until the response completes.
     *
     * @param entity The empty response entity.
     * @return True if the release was deferred, false if the response is already complete.
     */
    private boolean deferEmptyEntityRelease(Representation entity) {
        lock.lock();
        try {
            if (responseComplete) {
                return false;
            }
            pendingEmptyEntity = entity;
            return true;
        } finally {
            lock.unlock();
        }
    }

    /** Indicates whether a response with the given status to this request has a body. */
    private boolean hasBody(Status status) {
        return !Method.HEAD.getName().equals(method)
                && !status.isInformational()
                && !Status.REDIRECTION_NOT_MODIFIED.equals(status)
                && !Status.SUCCESS_NO_CONTENT.equals(status)
                && !Status.SUCCESS_RESET_CONTENT.equals(status);
    }

    /**
     * Returns the response entity, with the metadata of the entity headers, or null.
     *
     * @param status The response status.
     * @return The response entity, or null.
     */
    private Representation getResponseEntity(Status status) {
        Representation result = null;
        String transferEncoding =
                responseHeaders.getFirstValue(HeaderConstants.HEADER_TRANSFER_ENCODING, true);
        long size =
                (transferEncoding != null && !"identity".equalsIgnoreCase(transferEncoding))
                        ? Representation.UNKNOWN_SIZE
                        : HeaderUtils.getContentLength(responseHeaders);

        if (hasBody(status)) {
            InputStream stream = getResponseEntityStream();
            // Multiplexed streams may remain idle after their response headers arrive, and so may
            // HTTP/1.1 responses whose caller asked not to wait for their body.
            org.restlet.Request request = currentRequest;
            boolean streamed =
                    request != null
                            && Boolean.TRUE.equals(
                                    request.getAttributes()
                                            .get(HeaderConstants.ATTRIBUTE_STREAMED_RESPONSE));
            if (!kind.isStream() && !(streamed && size != 0)) {
                stream = nonEmpty(stream, size == 0);
            }
            if (stream != null) {
                result = new InputRepresentation(stream, null);
                result.setSize(size);
            }
        }

        return HeaderUtils.extractEntityHeaders(responseHeaders, result);
    }

    /**
     * Returns a stream equivalent to the given one, or null if it is null or empty. A stream
     * failing before its first byte is returned as is, so that reading it reports the truncated
     * response, unless the response announced an empty body.
     *
     * @param stream The response entity stream.
     * @param emptyAnnounced True if the response announced an empty body.
     * @return An equivalent stream, or null.
     */
    private static InputStream nonEmpty(InputStream stream, boolean emptyAnnounced) {
        if (stream == null) {
            return null;
        }
        try {
            if (stream.available() > 0) {
                return stream;
            }
            PushbackInputStream result = new PushbackInputStream(stream);
            int next = result.read();
            if (next >= 0) {
                result.unread(next);
                return result;
            }
        } catch (IOException _) {
            // Each later read of the stream reports the failure again.
            return emptyAnnounced ? null : stream;
        }
        return null;
    }

    private InputStream getResponseEntityStream() {
        final ChannelInputStream stream = this.body;
        if (stream == null) {
            return null;
        }
        return new FilterInputStream(stream) {
            @Override
            public void close() throws IOException {
                super.close();
                onBodyClosed();
            }
        };
    }

    private void writeRequest(Representation entity) throws IOException {
        Channel ch = this.channel;
        HttpRequest nettyRequest = newRequestHead();
        boolean hasBody = setBodyHeaders(nettyRequest, entity);
        if (!requestTrailers.isEmpty() && !kind.isStream()) {
            HttpUtil.setTransferEncodingChunked(nettyRequest, true);
            nettyRequest.headers().remove(HttpHeaderNames.CONTENT_LENGTH);
            NettyServerCall.setTrailerNames(nettyRequest.headers(), requestTrailers);
        }

        long timeout = helper.getIdleTimeout();
        Writability.await(ch, timeout);
        check(ch.writeAndFlush(nettyRequest));
        // Read now, so that an early response (for example an error) is not missed.
        ch.read();

        if (hasBody) {
            ChannelOutputStream out =
                    new ChannelOutputStream(
                            ch, DefaultHttpContent::new, helper.getRequestBufferSize(), timeout);
            entity.write(out);
            out.close();
        }

        Writability.await(ch, timeout);
        LastHttpContent lastContent = LastHttpContent.EMPTY_LAST_CONTENT;
        if (!requestTrailers.isEmpty()) {
            DefaultLastHttpContent withTrailers = new DefaultLastHttpContent(Unpooled.EMPTY_BUFFER);
            for (Header trailer : requestTrailers) {
                String name =
                        kind.isStream()
                                ? trailer.getName().toLowerCase(Locale.ROOT)
                                : trailer.getName();
                withTrailers.trailingHeaders().add(name, trailer.getValue());
            }
            lastContent = withTrailers;
        }
        ChannelFuture sent = ch.writeAndFlush(lastContent);
        if (sent.isDone() && !sent.isSuccess() && isResponseComplete()) {
            // The server answered without waiting for the end of the request, then closed the
            // stream, as HTTP/2 allows: the exchange ended with its response.
            helper.getLogger()
                    .fine(() -> "The response came before the end of the request on " + ch);
        } else {
            check(sent);
        }
        helper.getLogger().fine(() -> "Sent the request " + method + " " + target + " on " + ch);

        lock.lock();
        try {
            requestSent = true;
            requestSentCondition.signalAll();
        } finally {
            lock.unlock();
        }
        maybeRelease();
    }

    /**
     * Returns the request target to send: on a forward proxy connection pinned to the checked IP
     * address of the origin server, the absolute URI with that address instead of the host name,
     * which the "Host" header keeps.
     *
     * @return The request target to send.
     */
    private String wireTarget() {
        Channel ch = this.channel;
        InetAddress pinned = (ch == null) ? null : ch.attr(NettyClientHelper.PINNED_TARGET).get();
        return (pinned == null) ? target : NettyClientHelper.pinTarget(target, pinned);
    }

    /**
     * Creates the request head with the Restlet request headers, adapted to the transport.
     *
     * @return The request head.
     */
    private HttpRequest newRequestHead() {
        HttpRequest result =
                new DefaultHttpRequest(
                        HttpVersion.HTTP_1_1, HttpMethod.valueOf(method), wireTarget());
        HttpHeaders headers = result.headers();

        for (Header header : requestHeaders) {
            String name = header.getName();
            if (!HeaderConstants.HEADER_CONTENT_LENGTH.equalsIgnoreCase(name)
                    && !HeaderConstants.HEADER_TRANSFER_ENCODING.equalsIgnoreCase(name)) {
                if (kind.isStream()) {
                    name = name.toLowerCase(Locale.ROOT);
                }
                headers.add(name, header.getValue());
            }
        }

        String userAgent = helper.getUserAgentField();
        // A User-Agent set through getHeaders() wins over the one of the connector parameter
        if (userAgent != null
                && !rawHeaderNames.contains("user-agent")
                && !hasUserHeader(HeaderConstants.HEADER_USER_AGENT)) {
            headers.set(HttpHeaderNames.USER_AGENT, userAgent);
        }

        if (kind.isStream()) {
            headers.remove(HttpHeaderNames.CONNECTION);
            headers.remove("Keep-Alive");
            headers.set("te", "trailers");
            // The HTTP/2 and HTTP/3 codecs read the ":scheme" pseudo-header from their extension
            // header.
            headers.set(
                    (kind == StreamKind.HTTP3) ? "x-http3-scheme" : "x-http2-scheme",
                    secure ? "https" : "http");
        } else if (!headers.contains(HttpHeaderNames.CONNECTION)) {
            headers.set(HttpHeaderNames.CONNECTION, HttpHeaderValues.KEEP_ALIVE);
        }
        return result;
    }

    /**
     * Sets the headers describing the request body.
     *
     * @param request The request head.
     * @param entity The request entity, or null.
     * @return True if a body must be written.
     */
    private boolean setBodyHeaders(HttpRequest request, Representation entity) {
        if (entity == null) {
            if (requiresContentLength(method)) {
                HttpUtil.setContentLength(request, 0);
            }
            return false;
        }
        if (entity.getSize() >= 0) {
            HttpUtil.setContentLength(request, entity.getSize());
            return entity.getSize() > 0;
        }
        if (!kind.isStream()) {
            HttpUtil.setTransferEncodingChunked(request, true);
        }
        return true;
    }

    /** Indicates if the request has a header set through getHeaders(), whatever the case. */
    private boolean hasUserHeader(String name) {
        org.restlet.Request request = currentRequest;
        return request != null && request.getHeaders().getFirst(name, true) != null;
    }

    private static boolean requiresContentLength(String method) {
        return "POST".equals(method) || "PUT".equals(method) || "PATCH".equals(method);
    }

    private boolean isResponseComplete() {
        lock.lock();
        try {
            return responseComplete;
        } finally {
            lock.unlock();
        }
    }

    private static void check(ChannelFuture future) throws IOException {
        if (future.isDone() && !future.isSuccess()) {
            throw new IOException("Unable to write the request", future.cause());
        }
    }

    private void awaitHead() throws IOException {
        long timeout = helper.getIdleTimeout();
        lock.lock();
        try {
            long remaining =
                    (timeout > 0) ? TimeUnit.MILLISECONDS.toNanos(timeout) : Long.MAX_VALUE;
            while (!head && failure == null) {
                if (timeout > 0) {
                    if (remaining <= 0) {
                        throw new InterruptedIOException("Timed out waiting for the response");
                    }
                    remaining = headReceived.awaitNanos(remaining);
                } else {
                    headReceived.await();
                }
            }
            if (!head) {
                throw (failure instanceof IOException ioe)
                        ? ioe
                        : new IOException("Unable to receive the response", failure);
            }
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted while waiting for the response");
        } finally {
            lock.unlock();
        }
    }

    // ------------------------------------------------------------------ event loop callbacks

    /**
     * Called on the event loop when the response head is received.
     *
     * @param response The response head.
     */
    void onResponseHead(HttpResponse response) {
        helper.getLogger()
                .fine(() -> "Received the response head " + response.status() + " on " + channel);
        for (Map.Entry<String, String> entry : response.headers()) {
            String name =
                    kind.isStream() ? entry.getKey().toLowerCase(Locale.ROOT) : entry.getKey();
            if (!name.regionMatches(true, 0, "x-http2-", 0, 8)
                    && !name.regionMatches(true, 0, "x-http3-", 0, 8)) {
                responseHeaders.add(name, entry.getValue());
            }
        }
        if (!HttpUtil.isKeepAlive(response)) {
            lock.lock();
            try {
                reusable = false;
            } finally {
                lock.unlock();
            }
        }

        this.statusCode = response.status().code();
        this.reasonPhrase = response.status().reasonPhrase();
        // The HTTP/2 and HTTP/3 codecs convert stream frames to HTTP/1.1 objects.
        this.responseVersion =
                kind.isStream()
                        ? kind.version().substring(kind.version().indexOf('/') + 1)
                        : response.protocolVersion().majorVersion()
                                + "."
                                + response.protocolVersion().minorVersion();
        this.body = new ChannelInputStream(channel, helper.getIdleTimeout());
        // A failure after the head of a response announcing an empty body loses nothing.
        boolean empty =
                HttpUtil.getContentLength(response, -1L) == 0
                        && !HttpUtil.isTransferEncodingChunked(response);

        lock.lock();
        try {
            head = true;
            bodyEnded = empty;
            headReceived.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Called on the event loop with a response content buffer, whose ownership is transferred.
     *
     * @param content The content buffer.
     * @return True if the event loop should read more content now.
     */
    boolean onResponseContent(ByteBuf content) {
        ChannelInputStream stream = this.body;
        if (stream == null) {
            content.release();
            return true;
        }
        return stream.offer(content);
    }

    /** Called on the event loop when the response is fully received. */
    void onResponseComplete(io.netty.handler.codec.http.HttpHeaders trailers) {
        helper.getLogger().fine(() -> "Received the end of the response on " + channel);
        org.restlet.Response currentResponse = response;
        if (currentResponse != null) {
            for (Map.Entry<String, String> trailer : trailers) {
                String name =
                        kind.isStream()
                                ? trailer.getKey().toLowerCase(Locale.ROOT)
                                : trailer.getKey();
                currentResponse.getTrailers().add(name, trailer.getValue());
            }
        }
        Representation emptyEntity;
        lock.lock();
        try {
            responseComplete = true;
            bodyEnded = true;
            emptyEntity = pendingEmptyEntity;
            pendingEmptyEntity = null;
        } finally {
            lock.unlock();
        }
        // Release the connection first, so that a synchronous caller resuming at the end of the
        // body finds it back in the pool for its next request.
        maybeRelease();
        ChannelInputStream stream = this.body;
        if (stream != null) {
            stream.end();
        }
        if (emptyEntity != null) {
            emptyEntity.release();
        }
    }

    /**
     * Called on the event loop when the peer resets the HTTP/2 stream, before the stream is closed.
     */
    void onStreamReset() {
        this.streamReset = true;
    }

    /**
     * Called when the request body cannot be written to a stream the peer reset, which is left to
     * end the exchange once closed.
     *
     * @param cause The failure cause.
     */
    private void onRequestFailure(Throwable cause) {
        lock.lock();
        try {
            if (!requestSent && requestFailure == null) {
                requestFailure = cause;
                requestSentCondition.signalAll();
            }
        } finally {
            lock.unlock();
        }
        helper.getLogger().fine(() -> "The request body was cut by the stream reset on " + channel);
    }

    /**
     * Called on the event loop when the exchange fails.
     *
     * @param cause The failure cause.
     */
    void onFailure(Throwable cause) {
        boolean notifyResponseFailure = false;
        boolean responseHeadReceived;
        boolean answered;
        lock.lock();
        try {
            if (!requestSent) {
                requestFailure = cause;
                requestSentCondition.signalAll();
            }
            if (responseComplete && requestSent) {
                return;
            }
            // A server may answer before the request is marked sent, such as an error refusing
            // it at once: the exchange then ended with its response, not with this failure.
            answered = responseComplete;
            reusable = false;
            if (!head) {
                // A stream reset is the cause of the failures it races with, such as a request
                // write to the reset stream.
                if (failure == null || cause instanceof StreamResetException) {
                    failure = cause;
                }
                headReceived.signalAll();
            } else if (responseFailure == null && !bodyEnded) {
                responseFailure = cause;
                notifyResponseFailure = true;
            }
            responseHeadReceived = head;
        } finally {
            lock.unlock();
        }
        helper.logFailure("The exchange failed on " + channel, cause);
        ChannelInputStream stream = this.body;
        org.restlet.Request request = currentRequest;
        if (request != null && !answered) {
            request.notifyDisconnect(cause);
        }
        if (stream != null) {
            stream.fail(cause);
        }
        if (responseHeadReceived && notifyResponseFailure) {
            dispatchResponseFailureCallback(cause);
        }
        abort();
    }

    private boolean cancel() {
        lock.lock();
        try {
            if (released
                    || (responseComplete && requestSent)
                    || !cancelled.compareAndSet(false, true)) {
                return false;
            }
        } finally {
            lock.unlock();
        }
        completeEntityRelease();
        onFailure(new IOException("Request cancelled by client"));
        return true;
    }

    // ------------------------------------------------------------------ connection release

    /** Called when the consumer closes the response body. */
    private void onBodyClosed() {
        lock.lock();
        try {
            if (!responseComplete) {
                // The rest of the body would have to be drained.
                reusable = false;
                responseComplete = true;
            }
        } finally {
            lock.unlock();
        }
        maybeRelease();
    }

    private void maybeRelease() {
        boolean reuse;
        lock.lock();
        try {
            if (released || !requestSent || !responseComplete) {
                return;
            }
            released = true;
            reuse = reusable;
        } finally {
            lock.unlock();
        }
        cancelDeadline();
        Channel ch = this.channel;
        if (ch != null) {
            clearAbortAction();
            helper.release(ch, reuse);
        }
    }

    /** Releases the channel without reusing it. */
    private void abort() {
        Channel ch;
        lock.lock();
        try {
            if (released) {
                return;
            }
            released = true;
            reusable = false;
            // Read under the lock: a channel attached later is released by attachChannel().
            ch = this.channel;
        } finally {
            lock.unlock();
        }
        cancelDeadline();
        clearAbortAction();
        if (ch != null) {
            helper.release(ch, false);
        }
    }

    private void clearAbortAction() {
        org.restlet.Request request = currentRequest;
        if (request != null) {
            request.setAbortAction(null);
        }
    }
}
