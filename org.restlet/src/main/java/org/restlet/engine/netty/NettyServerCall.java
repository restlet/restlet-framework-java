/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.engine.netty;

import static org.restlet.engine.header.HeaderConstants.ATTRIBUTE_HEADERS;
import static org.restlet.engine.header.HeaderConstants.ATTRIBUTE_HTTPS_KEY_SIZE;
import static org.restlet.engine.header.HeaderConstants.ATTRIBUTE_HTTPS_SERVER_NAME;
import static org.restlet.engine.header.HeaderConstants.ATTRIBUTE_HTTPS_SSL_SESSION_ID;
import static org.restlet.engine.header.HeaderConstants.ATTRIBUTE_VERSION;

import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpServerKeepAliveHandler;
import io.netty.handler.codec.http.HttpServerUpgradeHandler;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.codec.http2.DefaultHttp2ResetFrame;
import io.netty.handler.codec.http2.Http2Error;
import io.netty.handler.ssl.SslHandler;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PushbackInputStream;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.channels.ClosedChannelException;
import java.security.cert.Certificate;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import org.restlet.Context;
import org.restlet.Response;
import org.restlet.Uniform;
import org.restlet.data.Header;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import org.restlet.engine.Engine;
import org.restlet.engine.connector.ConnectorHelper;
import org.restlet.engine.header.HeaderConstants;
import org.restlet.engine.header.HeaderUtils;
import org.restlet.engine.ssl.SslUtils;
import org.restlet.representation.EmptyRepresentation;
import org.restlet.representation.InputRepresentation;
import org.restlet.representation.Representation;
import org.restlet.service.ConnectorService;
import org.restlet.util.Series;

/**
 * Server exchange bridging a Netty HTTP request (HTTP/1.1, or one HTTP/2 or HTTP/3 stream converted
 * to HTTP/1 objects) to a Restlet {@link org.restlet.Request} and {@link Response}. The request
 * body is exposed as a blocking stream fed by the event loop; the response body is written through
 * a blocking stream with back-pressure.
 *
 * @author Jerome Louvel
 */
class NettyServerCall {

    /**
     * Maximum number of unread HTTP/1.1 request body bytes still in transit that a response can
     * discard while keeping the connection alive.
     */
    static final long MAX_DISCARDED_BYTES = ChannelInputStream.HIGH_WATER_MARK;

    /** The failure of a response dropped because the connector already answered the request. */
    private static final String ABANDONED =
            "Response dropped: the request was answered after the idle timeout";

    /** The parent helper. */
    private final NettyServerHelper helper;

    /** The channel carrying this exchange (a child stream channel for HTTP/2 and HTTP/3). */
    private final Channel channel;

    /** The parent connection channel, used for addresses and TLS information. */
    private final Channel connection;

    /** The kind of channel carrying the exchange. */
    private final StreamKind kind;

    /** The Netty request head. */
    private final HttpRequest request;

    /** The request body stream fed by the event loop. */
    private final ChannelInputStream requestBody;

    /** Indicates whether the connection is secured with TLS. */
    private final boolean confidential;

    /** The request headers, copied once from the Netty request head. */
    private final Series<Header> requestHeaders;

    /** The response headers. */
    private final Series<Header> responseHeaders = new Series<>(Header.class);

    /** Raw response headers that would break the message framing. */
    private static final Set<String> FRAMING_HEADERS =
            Set.of(
                    "content-type",
                    "content-length",
                    "content-encoding",
                    "transfer-encoding",
                    "connection",
                    "keep-alive",
                    "proxy-connection",
                    "upgrade",
                    "te",
                    "trailer");

    /** A failure writing the response body that left the connection open, if any. */
    private volatile Throwable bodyFailure;

    /** The trailing headers received with the request entity. */
    private final Series<Header> requestTrailers = new Series<>(Header.class);

    /** The trailing headers to send with the response entity. */
    private Series<Header> responseTrailers = new Series<>(Header.class);

    /** Indicates whether response trailers are valid for the response being sent. */
    private boolean responseTrailersEnabled;

    /** The response status code. */
    private volatile int statusCode = 200;

    /** The response reason phrase. */
    private volatile String reasonPhrase;

    /** Indicates whether the response head was written. */
    private volatile boolean responseHeadWritten;

    /** Indicates whether the HTTP/1.1 response head announced a persistent connection. */
    private volatile boolean keepAliveAnnounced;

    /** Indicates that an empty multiplexed response ended with its initial headers. */
    private boolean responseEndedWithHead;

    /** Indicates whether the exchange was completed. */
    private volatile boolean completed;

    /**
     * Indicates whether the connector answered the request itself, the call giving no response
     * within the idle timeout: the response of the call is then dropped.
     */
    private volatile boolean abandoned;

    private NettyRequest restletRequest;

    private Throwable disconnectCause;

    /** Indicates whether the terminal response write was flushed, or the exchange handed over. */
    private boolean responseDelivered;

