/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.client.McpAsyncClient;
import io.modelcontextprotocol.modern.client.McpAsyncElicitationHandler;
import io.modelcontextprotocol.modern.client.McpClient;
import io.modelcontextprotocol.modern.client.McpTimeoutException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.restlet.Client;
import org.restlet.Request;
import org.restlet.ext.mcp.internal.McpClientRefusedException;
import org.restlet.ext.mcp.internal.McpEras;
import org.restlet.ext.mcp.internal.McpHttpStatusException;
import org.restlet.ext.mcp.internal.McpLegacyEdge;
import org.restlet.ext.mcp.internal.McpModernHttpTransport;
import org.restlet.ext.mcp.internal.McpModernStdioTransport;
import org.restlet.ext.mcp.internal.McpServerErrorException;
import org.restlet.ext.mcp.internal.McpStdioChannel;
import reactor.core.Exceptions;
import reactor.core.publisher.Mono;
import reactor.util.context.Context;
import reactor.util.context.ContextView;

/**
 * Lifecycle facade of an MCP client, on the SDK's {@code 2026-07-28} types. Borrowed Restlet
 * connectors are never stopped.
 *
 * <p>By default it speaks a legacy revision through the SDK's client, behind a legacy edge: its
 * {@code initialize} offers {@link McpProtocol#VERSION}, and accepts any other of {@link
 * McpProtocol#LEGACY_VERSIONS} that the server answers with, as the version negotiation of MCP
 * specifies, so it reaches a server speaking an earlier revision only, without a probe. Over HTTP,
 * it speaks the Streamable HTTP transport only: a {@code 2024-11-05} server on the HTTP+SSE
 * transport of that revision is not reached. JSON-RPC batches, which a {@code 2025-03-26} server
 * may send, are not read either: such a message fails the session over stdio, the exchange over
 * HTTP. A caller that needs exactly {@link McpProtocol#VERSION} checks {@link
 * #getNegotiatedVersion()} after {@link #start()}. With {@link #setProtocolVersion(String)} set to
 * {@link McpProtocol#MODERN_VERSION}, it speaks {@code 2026-07-28} instead, experimentally, over
 * HTTP or stdio: {@link #start()} discovers the server, and {@link #getModernClient()}, the SDK's
 * client over this adapter's connector or stream, makes the requests, the task-augmented ones
 * excepted, which {@link #getTasksClient()} makes, over HTTP only for now.
 *
 * <p>With {@link McpProtocol#AUTO}, also experimental, it speaks whichever era the server does, as
 * the 2026-07-28 revision specifies for a dual-era client. Over HTTP, {@link #start()} sends {@code
 * server/discover}, and tells the era by its answer:
 *
 * <ul>
 *   <li>a discovery result naming {@code 2026-07-28} selects the modern client;
 *   <li>a {@code 400}, {@code 404}, {@code 405}, {@code 406} or {@code 415} without a JSON-RPC
 *       response, as a server answers a method or a message shape it doesn't know, marks a legacy
 *       server, which gets an {@code initialize} handshake offering {@link
 *       McpProtocol#LEGACY_VERSIONS};
 *   <li>a JSON-RPC error, with a {@code 2xx} or one of those five statuses, marks a legacy server
 *       too, unless it is a header mismatch or a missing client capability error, which only a
 *       modern server sends, or an unsupported version error naming no legacy revision;
 *   <li>an unsupported version error naming a legacy revision marks a legacy server with any {@code
 *       4xx};
 *   <li>other failures are thrown without falling back: a {@code 5xx}, a timeout, or another {@code
 *       4xx}, with or without a JSON-RPC error. A {@code 401}, {@code 403}, {@code 407} or {@code
 *       429}, for instance, refuses the client or its credentials, or slows it down, whatever the
 *       era.
 * </ul>
 *
 * <p>The era found is remembered for the endpoint URI, for the life of the JVM: a later start skips
 * the probe, and probes again only if the server contradicts that era, with one of those five
 * {@code 4xx} or a JSON-RPC error that the other era would answer with, not with another {@code
 * 4xx}, a timeout or a {@code 5xx}. A start that fails remembers no new era, and one refused with
 * another {@code 4xx} forgets the era remembered, without probing: the next start probes again. A
 * started client keeps its era: requests are never replayed on the other one, so when a server
 * changes era, stop the client and start a new one.
 *
 * <p>Over stdio, whether its own stream or a {@code stdio:} connector's, {@link McpProtocol#AUTO}
 * probes the same way, within the request timeout, on the stream it then keeps using: a discovery
 * result naming {@code 2026-07-28}, or a recognized modern error, selects the modern client; an
 * unsupported version error offering a legacy revision, any other JSON-RPC error, or a timeout
 * selects the legacy one, whose {@code initialize} offers {@link McpProtocol#LEGACY_VERSIONS}. A
 * late answer to the probe is dropped. No era is remembered: the process at the other end of the
 * stream serves this client only, and is probed once per start.
 *
 * <p>With a legacy server, the client exposes little that 2026-07-28 deprecates or removes: it
 * never sets a logging level, and opens no listening {@code GET} stream. It declares no roots,
 * sampling or elicitation capability, and refuses the requests a server sends, a {@code ping}
 * excepted, unless asked to through {@link #setLegacyCapabilities(McpSchema.ClientCapabilities)}.
 * It keeps no session unless asked to, through {@link #setLegacySessions(boolean)} or {@link
 * #setLegacySessionId(String)}, which {@link #setLegacyResumedHandshake(McpLegacyHandshake)} lets
 * it resume without initializing again.
 *
 * <p>{@link #getNegotiatedVersion()} tells the revision in use. {@link #listTools(String)}, {@link
 * #listResources(String)}, {@link #listResourceTemplates(String)}, {@link #listPrompts(String)},
 * {@link #callTool(String, Map)}, {@link #readResource(String)} and {@link #getPrompt(String, Map)}
 * work in both eras, on the modern types; their overloads taking a Reactor context make the request
 * with it, which the handlers of the request then get. They fail the same way in both eras too: a
 * JSON-RPC error answering the request is thrown as an {@link
 * io.modelcontextprotocol.modern.McpException}, with the code, message and data the server sent,
 * and a request for a capability the server lacks fails with the {@code -32601} method not found
 * error a {@code 2026-07-28} server answers with, which a legacy client throws without asking the
 * server. The codes remain each revision's own, though: a resource not found, for instance, is a
 * {@code -32602} invalid params error in {@code 2026-07-28} and a {@code -32002} error in the
 * legacy revisions. Other failures, such as a timeout, are thrown as they are.
 */
public final class McpClientAdapter implements AutoCloseable {
    /** The default number of {@code input_required} rounds answered for one request. */
    public static final int DEFAULT_MAX_INPUT_ROUNDS = 8;

    /**
     * The {@code _meta} key of a URL elicitation request from a legacy server holding the server's
     * {@code elicitationId}, which the modern request has no field for. <b>Legacy only</b>: see
     * {@link #setUrlElicitation}.
     */
    public static final String LEGACY_ELICITATION_ID = "restlet.org/elicitationId";

    /**
     * JSON-RPC errors only a {@code 2026-07-28} server answers {@code server/discover} with. Keep
     * in step with the errors {@code McpModernHttpTransport} leaves to the SDK's client.
     */
    private static final Set<Integer> MODERN_ERRORS =
            Set.of(
                    McpSchema.ErrorCodes.HEADER_MISMATCH,
                    McpSchema.ErrorCodes.MISSING_REQUIRED_CLIENT_CAPABILITY);