    /** The write of a response head that also ends the response, if any. */
    private ChannelFuture responseEndFuture;

    /** The response body stream, if any. */
    private volatile ChannelOutputStream responseBody;

    /** Whether this call holds an open SSE stream permit. */
    private boolean eventStreamPermit;

    /** The "Alt-Svc" header value advertising HTTP/3, or null. */
    private volatile String altSvc;

    /**
     * Constructor.
     *
     * @param helper The parent server helper, providing the server and the output settings.
     * @param channel The channel carrying the exchange.
     * @param kind The kind of channel carrying the exchange.
     * @param request The Netty request head.
     * @param requestBody The request body stream.
     * @param confidential Whether the connection is secured with TLS.
     */
    NettyServerCall(
            NettyServerHelper helper,
            Channel channel,
            StreamKind kind,
            HttpRequest request,
            ChannelInputStream requestBody,
            boolean confidential) {
        this.helper = helper;
        this.channel = channel;
        this.kind = kind;
        this.connection = kind.isStream() ? channel.parent() : channel;
        this.request = request;
        this.requestBody = requestBody;
        this.confidential = confidential;
        this.requestHeaders = copyHeaders(request, kind.isStream());
    }

    /**
     * Copies the Netty request headers, except the HTTP/2 pseudo-headers. HTTP/2 and HTTP/3 carry
     * the host in the ":authority" pseudo-header, mapped to a "Host" header when absent.
     */
    private static Series<Header> copyHeaders(HttpRequest request, boolean lowerCaseNames) {
        Series<Header> result = new Series<>(Header.class);
        for (Map.Entry<String, String> header : request.headers()) {
            if (!header.getKey().startsWith(":")) {
                String name =
                        lowerCaseNames ? header.getKey().toLowerCase(Locale.ROOT) : header.getKey();
                result.add(name, header.getValue());
            }
        }
        if (result.getFirstValue(HeaderConstants.HEADER_HOST, true) == null) {
            String authority = request.headers().get(":authority");
            if (authority != null) {
                result.add(
                        lowerCaseNames
                                ? HeaderConstants.HEADER_HOST.toLowerCase(Locale.ROOT)
                                : HeaderConstants.HEADER_HOST,
                        authority);
            }
        }
        return result;
    }

    /**
     * Sets the "Alt-Svc" header value advertising HTTP/3, added to the response unless the
     * application sets one.
     *
     * @param altSvc The "Alt-Svc" header value, or null.
     */
    void setAltSvc(String altSvc) {
        this.altSvc = altSvc;
    }

    private Logger getLogger() {
        return helper.getLogger();
    }

    // ------------------------------------------------------------------ request side

    /**
     * Creates the Restlet request of this exchange.
     *
     * @param context The context of the server connector.
     * @return The Restlet request.
     */
    synchronized NettyRequest toRequest(Context context) {
        NettyRequest result = new NettyRequest(context, this);
        restletRequest = result;
        if (disconnectCause != null) {
            result.notifyDisconnect(disconnectCause);
        }
        result.getAttributes().put(ATTRIBUTE_HEADERS, requestHeaders);
        result.getAttributes().put(ATTRIBUTE_VERSION, kind.version());

        if (confidential) {
            List<Certificate> certificates = getCertificates();
            if (!certificates.isEmpty()) {
                result.getClientInfo().setCertificates(certificates);
            }

            String cipherSuite = getCipherSuite();
            if (cipherSuite != null) {
                result.getClientInfo().setCipherSuite(cipherSuite);
                Integer keySize = SslUtils.extractKeySize(cipherSuite);
                if (keySize != null) {
                    result.getAttributes().put(ATTRIBUTE_HTTPS_KEY_SIZE, keySize);
                }
            }

            String sslSessionId = getSslSessionId();
            if (sslSessionId != null) {
                result.getAttributes().put(ATTRIBUTE_HTTPS_SSL_SESSION_ID, sslSessionId);
            }

            String serverName = getServerName();
            if (serverName != null) {
                result.getAttributes().put(ATTRIBUTE_HTTPS_SERVER_NAME, serverName);
            }
        }

        return result;
    }

    synchronized void onDisconnect(Throwable cause) {
        if (!responseDelivered && disconnectCause == null) {
            disconnectCause = cause;
            if (restletRequest != null) {
                restletRequest.notifyDisconnect(cause);
            }
        }
    }

    /**
     * Creates the Restlet response of this exchange.
     *
     * @param request The Restlet request.
     * @return The Restlet response.
     */
    Response toResponse(NettyRequest request) {
        Response result = new Response(request);
        InetSocketAddress local = getLocalAddress();
        if (local != null) {
            result.getServerInfo().setAddress(local.getAddress().getHostAddress());
            result.getServerInfo().setPort(local.getPort());
        }
        result.getServerInfo().setAgent(Engine.VERSION_HEADER);
        return result;
    }

    /** The channel of the call: the connection for HTTP/1.1, the stream for HTTP/2 and HTTP/3. */
    Channel getChannel() {
        return channel;
    }