    private final Client client;
    private final String target;
    private final org.restlet.util.StreamTransport stream;
    private Duration requestTimeout = Duration.ofSeconds(30);
    private int maxMessageBytes = McpProtocol.DEFAULT_MAX_MESSAGE_BYTES;
    private int maxConcurrentCalls = McpProtocol.DEFAULT_MAX_CONCURRENT_CALLS;
    private Consumer<Request> requestCustomizer = request -> {};
    private BiConsumer<Request, ContextView> callCustomizer = (request, context) -> {};
    private String protocolVersion = McpProtocol.VERSION;
    private McpAsyncElicitationHandler<McpSchema.ElicitFormRequest> formElicitation;
    private McpAsyncElicitationHandler<McpSchema.ElicitUrlRequest> urlElicitation;
    private int maxInputRounds = DEFAULT_MAX_INPUT_ROUNDS;
    private McpSchema.LoggingLevel logLevel;
    private Function<McpSchema.LoggingMessageParams, Mono<Void>> logHandler;
    private McpJsonMapper jsonMapper = McpJsonDefaults.getMapper();
    private boolean legacySessions;
    private String legacySessionId;
    private McpLegacyHandshake legacyResumedHandshake;
    private Predicate<McpLegacyRejection> legacySessionExpiry;
    private boolean legacyRetryOnExpiry = true;
    private McpSchema.ClientCapabilities legacyCapabilities = McpSchema.ClientCapabilities.NONE;
    private Supplier<Mono<McpSchema.ListRootsResult>> legacyRoots;
    private Function<McpSchema.CreateMessageRequest, Mono<McpSchema.CreateMessageResult>>
            legacySampling;
    private Consumer<String> legacyElicitationComplete;
    private McpStdioChannel ownChannel;
    private Modern modern;
    private McpLegacyEdge.Client legacy;
    private String negotiatedVersion;
    private boolean started;
    private boolean configured;

    public McpClientAdapter(Client client, String target) {
        this.client = Objects.requireNonNull(client, "client");
        this.target = Objects.requireNonNull(target, "target");
        stream = null;
    }

    /** Owns this stream transport's lifecycle; underlying borrowed streams remain borrowed. */
    public McpClientAdapter(org.restlet.util.StreamTransport stream) {
        this.stream = Objects.requireNonNull(stream, "stream");
        client = null;
        target = null;
    }

    private void requireConfigurable() {
        if (configured) {
            throw new IllegalStateException("MCP client is single-use and configuration is fixed");
        }
    }

    public synchronized void setRequestTimeout(Duration value) {
        requireConfigurable();
        if (value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException("Positive timeout required");
        }
        requestTimeout = Duration.ofNanos(value.toNanos());
    }

    public synchronized Duration getRequestTimeout() {
        return requestTimeout;
    }

    public synchronized void setMaxMessageBytes(int value) {
        requireConfigurable();
        if (value <= 0 || value == Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Positive finite limit required");
        }
        maxMessageBytes = value;
    }

    public synchronized int getMaxMessageBytes() {
        return maxMessageBytes;
    }

    public synchronized void setMaxConcurrentCalls(int value) {
        requireConfigurable();
        if (value <= 0) {
            throw new IllegalArgumentException("Positive call limit required");
        }
        maxConcurrentCalls = value;
    }

    public synchronized int getMaxConcurrentCalls() {
        return maxConcurrentCalls;
    }

    public synchronized void setRequestCustomizer(Consumer<Request> value) {
        requireConfigurable();
        requestCustomizer = Objects.requireNonNull(value);
    }

    public synchronized Consumer<Request> getRequestCustomizer() {
        return requestCustomizer;
    }

    /**
     * Sets what each request of a 2026-07-28 call over HTTP gets from the call itself, after the
     * {@linkplain #setRequestCustomizer(Consumer) request customizer}: the Reactor context the call
     * was subscribed with, so a caller passes per-call state, such as credentials rendered from the
     * call's parameters, with {@code contextWrite} on the call, as the customizer runs on a worker
     * thread of the transport. A legacy request is not given it.
     *
     * @param value The customizer, which gets the request and the context of its call.
     */
    public synchronized void setCallCustomizer(BiConsumer<Request, ContextView> value) {
        requireConfigurable();
        callCustomizer = Objects.requireNonNull(value);
    }

    public synchronized BiConsumer<Request, ContextView> getCallCustomizer() {
        return callCustomizer;
    }

    /**
     * Sets the MCP revision spoken: {@link McpProtocol#VERSION}, the default, through the SDK's
     * client, which also accepts an earlier revision of {@link McpProtocol#LEGACY_VERSIONS} that a
     * legacy server answers its {@code initialize} with, over stdio or Streamable HTTP (not the
     * HTTP+SSE transport of {@code 2024-11-05}), without the JSON-RPC batches of {@code
     * 2025-03-26}: a caller that needs exactly {@code 2025-11-25} checks {@link
     * #getNegotiatedVersion()}; {@link McpProtocol#MODERN_VERSION} through {@link
     * #getModernClient()}, over HTTP or stdio; or {@link McpProtocol#AUTO}, whichever the server
     * speaks. Experimental for {@code 2026-07-28} and {@code auto}.
     *
     * @param value The revision, or {@link McpProtocol#AUTO}.
     */
    public synchronized void setProtocolVersion(String value) {
        requireConfigurable();
        if (!McpProtocol.VERSION.equals(value)
                && !McpProtocol.MODERN_VERSION.equals(value)
                && !McpProtocol.AUTO.equals(value)) {
            throw new IllegalArgumentException("Unsupported MCP revision: " + value);
        }
        protocolVersion = value;
    }

    /**
     * The revision spoken with the server, once started: {@link McpProtocol#MODERN_VERSION}, or the
     * one negotiated by the last {@code initialize}, which a handshake after an expired legacy
     * session may change.
     *
     * @return The revision, or null before {@link #start()}.
     */
    public synchronized String getNegotiatedVersion() {
        if (!started) {
            return null;
        }
        return legacy != null ? legacy.negotiatedVersion() : negotiatedVersion;
    }

    public synchronized String getProtocolVersion() {
        return protocolVersion;
    }

    /**
     * Sets the JSON mapper of the {@link McpProtocol#MODERN_VERSION} client's messages, so that
     * they share the application's settings. The SDK's default, Jackson 3 based, otherwise.
     *
     * @param value The mapper.
     */
    public synchronized void setJsonMapper(McpJsonMapper value) {
        requireConfigurable();
        jsonMapper = Objects.requireNonNull(value, "jsonMapper");
    }

    public synchronized McpJsonMapper getJsonMapper() {
        return jsonMapper;
    }

    /**
     * Sets what answers the form elicitations of {@link McpProtocol#MODERN_VERSION} requests,
     * through {@code input_required} results, after which the request is retried. With a handler,
     * each request declares the form elicitation capability. A legacy server asks for input only if
     * {@link #setLegacyCapabilities(McpSchema.ClientCapabilities)} declares elicitation: the
     * handler then answers its form {@code elicitation/create} requests too.
     *
     * @param value The handler, or null for none.
     */
    public synchronized void setFormElicitation(
            McpAsyncElicitationHandler<McpSchema.ElicitFormRequest> value) {
        requireConfigurable();
        formElicitation = value;
    }