    /** The request method name. */
    String getMethod() {
        return request.method().name();
    }

    /** The request target, "/" when empty. */
    String getRequestUri() {
        String uri = request.uri();
        if (uri == null || uri.isEmpty() || "/".equals(uri)) {
            String path = request.headers().get(":path");
            if (path != null && !path.isEmpty()) {
                uri = path;
            }
        }
        return (uri == null || uri.isEmpty()) ? "/" : uri;
    }

    /** The request headers. */
    Series<Header> getRequestHeaders() {
        return requestHeaders;
    }

    /** The trailing headers received with the request entity. */
    Series<Header> getRequestTrailers() {
        return requestTrailers;
    }

    /** Copies the request trailing headers before the body stream is ended. */
    void setRequestTrailers(HttpHeaders trailers) {
        for (Map.Entry<String, String> trailer : trailers) {
            String name =
                    kind.isStream() ? trailer.getKey().toLowerCase(Locale.ROOT) : trailer.getKey();
            requestTrailers.add(name, trailer.getValue());
        }
    }

    /** The exact protocol (HTTP or HTTPS). */
    Protocol getProtocol() {
        return confidential ? Protocol.HTTPS : Protocol.HTTP;
    }

    /** The protocol version as reported to the application (for example "1.1" or "2.0"). */
    String getVersion() {
        String version =
                kind == StreamKind.HTTP1 ? request.protocolVersion().text() : kind.version();
        int slash = version.lastIndexOf('/');
        return (slash >= 0 && slash + 1 < version.length())
                ? version.substring(slash + 1)
                : version;
    }

    /** The remote address, or null. */
    InetSocketAddress getRemoteAddress() {
        SocketAddress address =
                (kind == StreamKind.HTTP3)
                        ? Http3Support.remoteSocketAddress(connection)
                        : connection.remoteAddress();
        return (address instanceof InetSocketAddress inet) ? inet : null;
    }

    /** The local address, or null. */
    InetSocketAddress getLocalAddress() {
        SocketAddress address =
                (kind == StreamKind.HTTP3)
                        ? Http3Support.localSocketAddress(connection)
                        : connection.localAddress();
        return (address instanceof InetSocketAddress inet) ? inet : null;
    }

    /**
     * Returns the request entity, if the request declares a length, a chunked transfer coding, or a
     * connection close (in which case the stream is peeked to detect a body).
     *
     * @return The request entity.
     */
    Representation getRequestEntity() {
        long contentLength = HeaderUtils.getContentLength(requestHeaders);
        boolean chunked = HeaderUtils.isChunkedEncoding(requestHeaders);
        boolean connectionClosed = HeaderUtils.isConnectionClose(requestHeaders);
        Representation result = null;

        if ((contentLength != Representation.UNKNOWN_SIZE && contentLength != 0) || chunked) {
            result = new InputRepresentation(requestBody, null, contentLength);
        } else if (connectionClosed) {
            InputStream stream = peek(requestBody);
            if (stream != null) {
                result = new InputRepresentation(stream, null, contentLength);
            }
        }

        if (result == null) {
            result = new EmptyRepresentation();
        }
        return HeaderUtils.extractEntityHeaders(requestHeaders, result);
    }

    /** Returns a stream equivalent to the given one, or null if it is empty. */
    private InputStream peek(InputStream stream) {
        PushbackInputStream result = new PushbackInputStream(stream);
        try {
            int next = result.read();
            if (next != -1) {
                result.unread(next);
                return result;
            }
        } catch (IOException e) {
            getLogger().log(Level.FINE, "Unable to read the request entity", e);
        }
        return null;
    }

    // ------------------------------------------------------------------ response side

    /**
     * Commits the Restlet response: adds the response headers and sends the head and the entity.
     *
     * @param response The Restlet response.
     */
    void commit(Response response) {
        if (response.getAttributes().get(NettyConnectionUpgrade.ATTRIBUTE)
                        instanceof NettyConnectionUpgrade upgrade
                && Status.INFO_SWITCHING_PROTOCOL.equals(response.getStatus())) {
            if (kind == StreamKind.HTTP1) {
                upgrade(response, upgrade);
                return;
            }
            response.setStatus(
                    Status.SERVER_ERROR_NOT_IMPLEMENTED,
                    "Protocol upgrades are only supported over HTTP/1.1");
            response.setEntity(null);
        }

        try {
            responseTrailers = response.getTrailers();
            if (isEventStream(response.getEntity())) {
                if (helper.tryAcquireEventStream()) {
                    eventStreamPermit = true;
                    channel.attr(NettyServerHandler.EVENT_STREAM_ACTIVE).set(true);
                } else {
                    response.setStatus(Status.SERVER_ERROR_SERVICE_UNAVAILABLE);
                    response.setEntity(null);
                }
            }
            prepareEntity(response);
            addResponseHeaders(response);
            sendResponse(response);
        } catch (IOException | RuntimeException e) {
            handleException(response, e);
        } finally {
            // Delivery is reported by the terminal write itself, before the peer can see it.
            notifySent(response, complete(f -> response.notifyDelivered(deliveryFailure(f))));
        }
    }