    public synchronized McpAsyncElicitationHandler<McpSchema.ElicitFormRequest>
            getFormElicitation() {
        return formElicitation;
    }

    /**
     * Sets what answers the URL elicitations of {@link McpProtocol#MODERN_VERSION} requests, as
     * {@link #setFormElicitation} does for forms, legacy servers included. The modern request has
     * no {@code elicitationId}: a legacy server's is kept in the request's {@code _meta}, under
     * {@link #LEGACY_ELICITATION_ID}, so that the server's {@code
     * notifications/elicitation/complete} can be matched with it, through {@link
     * #setLegacyElicitationComplete(Consumer)}. A legacy URL elicitation without an {@code
     * elicitationId}, or with a blank one, is refused with invalid params, without calling the
     * handler.
     *
     * @param value The handler, or null for none.
     */
    public synchronized void setUrlElicitation(
            McpAsyncElicitationHandler<McpSchema.ElicitUrlRequest> value) {
        requireConfigurable();
        urlElicitation = value;
    }

    public synchronized McpAsyncElicitationHandler<McpSchema.ElicitUrlRequest> getUrlElicitation() {
        return urlElicitation;
    }

    /**
     * Sets how many {@code input_required} rounds the elicitation handlers answer for one request,
     * {@value #DEFAULT_MAX_INPUT_ROUNDS} by default. Past it, the SDK's client fails the request,
     * and {@link McpTasksClient} returns the result or task as it is.
     *
     * @param value The number of rounds, one or more.
     */
    public synchronized void setMaxInputRounds(int value) {
        requireConfigurable();
        if (value <= 0) {
            throw new IllegalArgumentException("Input rounds must be positive");
        }
        maxInputRounds = value;
    }

    public synchronized int getMaxInputRounds() {
        return maxInputRounds;
    }

    /**
     * Sets the log level that each {@link McpProtocol#MODERN_VERSION} request asks the server for,
     * through {@code io.modelcontextprotocol/logLevel} in its {@code _meta}, unless the request
     * sets one itself. None by default: the server then sends no log messages. MCP 2026-07-28 marks
     * this per-request level as deprecated, but servers still honor it.
     *
     * <p><b>Over HTTP only</b>, as {@link #setLogHandler(Function)}. Legacy servers get no level:
     * the legacy edge never sets one.
     *
     * @param value The level, or null for none.
     */
    public synchronized void setLogLevel(McpSchema.LoggingLevel value) {
        requireConfigurable();
        logLevel = value;
    }

    public synchronized McpSchema.LoggingLevel getLogLevel() {
        return logLevel;
    }

    /**
     * Sets what receives the log messages ({@code notifications/message}) a server sends on the
     * stream of a {@link McpProtocol#MODERN_VERSION} request, before its response, which the SDK's
     * client would drop. The handler is called once per message, in order, and the request's result
     * waits for the {@link Mono} it returns. That {@link Mono} is subscribed with the request's
     * Reactor context, as the call customizer gets it, so the handler can tell which call a message
     * belongs to. A malformed message is skipped, and a handler that fails is logged: neither fails
     * the request. Requests of {@link #getTasksClient()} and {@link McpEventsClient} are covered
     * too.
     *
     * <p><b>Over HTTP only.</b> Over stdio, the SDK's transport drops a log message, which belongs
     * to no request, before this client sees it. Legacy servers send none: the legacy edge never
     * sets a level.
     *
     * @param value The handler, or null for none.
     * @see #setLogLevel(McpSchema.LoggingLevel)
     */
    public synchronized void setLogHandler(
            Function<McpSchema.LoggingMessageParams, Mono<Void>> value) {
        requireConfigurable();
        logHandler = value;
    }

    public synchronized Function<McpSchema.LoggingMessageParams, Mono<Void>> getLogHandler() {
        return logHandler;
    }

    /**
     * Keeps the {@code Mcp-Session-Id} a legacy server returns on {@code initialize}, off by
     * default: the id is then sent with each later request, the client initializes once more when
     * the session expires, and it deletes the session when it stops. The request that found the
     * expiry is sent once more on the new session, as {@link #setLegacyRetryOnExpiry(boolean)}
     * tells. Without it, a legacy server opening a session fails the handshake.
     *
     * <p><b>Legacy only.</b> MCP 2026-07-28 removed sessions: this property exists so the client
     * can reach legacy servers that require one, and goes away with the legacy edge. It has no
     * effect on modern servers. Even with a session, the client opens no listening {@code GET}
     * stream and does not resume with {@code Last-Event-ID}. It answers the requests the server
     * sends on a call's response stream only for the capabilities {@link
     * #setLegacyCapabilities(McpSchema.ClientCapabilities)} declares; the session stays the
     * adapter's, shared by its calls, and carries no caller's identity.
     *
     * @param value True to keep a legacy server's session.
     */
    public synchronized void setLegacySessions(boolean value) {
        requireConfigurable();
        legacySessions = value;
    }

    /**
     * Whether the session of a legacy server is kept.
     *
     * @return True if kept.
     * @see #setLegacySessions(boolean)
     */
    public synchronized boolean isLegacySessions() {
        return legacySessions;
    }

    /**
     * Sets a legacy server's {@code Mcp-Session-Id} the caller owns, such as one a proxy relays: it
     * is sent with each legacy request, from {@code initialize} on, but never replaced, never
     * deleted, and its expiry fails the request. {@link
     * #setLegacyResumedHandshake(McpLegacyHandshake)} resumes it instead, without {@code
     * initialize}.
     *
     * <p><b>Legacy only</b>, with the same limits as {@link #setLegacySessions(boolean)}: MCP
     * 2026-07-28 removed sessions, and this property goes away with the legacy edge. It has no
     * effect on modern servers.
     *
     * @param value The session id, or null for none.
     */
    public synchronized void setLegacySessionId(String value) {
        requireConfigurable();
        legacySessionId = value;
    }

    /**
     * The {@code Mcp-Session-Id} sent to a legacy server: once started, the one in use, either the
     * caller's or the server's; before, the one the caller set. <b>Legacy only</b>: see {@link
     * #setLegacySessions(boolean)}.
     *
     * @return The session id, or null.
     */
    public synchronized String getLegacySessionId() {
        return legacy != null ? legacy.sessionId() : legacySessionId;
    }

    /**
     * Resumes the session of {@link #setLegacySessionId(String)}, which an earlier client opened,
     * without initializing again: this is what that client's {@code initialize} negotiated, as its
     * {@link #getLegacyHandshake()} told. A strict legacy server refuses a second {@code
     * initialize} on a session. The client sends neither {@code initialize} nor {@code
     * notifications/initialized}, speaks the revision given, and refuses the requests the
     * capabilities given don't allow, as after a handshake. Off by default.
     *
     * <p>Once the server answers a request on that session with a {@code 404}, as for an expired
     * session, or with a failure {@link #setLegacySessionExpiry(Predicate)} matches, the client
     * initializes again without the session id, as {@link #setLegacySessions(boolean)} does, and
     * sends that request once more, unless {@link #setLegacyRetryOnExpiry(boolean)} turned that
     * off, in which case it fails; the session the server then opens is kept, for the caller to
     * read from {@link #getLegacySessionId()} and {@link #getLegacyHandshake()} before the client
     * stops. Unlike {@link #setLegacySessions(boolean)}, neither session is deleted when the client
     * stops: the caller keeps them to resume.
     *
     * <p><b>Legacy only</b>, over HTTP only, with the same limits as {@link
     * #setLegacySessions(boolean)}: MCP 2026-07-28 removed sessions, and this property goes away
     * with the legacy edge. It has no effect on modern servers.
     *
     * @param value What the session's {@code initialize} negotiated, or null to send {@code
     *     initialize} on it.
     */
    public synchronized void setLegacyResumedHandshake(McpLegacyHandshake value) {
        requireConfigurable();
        legacyResumedHandshake = value;
    }