    /**
     * Reports the delivery of the response once its terminal write is done, then invokes its
     * "onSent" callback, never on the event loop: in the calling thread if the write is already
     * done, else in a virtual thread. If the write failed, the response status is first set to
     * {@link Status#CONNECTOR_ERROR_COMMUNICATION} with the cause, since the response wasn't
     * delivered.
     *
     * @param response The response.
     * @param delivery The terminal write.
     */
    private void notifySent(Response response, ChannelFuture delivery) {
        Uniform onSent = response.getOnSent();
        if (onSent == null) {
            return;
        }
        if (delivery.isDone() && !channel.eventLoop().inEventLoop()) {
            // Done doesn't mean its listeners ran: the delivery is reported first, once.
            Throwable failure = deliveryFailure(delivery);
            response.notifyDelivered(failure);
            sent(onSent, response, failure);
        } else {
            // The thread local variables of the call are captured here, on its worker.
            var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
            Runnable task = Engine.withLocalVariables(() -> sent(onSent, response, failure.get()));
            delivery.addListener(
                    f -> {
                        failure.set(deliveryFailure(f));
                        Thread.ofVirtual().name("restlet-response-sent").start(task);
                    });
        }
    }

    /** Returns the failure of the body or terminal write, or null if the response was sent. */
    private Throwable deliveryFailure(io.netty.util.concurrent.Future<?> delivery) {
        Throwable failure = bodyFailure;
        if (failure == null && !delivery.isSuccess()) {
            failure = delivery.cause();
        }
        return failure;
    }

    private static void sent(Uniform onSent, Response response, Throwable failure) {
        if (failure != null) {
            response.setStatus(new Status(Status.CONNECTOR_ERROR_COMMUNICATION, failure));
        }
        onSent.handle(response.getRequest(), response);
    }

    /**
     * Writes the headers of the {@link HeaderConstants#ATTRIBUTE_RAW_RESPONSE_HEADERS} attribute,
     * each name replacing the values produced from the Restlet API.
     */
    private void addRawHeaders(Response response) {
        if (!(response.getAttributes().get(HeaderConstants.ATTRIBUTE_RAW_RESPONSE_HEADERS)
                instanceof Series<?> raw)) {
            return;
        }
        Set<String> replaced = new java.util.HashSet<>();
        for (Object item : raw) {
            if (item instanceof Header header) {
                String name = header.getName().toLowerCase(Locale.ROOT);
                if (!FRAMING_HEADERS.contains(name)) {
                    if (replaced.add(name)) {
                        responseHeaders.removeAll(header.getName(), true);
                    }
                    responseHeaders.add(header.getName(), header.getValue());
                }
            }
        }
    }

    /**
     * Hands the HTTP/1.1 connection over to a protocol upgrade instead of writing the response.
     *
     * @param response The "101 Switching Protocols" response.
     * @param upgrade The connection upgrade.
     */
    private void upgrade(Response response, NettyConnectionUpgrade upgrade) {
        if (!claimHead()) {
            // The connector already answered the request: the connection isn't handed over.
            releaseQuietly(response.getEntity());
            notifySent(response, complete(f -> response.notifyDelivered(deliveryFailure(f))));
            return;
        }
        completed = true;
        markResponseDelivered();
        requestBody.close();
        try {
            ChannelPipeline pipeline = channel.pipeline();
            for (Class<? extends ChannelHandler> type :
                    List.of(
                            HttpServerKeepAliveHandler.class,
                            HttpServerUpgradeHandler.class,
                            NettyServerHandler.class)) {
                if (pipeline.get(type) != null) {
                    pipeline.remove(type);
                }
            }
            upgrade.upgrade(new NettyUpgradeContext(channel, request, confidential, helper));
        } catch (Exception | LinkageError e) {
            getLogger().log(Level.WARNING, "Unable to upgrade the connection", e);
            channel.close();
        } finally {
            if (response.getOnSent() != null) {
                response.getOnSent().handle(response.getRequest(), response);
            }
        }
    }

    private static boolean isEventStream(Representation entity) {
        return entity != null
                && entity.getMediaType() != null
                && MediaType.TEXT_EVENT_STREAM.includes(entity.getMediaType());
    }

    /** Adds the entity headers and drops the entity when the status or method forbids it. */
    private void prepareEntity(Response response) {
        Status status = response.getStatus();
        Method method = response.getRequest().getMethod();

        if (Status.REDIRECTION_NOT_MODIFIED.equals(status)) {
            prepareNotModifiedEntity(response);
        } else if (Method.HEAD.equals(method)) {
            HeaderUtils.addEntityHeaders(response.getEntity(), responseHeaders);
            response.setEntity(null);
        } else if (Method.GET.equals(method)
                && Status.SUCCESS_OK.equals(status)
                && !response.isEntityAvailable()) {
            HeaderUtils.addEntityHeaders(response.getEntity(), responseHeaders);
            getLogger()
                    .log(
                            Level.WARNING,
                            "A response with a 200 (Ok) status should have an entity. Make sure"
                                    + " that resource \"{0}\" returns one or sets the status to"
                                    + " 204 (No content).",
                            response.getRequest().getResourceRef());
        } else if (Status.SUCCESS_NO_CONTENT.equals(status)) {
            HeaderUtils.addEntityHeaders(response.getEntity(), responseHeaders);
            dropEntity(response, Level.FINE, "204 (No content)");
        } else if (Status.SUCCESS_RESET_CONTENT.equals(status)) {
            dropEntity(response, Level.WARNING, "205 (Reset content)");
        } else if (status.isInformational()) {
            dropEntity(response, Level.WARNING, "informational (1xx)");
        } else {
            HeaderUtils.addEntityHeaders(response.getEntity(), responseHeaders);
            if (!response.isEntityAvailable()) {
                if (response.getEntity() != null && response.getEntity().getSize() != 0) {
                    getLogger()
                            .log(
                                    Level.WARNING,
                                    "A response with an unavailable and potentially non empty"
                                            + " entity was returned. Ignoring the entity for"
                                            + " resource \"{0}\".",
                                    response.getRequest().getResourceRef());
                }
                response.setEntity(null);
            }
        }
    }

    /**
     * Adds the entity headers of a 304 response and drops the entity. This is also done for a HEAD
     * request: RFC 9110 section 15.4.5, a 304 carries the validators and caching headers only,
     * whatever the method.
     */
    private void prepareNotModifiedEntity(Response response) {
        if (response.getEntity() != null) {
            HeaderUtils.addNotModifiedEntityHeaders(response.getEntity(), responseHeaders);
            response.setEntity(null);
        }
    }

    private void dropEntity(Response response, Level level, String status) {
        if (response.isEntityAvailable()) {
            getLogger()
                    .log(
                            level,
                            "Responses with a {0} status can''t have an entity. Ignoring the"
                                    + " entity for resource \"{1}\".",
                            new Object[] {status, response.getRequest().getResourceRef()});
        }
        response.setEntity(null);
    }

    private void addResponseHeaders(Response response) {
        try {
            HeaderUtils.addGeneralHeaders(response, responseHeaders);
            HeaderUtils.addResponseHeaders(response, responseHeaders);
            addRawHeaders(response);
            if (response.getStatus() != null) {
                setStatus(response.getStatus().getCode(), response.getStatus().getReasonPhrase());
            }
        } catch (RuntimeException e) {
            getLogger().log(Level.WARNING, "Unable to add the response headers", e);
            setStatus(
                    Status.SERVER_ERROR_INTERNAL.getCode(),
                    Status.SERVER_ERROR_INTERNAL.getReasonPhrase());
        }
    }

    private void setStatus(int code, String reason) {
        this.statusCode = code;
        this.reasonPhrase = reason;
    }

    private void handleException(Response response, Exception exception) {
        if (abandoned) {
            // The connector already answered the request, and logged it.
            bodyFailure = exception;
        } else if (isConnectionBroken(exception)) {
            bodyFailure = exception;
            getLogger()
                    .log(
                            Level.INFO,
                            "The connection was broken. It was probably closed by the client."
                                    + " Reason: {0}",
                            exception.getMessage());
        } else if (!responseHeadWritten) {
            getLogger()
                    .log(
                            Level.SEVERE,
                            "An exception occurred writing the response entity",
                            exception);
            setStatus(
                    Status.SERVER_ERROR_INTERNAL.getCode(),
                    "An exception occurred writing the response entity");
            releaseQuietly(response.getEntity());
            response.setEntity(null);
            try {
                sendResponse(response);
            } catch (IOException ioe) {
                getLogger().log(Level.WARNING, "Unable to send the error response", ioe);
            }
        } else {
            // The head is already on the wire: the response can only be cut short.
            getLogger()
                    .log(
                            Level.SEVERE,
                            "An exception occurred writing the response entity",
                            exception);
            abort();
        }
    }

    /**
     * Sends the response head and entity.
     *
     * @param response The Restlet response.
     * @throws IOException If the response could not be written.
     */
    private void sendResponse(Response response) throws IOException {
        if (!channel.isActive()) {
            // Nothing will be written: release the entity, which may wrap another connection's
            // stream.
            releaseQuietly(response.getEntity());
            throw new IOException("Connection closed by peer");
        }

        Representation entity = response.getEntity();
        ConnectorService connectorService = ConnectorHelper.getConnectorService();
        if (connectorService != null) {
            connectorService.beforeSend(entity);
        }

        try {
            writeHead(entity == null);
            if (abandoned) {
                throw new IOException(ABANDONED);
            }
            if (entity != null) {
                OutputStream out = getResponseEntityStream();
                entity.write(out);
                out.flush();
                out.close();
            }
        } finally {
            if (entity != null) {
                entity.release();
            }
            if (connectorService != null) {
                connectorService.afterSend(entity);
            }
        }
    }