    /**
     * What the legacy session is resumed with, if anything.
     *
     * @return The handshake, or null.
     * @see #setLegacyResumedHandshake(McpLegacyHandshake)
     */
    public synchronized McpLegacyHandshake getLegacyResumedHandshake() {
        return legacyResumedHandshake;
    }

    /**
     * Tells which failures of a legacy server, other than the {@code 404} of the 2025-03-26
     * Streamable HTTP transport, report that the session sent was unknown or expired, none by
     * default. Some servers answer so with a {@code 400} and a JSON-RPC error naming the session,
     * or with a {@code 401} or {@code 403}. The predicate gets the HTTP error status, {@code 4xx}
     * or {@code 5xx} but never {@code 404}, of a failed answer to a message sent with a session id,
     * and the JSON-RPC error of its JSON body, if any. A failure it matches is handled as a {@code
     * 404}: a session the server opened, or a resumed one, is replaced by the one a new {@code
     * initialize} opens, and an owned one fails the request.
     *
     * <p>Match only the answers a server gives when it refused the request because of its session,
     * which it then never processed: {@link #setLegacyRetryOnExpiry(boolean)} sends that request
     * once more. A bare {@code 400} may be a malformed request, and an authorization failure is
     * usually not cured by a new session: matching either may only make the client initialize again
     * on each request.
     *
     * <p><b>Legacy only</b>, over HTTP only, with the same limits as {@link
     * #setLegacySessions(boolean)}: MCP 2026-07-28 removed sessions, and this property goes away
     * with the legacy edge. It has no effect on modern servers.
     *
     * @param value Whether a failure reports an expired session, or null for {@code 404} only.
     */
    public synchronized void setLegacySessionExpiry(Predicate<McpLegacyRejection> value) {
        requireConfigurable();
        legacySessionExpiry = value;
    }

    /**
     * What tells an expired legacy session, besides a {@code 404}, if anything.
     *
     * @return The predicate, or null.
     * @see #setLegacySessionExpiry(Predicate)
     */
    public synchronized Predicate<McpLegacyRejection> getLegacySessionExpiry() {
        return legacySessionExpiry;
    }

    /**
     * Sends a request once more when it found that the legacy session the server opened, or a
     * resumed one, expired, on by default. The server never processed it: it answered the session
     * was unknown. The client initializes again without the session, then sends that request on the
     * new one, whatever the method or tool, so that the caller sees no failure. A call is sent once
     * more at most, and only when its own request got the expiry answer, as each of several
     * concurrent calls may, or was not sent yet when another one did: the other calls in flight on
     * the expired session, which the server may have processed, fail, those it hasn't answered
     * within 2 seconds of the expiry included, and so does a call whose second attempt finds the
     * new session expired too. Off, the request fails and the next one uses the new session. An
     * owned session ({@link #setLegacySessionId(String)} alone) is never replaced, so its expiry
     * always fails the request.
     *
     * <p><b>Legacy only</b>, over HTTP only, with the same limits as {@link
     * #setLegacySessions(boolean)}: MCP 2026-07-28 removed sessions, and this property goes away
     * with the legacy edge. It has no effect on modern servers.
     *
     * @param value True to send the request once more.
     */
    public synchronized void setLegacyRetryOnExpiry(boolean value) {
        requireConfigurable();
        legacyRetryOnExpiry = value;
    }

    /**
     * Whether a request that found the legacy session expired is sent once more.
     *
     * @return True if sent once more.
     * @see #setLegacyRetryOnExpiry(boolean)
     */
    public synchronized boolean isLegacyRetryOnExpiry() {
        return legacyRetryOnExpiry;
    }

    /**
     * What the {@code initialize} handshake with a legacy server negotiated, or the one resumed
     * without it, which a handshake after an expired session may change: to keep with {@link
     * #getLegacySessionId()}, so that a later client resumes the session through {@link
     * #setLegacyResumedHandshake(McpLegacyHandshake)}. Read both before {@link #stop()}, which
     * forgets them: after a session expired, the one in use is no longer the one set. <b>Legacy
     * only</b>: see {@link #setLegacySessions(boolean)}.
     *
     * @return The handshake, or null before {@link #start()}, after {@link #stop()}, with a modern
     *     server, or while the client initializes again after a session expired.
     */
    public synchronized McpLegacyHandshake getLegacyHandshake() {
        return started && legacy != null ? legacy.handshake() : null;
    }

    /**
     * Sets the client capabilities declared to a legacy server in {@code initialize}, none by
     * default: {@code roots}, {@code sampling} and {@code elicitation}, in form or URL mode, each
     * answered by its handler, which {@link #start()} requires: {@link #setLegacyRoots(Supplier)},
     * {@link #setLegacySampling(Function)}, {@link #setFormElicitation} and {@link
     * #setUrlElicitation}. A {@code ping} from the server gets an empty result at once, declared or
     * not. A request the server sends for a capability not declared, or of another method, is
     * refused as not found; an elicitation of a mode not declared, once elicitation is, with
     * invalid params.
     *
     * <p>Over HTTP, the server sends its requests on the response stream of a call, and a handler's
     * {@link Mono} is subscribed with that call's Reactor context, as the log handler's is: one
     * adapter serves concurrent calls, each answered for its own caller, through {@link
     * #callTool(String, Map, ContextView)} and the other overloads taking a context. Over stdio, a
     * request belongs to no call: the handler gets an empty context, and a handler that needs the
     * caller refuses such a request. The handshake, and the legacy session if kept, are the
     * adapter's, shared by its calls, and carry no caller's identity. A handler runs on a thread of
     * its own, within the request timeout; failing with an {@link
     * io.modelcontextprotocol.modern.McpException} answers with its JSON-RPC error, any other
     * failure with an internal error. At most {@link #setMaxConcurrentCalls(int)} requests are
     * answered at a time, as many others refused at once with an internal error, and any more
     * dropped without a reply: the server's own timeout then applies. Over HTTP, a handler still
     * running when its call is answered or its exchange ends is cancelled; any handler is when the
     * adapter stops. Cancelling interrupts the handler's thread if it still runs there: a handler
     * must stop on cancellation or interruption, or its work, such as a model call, goes on past
     * its place.
     *
     * <p>The capabilities are declared before a revision is negotiated: a server speaking a
     * revision before {@code 2025-11-25} knows no URL elicitation, and reads any {@code
     * elicitation} capability as form mode, so declare form mode too for such a server.
     *
     * <p><b>Legacy only.</b> A {@link McpProtocol#MODERN_VERSION} request declares its capabilities
     * in its own {@code _meta}, and 2026-07-28 deprecates roots and sampling: this property goes
     * away with the legacy edge.
     *
     * @param value The capabilities, roots, sampling and elicitation only, or null for none.
     * @throws IllegalArgumentException If experimental capabilities or extensions are declared.
     */
    public synchronized void setLegacyCapabilities(McpSchema.ClientCapabilities value) {
        requireConfigurable();
        if (value != null
                && ((value.experimental() != null && !value.experimental().isEmpty())
                        || (value.extensions() != null && !value.extensions().isEmpty()))) {
            throw new IllegalArgumentException(
                    "Only roots, sampling and elicitation can be declared to a legacy MCP server");
        }
        legacyCapabilities = value == null ? McpSchema.ClientCapabilities.NONE : value;
    }