    private void releaseQuietly(Representation entity) {
        if (entity != null) {
            try {
                entity.release();
            } catch (RuntimeException e) {
                getLogger().log(Level.FINE, "Unable to release the response entity", e);
            }
        }
    }

    private OutputStream getResponseEntityStream() {
        if (responseBody == null) {
            responseBody =
                    new ChannelOutputStream(
                            channel,
                            DefaultHttpContent::new,
                            helper.getHttpOutputBufferSize(),
                            helper.getConnectorIdleTimeout());
        }
        return responseBody;
    }

    /**
     * Writes the response head. Must be called once, before any body byte.
     *
     * @param emptyBody True if no body follows.
     */
    private void writeHead(boolean emptyBody) {
        if (!claimHead()) {
            return;
        }

        int code = statusCode;
        responseEndedWithHead = kind.isStream() && emptyBody && responseTrailers.isEmpty();
        HttpResponse head = newResponseHead(code, responseEndedWithHead);
        boolean bodyAllowed =
                code != 204 && code != 304 && code >= 200 && !"HEAD".equals(getMethod());
        boolean hasTrailers = bodyAllowed && !responseTrailers.isEmpty();
        // Streams can carry trailers added after the head was written.
        responseTrailersEnabled = hasTrailers || (kind.isStream() && bodyAllowed);

        if (kind.isStream()) {
            // Connection-specific headers are forbidden in HTTP/2 and HTTP/3.
            head.headers().remove(HttpHeaderNames.CONNECTION);
            head.headers().remove(HttpHeaderNames.TRANSFER_ENCODING);
            head.headers().remove("Keep-Alive");
        } else {
            setHttp1Framing(head, emptyBody, hasTrailers, bodyAllowed);
        }

        ChannelFuture future = channel.write(head);
        if (responseEndedWithHead) {
            responseEndFuture = future;
        }
    }

    /** Creates the response head with the status and the response headers. */
    private HttpResponse newResponseHead(int code, boolean endWithHead) {
        String reason = reasonPhrase;
        HttpResponseStatus status =
                (reason != null && !reason.isEmpty())
                        ? new HttpResponseStatus(code, reason)
                        : HttpResponseStatus.valueOf(code);
        HttpResponse head =
                endWithHead
                        ? new DefaultFullHttpResponse(
                                HttpVersion.HTTP_1_1, status, Unpooled.EMPTY_BUFFER)
                        : new DefaultHttpResponse(HttpVersion.HTTP_1_1, status);

        for (Header header : responseHeaders) {
            String name =
                    kind.isStream() ? header.getName().toLowerCase(Locale.ROOT) : header.getName();
            head.headers().add(name, header.getValue());
        }

        if (altSvc != null && !head.headers().contains("Alt-Svc")) {
            head.headers().set(kind.isStream() ? "alt-svc" : "Alt-Svc", altSvc);
        }
        return head;
    }

    /** Sets the HTTP/1.1 message framing and connection headers of the response head. */
    private void setHttp1Framing(
            HttpResponse head, boolean emptyBody, boolean hasTrailers, boolean bodyAllowed) {
        HttpHeaders headers = head.headers();
        if (hasTrailers) {
            headers.remove(HttpHeaderNames.CONTENT_LENGTH);
            HttpUtil.setTransferEncodingChunked(head, true);
            setTrailerNames(headers, responseTrailers);
        } else if (!headers.contains(HttpHeaderNames.CONTENT_LENGTH)) {
            if (!emptyBody) {
                headers.set(HttpHeaderNames.TRANSFER_ENCODING, HttpHeaderValues.CHUNKED);
            } else if (bodyAllowed) {
                headers.set(HttpHeaderNames.CONTENT_LENGTH, 0);
            }
        }
        if (!HttpUtil.isKeepAlive(request) || !isRequestBodyDiscardable()) {
            headers.set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
        }
        keepAliveAnnounced = HttpUtil.isKeepAlive(head);
    }

    /**
     * Indicates whether the rest of the HTTP/1.1 request body, if left unread by the application,
     * can be discarded without closing the connection. It can when it was fully received, or when
     * its declared length leaves at most {@link #MAX_DISCARDED_BYTES} bytes to receive. A chunked
     * body still in transit has an unknown length, so the connection must then be closed.
     *
     * <p>This is decided when the response head is written, so that a connection which can't be
     * reused is announced with a "Connection: close" header instead of being closed without notice
     * after the response.
     *
     * @return True if the rest of the request body can be discarded.
     */
    private boolean isRequestBodyDiscardable() {
        if (requestBody.isFullyReceived()) {
            return true;
        }
        if (HttpUtil.isTransferEncodingChunked(request)) {
            return false;
        }
        long length = HttpUtil.getContentLength(request, -1L);
        return length >= 0 && length - requestBody.getReceivedBytes() <= MAX_DISCARDED_BYTES;
    }

    /**
     * Completes the exchange: ends the response and frees the connection for the next request.
     *
     * @return The terminal write of the response, failed if the connection is closed.
     */
    ChannelFuture complete() {
        return complete(null);
    }

    /**
     * Completes the exchange: ends the response and frees the connection for the next request.
     *
     * @param delivery A listener of the terminal write, added before it is submitted, or null.
     * @return The terminal write of the response, failed if the connection is closed.
     */
    ChannelFuture complete(ChannelFutureListener delivery) {
        if (completed) {
            return listen(channel.newSucceededFuture(), delivery);
        }
        completed = true;

        try {
            try {
                if (!responseHeadWritten) {
                    writeHead(true);
                }
                if (responseBody != null) {
                    responseBody.close();
                }
            } catch (IOException e) {
                getLogger().log(Level.FINE, "Unable to complete the response: {0}", e.getMessage());
            }

            if (abandoned) {
                requestBody.close();
                return listen(channel.newFailedFuture(new IOException(ABANDONED)), delivery);
            }
            if (!channel.isActive()) {
                requestBody.close();
                return listen(channel.newFailedFuture(new ClosedChannelException()), delivery);
            }
            if (!kind.isStream() && !keepAliveAnnounced && !requestBody.isFullyReceived()) {
                // The connection closes after the response while the request body is still
                // arriving: closing at once could make the client lose the response (#1882).
                LingeringClose.arm(channel);
            }
            if (responseEndedWithHead) {
                listen(trackDelivery(responseEndFuture), delivery);
                channel.flush();
                resetIfRequestUnfinished(responseEndFuture);
                requestBody.close();
                return responseEndFuture;
            }

            // The response head announced whether the connection persists. If so, the unread
            // request body is discarded: it is either already received or bounded.
            boolean keepAlive = !kind.isStream() && keepAliveAnnounced;
            LastHttpContent lastContent = LastHttpContent.EMPTY_LAST_CONTENT;
            if (responseTrailersEnabled) {
                DefaultLastHttpContent withTrailers =
                        new DefaultLastHttpContent(Unpooled.EMPTY_BUFFER);
                copyHeaders(responseTrailers, withTrailers.trailingHeaders(), kind.isStream());
                lastContent = withTrailers;
            }
            ChannelPromise future = channel.newPromise();
            listen(trackDelivery(future), delivery);
            channel.writeAndFlush(lastContent, future);
            resetIfRequestUnfinished(future);
            if (keepAlive) {
                requestBody.discard();
            } else {
                requestBody.close();
            }

            if (!kind.isStream()) {
                completeHttp1(future, keepAlive);
            }
            return future;
        } finally {
            if (eventStreamPermit) {
                channel.attr(NettyServerHandler.EVENT_STREAM_ACTIVE).set(false);
                helper.releaseEventStream();
                eventStreamPermit = false;
            }
        }
    }

    /**
     * Resets an HTTP/2 stream with NO_ERROR once its complete response is written, if the request
     * body is still arriving (RFC 9113, section 8.1). The client then stops sending it, and the
     * stream is closed, which returns the unread request data to the connection's flow-control
     * window: left half-closed, the stream would hold that window, and the connection's next
     * requests could not send their bodies. The reset waits for the terminal write, so that it
     * can't cut off response data still held by flow control.
     *
     * <p>An HTTP/3 stream stops reading the request instead, which asks the client to stop sending
     * it with H3_NO_ERROR (RFC 9114, section 4.1.2): a stream whose request is never read to its
     * end would never close, and would hold one of the streams that the client may open on the
     * connection (#1824).
     *
     * @param end The terminal write of the response.
     */
    private void resetIfRequestUnfinished(ChannelFuture end) {
        if ((kind != StreamKind.HTTP2 && kind != StreamKind.HTTP3)
                || requestBody.isFullyReceived()) {
            return;
        }
        end.addListener(
                f -> {
                    if (f.isSuccess() && !requestBody.isFullyReceived() && channel.isActive()) {
                        if (kind == StreamKind.HTTP2) {
                            channel.writeAndFlush(new DefaultHttp2ResetFrame(Http2Error.NO_ERROR));
                        } else {
                            Http3Support.stopReading(channel);
                        }
                    }
                });
    }

    /**
     * Reports a failed terminal response write as a disconnect, and stops reporting disconnects
     * once it is flushed.
     *
     * @param future The terminal write.
     * @return The terminal write.
     */
    private ChannelFuture trackDelivery(ChannelFuture future) {
        future.addListener(
                f -> {
                    if (f.isSuccess()) {
                        markResponseDelivered();
                    } else {
                        onDisconnect(f.cause());
                    }
                });
        return future;
    }

    private static ChannelFuture listen(ChannelFuture future, ChannelFutureListener listener) {
        return listener == null ? future : future.addListener(listener);
    }