    public synchronized McpSchema.ClientCapabilities getLegacyCapabilities() {
        return legacyCapabilities;
    }

    /**
     * Sets what answers the {@code roots/list} requests of a legacy server, once {@link
     * #setLegacyCapabilities(McpSchema.ClientCapabilities)} declares roots, with the Reactor
     * context it describes. The roots never change for the server: no {@code listChanged} is
     * declared. <b>Legacy only</b>, as that property.
     *
     * @param value The handler, or null for none.
     */
    public synchronized void setLegacyRoots(Supplier<Mono<McpSchema.ListRootsResult>> value) {
        requireConfigurable();
        legacyRoots = value;
    }

    public synchronized Supplier<Mono<McpSchema.ListRootsResult>> getLegacyRoots() {
        return legacyRoots;
    }

    /**
     * Sets what answers the {@code sampling/createMessage} requests of a legacy server, once {@link
     * #setLegacyCapabilities(McpSchema.ClientCapabilities)} declares sampling, with the Reactor
     * context it describes. The request is read on the modern types, which have no tools, tool
     * choice or tool use content: the client declares no {@code sampling.tools}, and a request
     * offering {@code tools} or a {@code toolChoice} anyway is refused with invalid params, without
     * calling the handler, rather than sampled without its tools. <b>Legacy only</b>, as that
     * property.
     *
     * @param value The handler, or null for none.
     */
    public synchronized void setLegacySampling(
            Function<McpSchema.CreateMessageRequest, Mono<McpSchema.CreateMessageResult>> value) {
        requireConfigurable();
        legacySampling = value;
    }

    public synchronized Function<
                    McpSchema.CreateMessageRequest, Mono<McpSchema.CreateMessageResult>>
            getLegacySampling() {
        return legacySampling;
    }

    /**
     * Sets what gets the {@code elicitationId} of each {@code notifications/elicitation/complete} a
     * legacy server sends, once {@link #setLegacyCapabilities(McpSchema.ClientCapabilities)}
     * declares URL elicitation: the id {@link #setUrlElicitation}'s handler found under {@link
     * #LEGACY_ELICITATION_ID}. The consumer must ignore an id it doesn't know or already saw
     * completed, as the revision {@code 2025-11-25} requires of a client. It runs on the thread
     * reading the server's messages, so it must return at once; a failure is logged at {@code
     * FINE}. Over HTTP, the client opens no listening {@code GET} stream: a server's notification
     * arrives only on the response stream of a call still open, so it may never arrive. <b>Legacy
     * only</b>, as that property.
     *
     * @param value The consumer, or null for none.
     */
    public synchronized void setLegacyElicitationComplete(Consumer<String> value) {
        requireConfigurable();
        legacyElicitationComplete = value;
    }

    public synchronized Consumer<String> getLegacyElicitationComplete() {
        return legacyElicitationComplete;
    }

    /**
     * Fails if a capability declared to a legacy server has no handler, or a resumed session has no
     * id.
     */
    private void requireLegacyHandlers() {
        if (legacyResumedHandshake != null && legacySessionId == null) {
            throw new IllegalStateException("A resumed legacy handshake needs setLegacySessionId");
        }
        McpSchema.ClientCapabilities declared = legacyCapabilities;
        if (declared.supportsRoots() && legacyRoots == null) {
            throw new IllegalStateException("The legacy roots capability needs setLegacyRoots");
        }
        if (declared.supportsSampling() && legacySampling == null) {
            throw new IllegalStateException(
                    "The legacy sampling capability needs setLegacySampling");
        }
        if (declared.supportsElicitationForm() && formElicitation == null) {
            throw new IllegalStateException(
                    "The legacy form elicitation capability needs setFormElicitation");
        }
        if (declared.supportsElicitationUrl() && urlElicitation == null) {
            throw new IllegalStateException(
                    "The legacy URL elicitation capability needs setUrlElicitation");
        }
    }

    public synchronized void start() {
        if (started) {
            return;
        }
        requireConfigurable();
        requireLegacyHandlers();
        configured = true;
        try {
            if (McpProtocol.MODERN_VERSION.equals(protocolVersion)) {
                startModern(createModern());
            } else if (McpProtocol.AUTO.equals(protocolVersion)) {
                startAuto();
            } else {
                startLegacy(McpProtocol.LEGACY_VERSIONS);
            }
        } catch (RuntimeException e) {
            try {
                closeOwnChannel();
            } catch (RuntimeException cleanup) {
                e.addSuppressed(cleanup);
            }
            throw e;
        }
    }

    /** Whether this client speaks over stdio: its own stream, or a {@code stdio:} connector. */
    private boolean isStdio() {
        return stream != null || target.startsWith("stdio:");
    }

    /**
     * The framing of the stdio stream: this adapter's own, or the connector's, which the clients of
     * either era attach to in turn.
     */
    private McpStdioChannel stdioChannel() {
        if (stream != null) {
            if (ownChannel == null) {
                ownChannel = new McpStdioChannel(stream);
            }
            return ownChannel;
        }
        if (!client.isStarted()
                || client.getContext() == null
                || !(client.getContext().getAttributes().get(StdioClientHelper.TRANSPORT_ATTRIBUTE)
                        instanceof StdioClientHelper helper)) {
            throw new IllegalStateException(
                    "A started explicitly selected MCP STDIO helper is required");
        }
        return helper.channel();
    }

    /** Stops this adapter's own stream, if it has one. */
    private void closeOwnChannel() {
        if (ownChannel != null) {
            try {
                ownChannel.close(requestTimeout);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            } finally {
                ownChannel = null;
            }
        }
    }

    /** Starts the legacy client: an {@code initialize} handshake offering these revisions. */
    private void startLegacy(List<String> versions) {
        legacy = createLegacy(versions);
        negotiatedVersion = legacy.negotiatedVersion();
        started = true;
    }

    /**
     * Starts the client of the era the server speaks: the one remembered for the endpoint, unless
     * the server contradicts it, else the one a {@code server/discover} probe tells.
     */
    private void startAuto() {
        if (isStdio()) {
            // One client per process or connector: there is no era to remember.
            if (probe(createModern())) {
                negotiatedVersion = McpProtocol.MODERN_VERSION;
                started = true;
            } else {
                startLegacy(McpProtocol.LEGACY_VERSIONS);
            }
            return;
        }
        String cached = McpEras.get(target);
        if (cached != null) {
            try {
                if (McpEras.MODERN.equals(cached)) {
                    startModern(createModern());
                } else {
                    startLegacy(McpProtocol.LEGACY_VERSIONS);
                }
                return;
            } catch (RuntimeException e) {
                // A timeout, a server error or a refused client says nothing of the era: probing
                // again would only add requests, and might repeat a handshake that opened a
                // session. A refused client forgets the era though, so that the next start probes:
                // a gateway refusing the remembered era's requests may let the other era's through.
                if (!contradicts(cached, e)) {
                    if (refusesClient(e)) {
                        McpEras.remove(target);
                    }
                    throw e;
                }
                McpEras.remove(target);
            }
        }
        if (probe(createModern())) {
            negotiatedVersion = McpProtocol.MODERN_VERSION;
            started = true;
            McpEras.put(target, McpEras.MODERN);
        } else {
            startLegacy(McpProtocol.LEGACY_VERSIONS);
            McpEras.put(target, McpEras.LEGACY);
        }
    }