    private synchronized void markResponseDelivered() {
        responseDelivered = true;
    }

    /**
     * Claims the writing of the response head, once.
     *
     * @return True if the caller must write the head, false if it was already claimed.
     */
    private synchronized boolean claimHead() {
        if (responseHeadWritten) {
            return false;
        }
        responseHeadWritten = true;
        return true;
    }

    /**
     * Answers the HTTP/1.1 request with a 500 (Internal Server Error) status and closes the
     * connection, unless the response head was already written or the request body wasn't fully
     * received: the response is then already under way, or the idle connection may be the client's
     * doing (a stalled upload can't be told from a body the call left unread). Called on the event
     * loop when the connection stayed idle for the connector idle timeout while the call was
     * running: the response the call may produce later is dropped, and its delivery reported as
     * failed.
     *
     * @return True if the request was answered, false if the caller must close the connection.
     */
    boolean answerUnresponsive() {
        if (!requestBody.isFullyReceived()) {
            return false;
        }
        synchronized (this) {
            if (!claimHead()) {
                return false;
            }
            abandoned = true;
        }
        DefaultFullHttpResponse response =
                new DefaultFullHttpResponse(
                        HttpVersion.HTTP_1_1, HttpResponseStatus.INTERNAL_SERVER_ERROR);
        response.headers().set(HttpHeaderNames.CONTENT_LENGTH, 0);
        response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
        channel.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE);
        return true;
    }

    private void completeHttp1(ChannelFuture future, boolean keepAlive) {
        if (!keepAlive) {
            future.addListener(ChannelFutureListener.CLOSE);
            return;
        }
        future.addListener(
                f -> {
                    if (!f.isSuccess()) {
                        channel.close();
                        return;
                    }
                    var context = channel.pipeline().context(NettyServerHandler.class);
                    if (context != null
                            && context.handler() instanceof NettyServerHandler handler) {
                        handler.responseComplete(context, this);
                    }
                });
    }

    static void setTrailerNames(
            io.netty.handler.codec.http.HttpHeaders headers, Series<Header> trailers) {
        String names =
                trailers.stream()
                        .map(Header::getName)
                        .distinct()
                        .collect(java.util.stream.Collectors.joining(", "));
        headers.set("Trailer", names);
    }

    private static void copyHeaders(
            Series<Header> source,
            io.netty.handler.codec.http.HttpHeaders target,
            boolean lowerCaseNames) {
        for (Header header : source) {
            String name =
                    lowerCaseNames ? header.getName().toLowerCase(Locale.ROOT) : header.getName();
            target.add(name, header.getValue());
        }
    }

    /**
     * Aborts the exchange: resets its stream for HTTP/2 and HTTP/3, leaving the other streams of
     * the connection, or closes the HTTP/1.1 connection.
     *
     * @return True.
     */
    boolean abort() {
        channel.close();
        return true;
    }

    /**
     * Flushes the response head, and the buffered response body if any.
     *
     * @throws IOException If the flush fails.
     */
    void flushBuffers() throws IOException {
        if (responseBody != null) {
            responseBody.flush();
        } else {
            channel.flush();
        }
    }

    /**
     * Indicates whether the given failure is caused by a broken connection.
     *
     * @param exception The failure.
     * @return True if the failure is caused by a broken connection.
     */
    boolean isConnectionBroken(Throwable exception) {
        return (exception instanceof ClosedChannelException)
                || !channel.isActive()
                || isBroken(exception);
    }

    private static boolean isBroken(Throwable exception) {
        for (Throwable t = exception; t != null; t = t.getCause()) {
            String message = t.getMessage();
            if ((t instanceof IOException
                            && t.getClass().getName().endsWith("ClientAbortException"))
                    || (message != null
                            && (message.contains("Broken pipe")
                                    || message.contains("Connection reset")))) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ TLS

    private SSLSession sslSession() {
        if (kind == StreamKind.HTTP3) {
            return Http3Support.sslSession(connection);
        }
        SslHandler ssl = connection.pipeline().get(SslHandler.class);
        return (ssl != null) ? ssl.engine().getSession() : null;
    }

    private List<Certificate> getCertificates() {
        SSLSession session = sslSession();
        if (session != null) {
            try {
                return Arrays.asList(session.getPeerCertificates());
            } catch (SSLPeerUnverifiedException _) {
                return List.of();
            }
        }
        return List.of();
    }

    private String getCipherSuite() {
        SSLSession session = sslSession();
        return (session != null) ? session.getCipherSuite() : null;
    }

    private String getServerName() {
        return (kind == StreamKind.HTTP3)
                ? Http3Support.serverName(connection)
                : ServerNames.requested(connection);
    }

    private String getSslSessionId() {
        SSLSession session = sslSession();
        byte[] id = (session != null) ? session.getId() : null;
        return (id != null && id.length > 0) ? HexFormat.of().formatHex(id) : null;
    }
}