    /**
     * Whether a client's failed start contradicts the era remembered for the endpoint.
     *
     * @param era The era remembered.
     * @param failure The failure.
     * @return True if the endpoint should be probed again.
     */
    private static boolean contradicts(String era, RuntimeException failure) {
        if (McpEras.LEGACY.equals(era)) {
            return McpLegacyEdge.wrongEra(failure);
        }
        if (failure instanceof NotModern) {
            return true;
        }
        try {
            return isLegacy(Exceptions.unwrap(failure));
        } catch (IllegalStateException noSharedRevision) {
            return true;
        }
    }

    /**
     * Whether a failure refuses the client, such as a 401 or 429: a {@code 4xx} other than those a
     * server answers an unknown method or message shape with.
     */
    private static boolean refusesClient(Throwable failure) {
        int depth = 0;
        for (Throwable cause = failure; cause != null && depth < 16; cause = cause.getCause()) {
            if (cause instanceof McpClientRefusedException) {
                return true;
            }
            if (cause instanceof McpHttpStatusException status) {
                int code = status.getStatusCode();
                return code >= 400 && code < 500 && !status.isUnsupportedRequest();
            }
            depth++;
        }
        return false;
    }

    /** A discovery result not naming {@code 2026-07-28}. */
    private static final class NotModern extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        private NotModern() {
            super("Peer does not support MCP 2026-07-28");
        }
    }

    /**
     * Probes the server with {@code server/discover}. Over stdio, where a legacy server may leave
     * the request unanswered, a timeout marks a legacy server too.
     *
     * @return True for a modern server, which the candidate then serves; false for a legacy one,
     *     for which the candidate is closed, and detached from the stdio stream.
     */
    private boolean probe(Modern candidate) {
        boolean kept = false;
        try {
            Mono<McpSchema.DiscoverResult> discover = candidate.client().discover();
            McpSchema.DiscoverResult discovered =
                    isStdio()
                            ? discover.timeout(requestTimeout).block()
                            : discover.block(requestTimeout);
            List<String> supported =
                    discovered == null || discovered.supportedVersions() == null
                            ? List.of()
                            : discovered.supportedVersions();
            kept = supported.contains(McpProtocol.MODERN_VERSION);
            if (!kept && !offersLegacy(supported)) {
                throw new IllegalStateException(
                        "No MCP revision supported by both the client and the peer: " + supported);
            }
            if (kept) {
                modern = candidate;
            }
            return kept;
        } catch (RuntimeException e) {
            Throwable cause = Exceptions.unwrap(e);
            if (!(isStdio() && isTimeout(cause)) && !isLegacy(cause)) {
                throw e;
            }
            return false;
        } finally {
            if (!kept) {
                try {
                    candidate.close();
                } catch (RuntimeException cleanup) {
                    // The probe exchange is over: its failure to close neither replaces the
                    // fallback nor the probe's own failure.
                }
            }
        }
    }

    /** Whether a failure is a timeout: the probe's, or the SDK's round timeout. */
    private static boolean isTimeout(Throwable failure) {
        return failure instanceof TimeoutException || failure instanceof McpTimeoutException;
    }

    /**
     * Whether a failed {@code server/discover} marks a legacy server. The transport sorts out the
     * statuses first: a JSON-RPC error that comes with a {@code 5xx}, or with a {@code 4xx} other
     * than 400, 404, 405, 406 or 415 (such as 401, 403, 407 or 429) and isn't one the SDK's client
     * acts on by its code, arrives as an {@link McpServerErrorException} or {@link
     * McpClientRefusedException}, which says nothing of the era. Another JSON-RPC error goes by its
     * code, and a status without a JSON-RPC response marks a legacy server only if it is one of
     * those five. A header mismatch or a missing client capability error comes from a modern
     * server, whose failure is kept. An unsupported version error comes from a modern server too,
     * which is legacy-compatible only if it offers a legacy revision.
     */
    private static boolean isLegacy(Throwable failure) {
        if (failure instanceof McpServerErrorException
                || failure instanceof McpClientRefusedException) {
            // A server error or a refused client says nothing of the era, whatever its JSON-RPC
            // error.
            return false;
        }
        if (failure instanceof io.modelcontextprotocol.modern.McpException mcp) {
            var error = mcp.error();
            if (error != null && error.code() != null && MODERN_ERRORS.contains(error.code())) {
                return false;
            }
            if (error != null
                    && error.code() != null
                    && error.code() == McpProtocol.UNSUPPORTED_PROTOCOL_VERSION) {
                List<String> supported = supportedVersions(error.data());
                if (offersLegacy(supported)) {
                    return true;
                }
                throw new IllegalStateException(
                        "No MCP revision supported by both the client and the peer: " + supported,
                        mcp);
            }
            return true;
        }
        return failure instanceof McpHttpStatusException status && status.isUnsupportedRequest();
    }

    private static List<String> supportedVersions(Object data) {
        if (data instanceof Map<?, ?> map && map.get("supported") instanceof List<?> list) {
            return list.stream().map(String::valueOf).toList();
        }
        return List.of();
    }

    private static boolean offersLegacy(List<String> supported) {
        return supported.stream().anyMatch(McpProtocol.LEGACY_VERSIONS::contains);
    }

    /**
     * The {@code 2026-07-28} clients over one transport: the SDK's and, over HTTP, the Tasks and
     * Events extensions'.
     */
    private record Modern(
            McpAsyncClient client,
            McpTasksClient tasks,
            McpEventsClient events,
            AutoCloseable transport) {

        /** Ends the exchanges in flight and listen streams. */
        void close() {
            try {
                transport.close();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }

    private Modern createModern() {
        if (isStdio()) {
            McpModernStdioTransport transport;
            try {
                transport =
                        new McpModernStdioTransport(
                                stdioChannel(),
                                jsonMapper,
                                maxMessageBytes,
                                maxConcurrentCalls,
                                requestTimeout);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return new Modern(modernBuilder(transport).build(), null, null, transport);
        }
        if (!client.isStarted()
                || client.getContext() == null
                || !"false"
                        .equalsIgnoreCase(
                                client.getContext()
                                        .getParameters()
                                        .getFirstValue("followRedirects", "true"))) {
            throw new IllegalStateException(
                    "Borrowed MCP client must be started with followRedirects=false");
        }
        McpModernHttpTransport transport =
                new McpModernHttpTransport(
                        client,
                        target,
                        jsonMapper,
                        maxMessageBytes,
                        maxConcurrentCalls,
                        requestTimeout,
                        requestCustomizer,
                        callCustomizer);
        transport.setLogs(logLevel, logHandler);
        return new Modern(
                modernBuilder(transport).build(),
                new McpTasksClient(
                        transport, jsonMapper, formElicitation, urlElicitation, maxInputRounds),
                new McpEventsClient(transport, jsonMapper),
                transport::close);
    }

    /** The builder of the SDK's modern client over a transport, with this adapter's settings. */
    private McpClient.AsyncBuilder modernBuilder(
            io.modelcontextprotocol.modern.client.transport.McpClientTransport transport) {
        McpClient.AsyncBuilder builder =
                McpClient.async(transport)
                        .jsonMapper(jsonMapper)
                        .roundTimeout(requestTimeout)
                        .maxInputRounds(maxInputRounds);
        if (formElicitation != null) {
            builder.formElicitation(formElicitation);
        }
        if (urlElicitation != null) {
            builder.urlElicitation(urlElicitation);
        }
        return builder;
    }

    /** Starts a {@code 2026-07-28} client, and discovers the server's support of it. */
    private void startModern(Modern candidate) {
        try {
            McpSchema.DiscoverResult discovered =
                    candidate.client().discover().block(requestTimeout);
            if (discovered == null
                    || discovered.supportedVersions() == null
                    || !discovered.supportedVersions().contains(McpProtocol.MODERN_VERSION)) {
                throw new NotModern();
            }
        } catch (RuntimeException e) {
            try {
                candidate.close();
            } catch (RuntimeException cleanup) {
                e.addSuppressed(cleanup);
            }
            throw e;
        }
        modern = candidate;
        negotiatedVersion = McpProtocol.MODERN_VERSION;
        started = true;
    }

    /**
     * The SDK's {@link McpProtocol#MODERN_VERSION} client, once that is the revision spoken. It
     * sends its requests over this adapter's HTTP connector or stdio stream, within its limits, and
     * answers their {@code input_required} results with its elicitation handlers. It declares the
     * capabilities of those handlers only: task-augmented calls go through {@link
     * #getTasksClient()}.
     *
     * @return The client.
     */
    public synchronized McpAsyncClient getModernClient() {
        return modern().client();
    }

    /**
     * The client of the Tasks extension, once {@link McpProtocol#MODERN_VERSION} is the revision
     * spoken, over HTTP only for now.
     *
     * @return The client.
     * @throws UnsupportedOperationException Over stdio.
     */
    public synchronized McpTasksClient getTasksClient() {
        McpTasksClient tasks = modern().tasks();
        if (tasks == null) {
            throw new UnsupportedOperationException(
                    "The MCP Tasks extension client supports HTTP only for now");
        }
        return tasks;
    }

    /**
     * The client of the Events extension, once {@link McpProtocol#MODERN_VERSION} is the revision
     * spoken, over HTTP only for now.
     *
     * @return The client.
     * @throws UnsupportedOperationException Over stdio.
     */
    public synchronized McpEventsClient getEventsClient() {
        McpEventsClient events = modern().events();
        if (events == null) {
            throw new UnsupportedOperationException(
                    "The MCP Events extension client supports HTTP only for now");
        }
        return events;
    }

    private Modern modern() {
        if (!started || modern == null) {
            throw new IllegalStateException("MCP 2026-07-28 client is not started");
        }
        return modern;
    }

    /** Starts a legacy client, over the stream, the stdio connector or HTTP. */
    private McpLegacyEdge.Client createLegacy(List<String> versions) {
        if (isStdio()) {
            return McpLegacyEdge.stdio(
                    stdioChannel(),
                    versions,
                    maxMessageBytes,
                    maxConcurrentCalls,
                    requestTimeout,
                    legacyAnswers());
        }
        return McpLegacyEdge.http(
                new McpLegacyEdge.HttpOptions(
                        client,
                        target,
                        maxMessageBytes,
                        maxConcurrentCalls,
                        requestTimeout,
                        requestCustomizer,
                        versions,
                        legacySessions,
                        legacySessionId,
                        legacyResumedHandshake,
                        legacyAnswers(),
                        legacySessionExpiry,
                        legacyRetryOnExpiry));
    }

    /** What the legacy client declares, and answers a server's requests with. */
    private McpLegacyEdge.Answers legacyAnswers() {
        return new McpLegacyEdge.Answers(
                legacyCapabilities,
                legacyRoots,
                legacySampling,
                formElicitation,
                urlElicitation,
                legacyElicitationComplete);
    }

    public synchronized boolean isStarted() {
        return started;
    }

    private synchronized McpAsyncClient modernOrNull() {
        if (!started) {
            throw new IllegalStateException("MCP client is not started");
        }
        return modern == null ? null : modern.client();
    }

    /**
     * Lists tools, in either era. A server without the {@code tools} capability refuses it with a
     * {@code -32601} error, thrown as an {@link io.modelcontextprotocol.modern.McpException}: a
     * legacy client throws it without asking the server.
     *
     * @param cursor The cursor of the page, or null for the first.
     * @return The page of tools.
     */
    public McpSchema.ListToolsResult listTools(String cursor) {
        return listTools(cursor, Context.empty());
    }

    /**
     * Lists tools, in either era, with a Reactor context. With a {@link McpProtocol#MODERN_VERSION}
     * server, over HTTP the call customizer and the log handler get it. With a legacy server, only
     * the handlers answering the requests the server sends during the listing get it, over HTTP
     * only (see {@link #setLegacyCapabilities(McpSchema.ClientCapabilities)}).
     *
     * @param cursor The cursor of the page, or null for the first.
     * @param context The context of the request.
     * @return The page of tools.
     */
    public McpSchema.ListToolsResult listTools(String cursor, ContextView context) {
        Objects.requireNonNull(context, "context");
        McpAsyncClient current = modernOrNull();
        if (current != null) {
            return current.tools()
                    .cursor(cursor)
                    .list()
                    .contextWrite(context)
                    .block(requestTimeout);
        }
        return legacy().listTools(cursor).contextWrite(context).block(requestTimeout);
    }

    /**
     * Lists resources, in either era. A server without the {@code resources} capability refuses it
     * with a {@code -32601} error, thrown as an {@link
     * io.modelcontextprotocol.modern.McpException}: a legacy client throws it without asking the
     * server.
     *
     * @param cursor The cursor of the page, or null for the first.
     * @return The page of resources.
     */
    public McpSchema.ListResourcesResult listResources(String cursor) {
        return listResources(cursor, Context.empty());
    }

    /**
     * Lists resources, in either era, with a Reactor context. With a {@link
     * McpProtocol#MODERN_VERSION} server, over HTTP the call customizer and the log handler get it.
     * With a legacy server, only the handlers answering the requests the server sends during the
     * listing get it, over HTTP only (see {@link
     * #setLegacyCapabilities(McpSchema.ClientCapabilities)}).
     *
     * @param cursor The cursor of the page, or null for the first.
     * @param context The context of the request.
     * @return The page of resources.
     */
    public McpSchema.ListResourcesResult listResources(String cursor, ContextView context) {
        Objects.requireNonNull(context, "context");
        McpAsyncClient current = modernOrNull();
        if (current != null) {
            return current.resources()
                    .cursor(cursor)
                    .list()
                    .contextWrite(context)
                    .block(requestTimeout);
        }
        return legacy().listResources(cursor).contextWrite(context).block(requestTimeout);
    }

    /**
     * Lists resource templates, in either era. A server without the {@code resources} capability
     * refuses it with a {@code -32601} error, thrown as an {@link
     * io.modelcontextprotocol.modern.McpException}: a legacy client throws it without asking the
     * server.
     *
     * @param cursor The cursor of the page, or null for the first.
     * @return The page of resource templates.
     */
    public McpSchema.ListResourceTemplatesResult listResourceTemplates(String cursor) {
        return listResourceTemplates(cursor, Context.empty());
    }

    /**
     * Lists resource templates, in either era, with a Reactor context. With a {@link
     * McpProtocol#MODERN_VERSION} server, over HTTP the call customizer and the log handler get it.
     * With a legacy server, only the handlers answering the requests the server sends during the
     * listing get it, over HTTP only (see {@link
     * #setLegacyCapabilities(McpSchema.ClientCapabilities)}).
     *
     * @param cursor The cursor of the page, or null for the first.
     * @param context The context of the request.
     * @return The page of resource templates.
     */
    public McpSchema.ListResourceTemplatesResult listResourceTemplates(
            String cursor, ContextView context) {
        Objects.requireNonNull(context, "context");
        McpAsyncClient current = modernOrNull();
        if (current != null) {
            return current.resourceTemplates()
                    .cursor(cursor)
                    .list()
                    .contextWrite(context)
                    .block(requestTimeout);
        }
        return legacy().listResourceTemplates(cursor).contextWrite(context).block(requestTimeout);
    }

    /**
     * Lists prompts, in either era. Both eras ask the server: one without the {@code prompts}
     * capability answers with an error, thrown as an {@link
     * io.modelcontextprotocol.modern.McpException}.
     *
     * @param cursor The cursor of the page, or null for the first.
     * @return The page of prompts.
     */
    public McpSchema.ListPromptsResult listPrompts(String cursor) {
        return listPrompts(cursor, Context.empty());
    }

    /**
     * Lists prompts, in either era, with a Reactor context. With a {@link
     * McpProtocol#MODERN_VERSION} server, over HTTP the call customizer and the log handler get it.
     * With a legacy server, only the handlers answering the requests the server sends during the
     * listing get it, over HTTP only (see {@link
     * #setLegacyCapabilities(McpSchema.ClientCapabilities)}).
     *
     * @param cursor The cursor of the page, or null for the first.
     * @param context The context of the request.
     * @return The page of prompts.
     */
    public McpSchema.ListPromptsResult listPrompts(String cursor, ContextView context) {
        Objects.requireNonNull(context, "context");
        McpAsyncClient current = modernOrNull();
        if (current != null) {
            return current.prompts()
                    .cursor(cursor)
                    .list()
                    .contextWrite(context)
                    .block(requestTimeout);
        }
        return legacy().listPrompts(cursor).contextWrite(context).block(requestTimeout);
    }

    /**
     * Calls a tool, in either era. An {@code input_required} result the elicitation handlers don't
     * answer fails the call.
     *
     * @param name The tool.
     * @param arguments Its arguments.
     * @return The tool's result.
     */
    public McpSchema.CallToolResult callTool(String name, Map<String, Object> arguments) {
        return callTool(name, arguments, Context.empty());
    }

    /**
     * Calls a tool, in either era, with a Reactor context. With a {@link
     * McpProtocol#MODERN_VERSION} server, the elicitation handlers answering the call's {@code
     * input_required} rounds run within it, and over HTTP the call customizer and the log handler
     * get it. With a legacy server, only the handlers answering the requests the server sends
     * during the call get it, over HTTP only (see {@link
     * #setLegacyCapabilities(McpSchema.ClientCapabilities)}).
     *
     * @param name The tool.
     * @param arguments Its arguments.
     * @param context The context of the call.
     * @return The tool's result.
     * @see #setLegacyCapabilities(McpSchema.ClientCapabilities)
     */
    public McpSchema.CallToolResult callTool(
            String name, Map<String, Object> arguments, ContextView context) {
        Objects.requireNonNull(context, "context");
        McpAsyncClient current = modernOrNull();
        if (current == null) {
            return legacy().callTool(
                            new McpSchema.CallToolRequest(name, arguments, null, null, null))
                    .contextWrite(context)
                    .block(requestTimeout);
        }
        var tool = current.tool(name);
        return (arguments == null ? tool : tool.arguments(arguments))
                .call()
                .contextWrite(context)
                .block(requestTimeout);
    }

    /**
     * Reads a resource, in either era. An {@code input_required} result the elicitation handlers
     * don't answer fails the read.
     *
     * @param uri The resource URI.
     * @return The resource's contents.
     */
    public McpSchema.ReadResourceResult readResource(String uri) {
        return readResource(uri, Context.empty());
    }

    /**
     * Reads a resource, in either era, with a Reactor context, as {@link #callTool(String, Map,
     * ContextView)} does.
     *
     * @param uri The resource URI.
     * @param context The context of the request.
     * @return The resource's contents.
     */
    public McpSchema.ReadResourceResult readResource(String uri, ContextView context) {
        Objects.requireNonNull(context, "context");
        McpAsyncClient current = modernOrNull();
        if (current == null) {
            return legacy().readResource(new McpSchema.ReadResourceRequest(uri, null, null, null))
                    .contextWrite(context)
                    .block(requestTimeout);
        }
        return current.resource(uri).read().contextWrite(context).block(requestTimeout);
    }

    /**
     * Gets a prompt, in either era. An {@code input_required} result the elicitation handlers don't
     * answer fails the request.
     *
     * @param name The prompt.
     * @param arguments Its arguments.
     * @return The prompt.
     */
    public McpSchema.GetPromptResult getPrompt(String name, Map<String, String> arguments) {
        return getPrompt(name, arguments, Context.empty());
    }

    /**
     * Gets a prompt, in either era, with a Reactor context, as {@link #callTool(String, Map,
     * ContextView)} does.
     *
     * @param name The prompt.
     * @param arguments Its arguments.
     * @param context The context of the request.
     * @return The prompt.
     */
    public McpSchema.GetPromptResult getPrompt(
            String name, Map<String, String> arguments, ContextView context) {
        Objects.requireNonNull(context, "context");
        McpAsyncClient current = modernOrNull();
        if (current == null) {
            return legacy().getPrompt(
                            new McpSchema.GetPromptRequest(name, arguments, null, null, null))
                    .contextWrite(context)
                    .block(requestTimeout);
        }
        var prompt = current.prompt(name);
        return (arguments == null ? prompt : prompt.arguments(arguments))
                .get()
                .contextWrite(context)
                .block(requestTimeout);
    }

    private synchronized McpLegacyEdge.Client legacy() {
        if (!started || legacy == null) {
            throw new IllegalStateException("MCP client is not started");
        }
        return legacy;
    }

    public synchronized void stop() {
        RuntimeException failure = null;
        // The modern client first: closing it frees the stream's reader, which a subscriber slow
        // to take its messages may hold.
        if (modern != null) {
            started = false;
            try {
                modern.close();
            } catch (RuntimeException e) {
                failure = e;
            } finally {
                modern = null;
            }
        }
        // Then the adapter's own stream: a write stuck on a server that stopped reading ends at
        // once, instead of holding the legacy client's close until it times out.
        try {
            closeOwnChannel();
        } catch (RuntimeException e) {
            failure = suppress(failure, e);
        }
        if (legacy != null) {
            started = false;
            try {
                legacy.close();
            } catch (RuntimeException e) {
                failure = suppress(failure, e);
            } finally {
                legacy = null;
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    /** The first failure, with a later one suppressed in it. */
    private static RuntimeException suppress(RuntimeException first, RuntimeException later) {
        if (first == null) {
            return later;
        }
        first.addSuppressed(later);
        return first;
    }

    @Override
    public void close() {
        stop();
    }
}
