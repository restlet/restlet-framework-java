/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp.internal.legacy;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpTransportSessionNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.restlet.Client;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.data.Preference;
import org.restlet.data.Reference;
import org.restlet.data.ServerSentEvent;
import org.restlet.ext.mcp.McpLegacyHandshake;
import org.restlet.ext.mcp.McpLegacyRejection;
import org.restlet.ext.mcp.McpProtocol;
import org.restlet.ext.mcp.internal.McpHttpStatusException;
import org.restlet.ext.mcp.internal.McpLegacyEdge;
import org.restlet.ext.mcp.internal.McpMessages;
import org.restlet.ext.mcp.internal.McpModernHttpTransport;
import org.restlet.ext.mcp.internal.McpWorkers;
import org.restlet.representation.EventStreamReader;
import reactor.core.Disposable;
import reactor.core.Disposables;
import reactor.core.publisher.Mono;
import reactor.util.context.Context;
import reactor.util.context.ContextView;

/**
 * The SDK client's transport to a legacy MCP server, on a borrowed, started Restlet HTTP connector.
 * It never owns an HTTP engine or retries/reconnects a POST. The borrowed connector must disable
 * redirects. It offers the revisions given, newest first, and sends the one negotiated.
 *
 * <p>Sessions are opt-in, since 2026-07-28 removed them. By default a session response fails. With
 * sessions on, the session a server opens with {@code initialize} is kept, sent with each request,
 * and deleted when the transport closes; once expired, the SDK client initializes again. A session
 * id the caller owns is sent with each request instead, never replaced and never deleted, and its
 * expiry fails the request. A session the caller resumes, with what its {@code initialize}
 * negotiated, is sent with each request too: the SDK client's handshake is answered with what was
 * negotiated, without asking the server, and its {@code notifications/initialized} is not sent.
 * Once that session expires, the SDK client initializes again without it, as when sessions are on,
 * and the session the server then opens is kept; neither is deleted, the caller keeping them to
 * resume. Either way, no listening {@code GET} stream is opened. A request the server sends on a
 * response stream, with or without a session, is answered by the handler of the capability the
 * client declared, with the Reactor context of the call whose stream carried it, or else refused, a
 * {@code ping} excepted, which gets an empty result. Notifications and replies, which open no
 * stream, are sent on workers of their own: they never wait for a call slot that the exchange they
 * follow still holds. A request, notification or reply that finds the session the server opened
 * expired fails every call on that session, such as the one a reply answers, whose answers can no
 * longer come, and frees their slots for the SDK client's new handshake. Their exchanges are
 * aborted then, but one the server hasn't answered yet, whose call may be sent again, is first
 * given a short time to tell whether the server refused it too. A session is expired when the
 * server answers {@code 404}, or with another failure the caller's predicate matches. A request
 * that finds so tells its call's {@link Unprocessed}, if any, before the SDK client hears of it,
 * and once the SDK client has.
 */
public final class RestletMcpClientTransport implements McpClientTransport {
    private static final Logger LOGGER =
            Logger.getLogger(RestletMcpClientTransport.class.getName());

    private static final TypeRef<Map<String, Object>> MAP = new TypeRef<>() {};

    /**
     * The Reactor context key of the {@link Unprocessed} that a request's call may hold, to learn
     * that the request found its session expired.
     */
    static final String UNPROCESSED = RestletMcpClientTransport.class.getName() + ".unprocessed";

    /**
     * What a call learns when its request found its session expired, the server then never having
     * processed it: the session the server opened is replaced, so the call may be sent again on the
     * next one, once the SDK client has heard of the expiry and started the handshake that opens
     * it. Sent sooner, the call would start that handshake itself, under its own subscription,
     * whose cancellation would abort the handshake and leave the SDK client waiting on it.
     */
    static final class Unprocessed {
        private volatile boolean found;

        /** Whether the request is unanswered while another one found the session expired. */
        private volatile boolean awaited;

        private final CompletableFuture<Void> ready = new CompletableFuture<>();
        private final CompletableFuture<Void> ended = new CompletableFuture<>();

        /** Whether the request may be sent: undecided at first, then decided once. */
        private final AtomicReference<Boolean> sendable = new AtomicReference<>();

        /** Takes the request in charge, unless its call was abandoned: it must not be sent then. */
        private boolean register() {
            return sendable.compareAndSet(null, true);
        }

        /**
         * Gives up on a request the transport has not taken in charge: it never sends it then, so
         * the call may be sent again. Otherwise {@link #ended()} completes.
         *
         * @return True if so.
         */
        boolean abandon() {
            return sendable.compareAndSet(null, false);
        }

        /**
         * Whether the request found its session expired.
         *
         * @return True if it did.
         */
        boolean found() {
            return found;
        }

        /**
         * Completes once the SDK client has heard of the expiry, the one this request found or the
         * one that replaced its session already, and started its new handshake.
         *
         * @return The signal.
         */
        CompletableFuture<Void> ready() {
            return ready;
        }

        /**
         * Completes once the exchange of the request ends, shortly after the expiry at the latest
         * if the request is awaited.
         *
         * @return The signal.
         */
        CompletableFuture<Void> ended() {
            return ended;
        }
    }

    /**
     * The longest an unanswered request is waited for once another exchange found its session
     * expired: the server, which knows that session no more, refuses it as fast.
     */
    private static final Duration REFUSAL_WAIT = Duration.ofSeconds(2);

    private final Client client;
    private final String target;
    private final McpJsonMapper mapper = McpJsonDefaults.getMapper();
    private final McpWorkers workers;
    private final McpWorkers replies;
    private final Set<Request> requests = ConcurrentHashMap.newKeySet();

    /** The calls on a session, failed when an exchange finds that session expired. */
    private final Set<Call> calls = ConcurrentHashMap.newKeySet();

    private final int maxMessageBytes;
    private final Duration timeout;
    private final Consumer<Request> customizer;
    private final List<String> versions;
    private final boolean sessions;
    private final boolean resumes;
    private final String owned;
    private final McpLegacyAnswers answers;
    private final Predicate<McpLegacyRejection> expiry;
    private volatile Function<Mono<McpSchema.JSONRPCMessage>, Mono<McpSchema.JSONRPCMessage>>
            incoming;
    private volatile Consumer<Throwable> exceptionHandler = error -> {};
    private volatile String session;

    /** The session found expired, until the handshake replacing it is answered, or null. */
    private String replacing;

    private volatile String negotiated;
    private volatile McpLegacyHandshake handshake;
    private volatile McpLegacyHandshake resuming;
    private final AtomicBoolean resumed = new AtomicBoolean();
    private volatile boolean closed;

    /** Completes once the SDK client has heard of the last expiry: at once if none. */
    private CompletableFuture<Void> heard = CompletableFuture.completedFuture(null);

    /**
     * Creates the transport of a legacy client.
     *
     * @param client The borrowed, started connector, not following redirects.
     * @param target The endpoint URI.
     * @param maxMessageBytes The largest message.
     * @param maxConcurrentCalls The most exchanges at once.
     * @param timeout The request timeout.
     * @param customizer Customizes each request.
     * @param versions The revisions offered, newest first.
     * @param sessions Whether a session the server opens is kept, sent and finally deleted.
     * @param owned A session id the caller owns, sent with each request, or null.
     */
    public RestletMcpClientTransport(
            Client client,
            String target,
            int maxMessageBytes,
            int maxConcurrentCalls,
            Duration timeout,
            Consumer<Request> customizer,
            List<String> versions,
            boolean sessions,
            String owned) {
        this(
                client,
                target,
                maxMessageBytes,
                maxConcurrentCalls,
                timeout,
                customizer,
                versions,
                sessions,
                owned,
                McpLegacyEdge.Answers.NONE);
    }

    /**
     * Creates the transport of a legacy client answering the server's requests.
     *
     * @param client The borrowed, started connector, not following redirects.
     * @param target The endpoint URI.
     * @param maxMessageBytes The largest message.
     * @param maxConcurrentCalls The most exchanges at once.
     * @param timeout The request timeout.
     * @param customizer Customizes each request.
     * @param versions The revisions offered, newest first.
     * @param sessions Whether a session the server opens is kept, sent and finally deleted.
     * @param owned A session id the caller owns, sent with each request, or null.
     * @param answers What the client declared, and answers the server's requests with.
     */
    public RestletMcpClientTransport(
            Client client,
            String target,
            int maxMessageBytes,
            int maxConcurrentCalls,
            Duration timeout,
            Consumer<Request> customizer,
            List<String> versions,
            boolean sessions,
            String owned,
            McpLegacyEdge.Answers answers) {
        this(
                client,
                target,
                maxMessageBytes,
                maxConcurrentCalls,
                timeout,
                customizer,
                versions,
                sessions,
                owned,
                null,
                answers);
    }

    /**
     * Creates the transport of a legacy client answering the server's requests, which may resume a
     * session without initializing again.
     *
     * @param client The borrowed, started connector, not following redirects.
     * @param target The endpoint URI.
     * @param maxMessageBytes The largest message.
     * @param maxConcurrentCalls The most exchanges at once.
     * @param timeout The request timeout.
     * @param customizer Customizes each request.
     * @param versions The revisions offered, newest first.
     * @param sessions Whether a session the server opens is kept, sent and finally deleted.
     * @param sessionId A session id the caller owns, sent with each request, or null.
     * @param resume What {@code initialize} negotiated on that session, which is then resumed
     *     rather than owned, or null.
     * @param answers What the client declared, and answers the server's requests with.
     */
    public RestletMcpClientTransport(
            Client client,
            String target,
            int maxMessageBytes,
            int maxConcurrentCalls,
            Duration timeout,
            Consumer<Request> customizer,
            List<String> versions,
            boolean sessions,
            String sessionId,
            McpLegacyHandshake resume,
            McpLegacyEdge.Answers answers) {
        this(
                client,
                target,
                maxMessageBytes,
                maxConcurrentCalls,
                timeout,
                customizer,
                versions,
                sessions,
                sessionId,
                resume,
                answers,
                null);
    }

    /**
     * Creates the transport of a legacy client answering the server's requests, which may resume a
     * session without initializing again, and tells an expired session from other failures than a
     * {@code 404}.
     *
     * @param client The borrowed, started connector, not following redirects.
     * @param target The endpoint URI.
     * @param maxMessageBytes The largest message.
     * @param maxConcurrentCalls The most exchanges at once.
     * @param timeout The request timeout.
     * @param customizer Customizes each request.
     * @param versions The revisions offered, newest first.
     * @param sessions Whether a session the server opens is kept, sent and finally deleted.
     * @param sessionId A session id the caller owns, sent with each request, or null.
     * @param resume What {@code initialize} negotiated on that session, which is then resumed
     *     rather than owned, or null.
     * @param answers What the client declared, and answers the server's requests with.
     * @param expiry Whether a failure other than a {@code 404}, to a message sent with a session
     *     id, reports that session expired, or null for none.
     */
    public RestletMcpClientTransport(
            Client client,
            String target,
            int maxMessageBytes,
            int maxConcurrentCalls,
            Duration timeout,
            Consumer<Request> customizer,
            List<String> versions,
            boolean sessions,
            String sessionId,
            McpLegacyHandshake resume,
            McpLegacyEdge.Answers answers,
            Predicate<McpLegacyRejection> expiry) {
        if (resume != null && sessionId == null) {
            throw new IllegalArgumentException("A resumed MCP session needs its id");
        }
        this.client = Objects.requireNonNull(client, "client");
        Reference reference = new Reference(target);
        if (!"http".equals(reference.getScheme()) && !"https".equals(reference.getScheme())) {
            throw new IllegalArgumentException("MCP HTTP target must use http or https");
        }
        if (maxMessageBytes <= 0 || maxMessageBytes == Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Invalid MCP message byte limit");
        }
        if (versions.isEmpty()) {
            throw new IllegalArgumentException("At least one MCP revision required");
        }
        this.target = target;
        this.maxMessageBytes = maxMessageBytes;
        this.timeout = Objects.requireNonNull(timeout, "timeout");
        this.customizer = Objects.requireNonNull(customizer, "customizer");
        this.versions = List.copyOf(versions);
        // A resumed session is replaced once expired, as a kept one, but never deleted
        this.sessions = sessions || resume != null;
        this.resumes = resume != null;
        this.owned = resume == null ? sessionId : null;
        this.session = resume == null ? null : sessionId;
        this.resuming = resume;
        this.answers = new McpLegacyAnswers(answers, timeout, maxConcurrentCalls);
        this.expiry = expiry;
        workers = new McpWorkers(maxConcurrentCalls, timeout);
        // Notifications, and the answers and refusals to a server's requests, both bounded by the
        // call limit (McpLegacyAnswers), plus as many for replies whose exchange just ended: the
        // usual case, past which a reply fails fast and the server's own timeout applies
        replies =
                new McpWorkers(
                        (int) Math.min(Integer.MAX_VALUE, 3L * maxConcurrentCalls + 1), timeout);
    }

    @Override
    public synchronized Mono<Void> connect(
            Function<Mono<McpSchema.JSONRPCMessage>, Mono<McpSchema.JSONRPCMessage>> handler) {
        // With sessions, the SDK client connects again when it initializes after an expired
        // session: the new handler then receives what the server sends.
        if (closed || (incoming != null && !sessions)) {
            return Mono.error(new IllegalStateException("MCP transport is single-use"));
        }
        if (!client.isStarted()
                || client.getContext() == null
                || !"false"
                        .equalsIgnoreCase(
                                client.getContext()
                                        .getParameters()
                                        .getFirstValue("followRedirects", "true"))) {
            return Mono.error(
                    new IllegalStateException(
                            "Borrowed MCP client must be started with followRedirects=false"));
        }
        incoming = Objects.requireNonNull(handler, "handler");
        return Mono.empty();
    }

    @Override
    public void setExceptionHandler(Consumer<Throwable> handler) {
        exceptionHandler = Objects.requireNonNull(handler, "handler");
    }

    /** Oldest first: the SDK client offers the last one in {@code initialize}. */
    @Override
    public List<String> protocolVersions() {
        return versions.reversed();
    }

    /**
     * The session id sent with each request: the one the caller owns, else the one the server
     * opened, if any.
     *
     * @return The session id, or null.
     */
    public String getSessionId() {
        return owned != null ? owned : session;
    }

    /**
     * The revision the last {@code initialize} handshake negotiated, which a handshake after an
     * expired session may change.
     *
     * @return The revision, or null before a handshake completes.
     */
    public String getNegotiatedVersion() {
        return negotiated;
    }

    /**
     * What the last {@code initialize} handshake negotiated, or the one the session resumed, which
     * a handshake after an expired session may change.
     *
     * @return The handshake, or null before one completes.
     */
    public McpLegacyHandshake getHandshake() {
        return handshake;
    }

    @Override
    public Mono<Void> sendMessage(McpSchema.JSONRPCMessage message) {
        // A resumed session was initialized already: the server must not hear of it again.
        if (message instanceof McpSchema.JSONRPCNotification notification
                && McpSchema.METHOD_NOTIFICATION_INITIALIZED.equals(notification.method())
                && resumed.compareAndSet(true, false)) {
            return Mono.empty();
        }
        return send(message, null);
    }

    /**
     * Sends a message on its own exchange.
     *
     * @param message The message.
     * @param answered The call whose stream carried the server request this message answers, or
     *     null.
     * @return Completes once the exchange ends.
     */
    private Mono<Void> send(McpSchema.JSONRPCMessage message, Exchange answered) {
        var active = new AtomicReference<Request>();
        // A reply to a server request, or a notification such as notifications/initialized, may be
        // sent while the exchange it follows still holds its call slot: it takes a reply slot.
        McpWorkers admission = message instanceof McpSchema.JSONRPCRequest ? workers : replies;
        // The context of the call: the requests the server sends on its stream are answered with
        // it. Its slot is freed before its response is handed over, which may start the next call.
        return Mono.deferContextual(
                context -> {
                    // A handshake is the SDK client's own, even with the context of a call
                    Unprocessed unprocessed =
                            message instanceof McpSchema.JSONRPCRequest rpc
                                            && !McpSchema.METHOD_INITIALIZE.equals(rpc.method())
                                    ? context.getOrDefault(UNPROCESSED, null)
                                    : null;
                    if (unprocessed != null && !unprocessed.register()) {
                        return Mono.error(new IOException("MCP call sent again already"));
                    }
                    Call call = register(message, unprocessed);
                    Mono<Void> exchange =
                            admission.submit(
                                    release ->
                                            exchange(
                                                    message, active, context, release, answered,
                                                    call),
                                    () -> {
                                        Request request = active.get();
                                        if (request != null) {
                                            request.abort();
                                        }
                                    },
                                    timeout);
                    // However it ends: refused for want of a slot or cancelled before it starts too
                    return call == null && unprocessed == null
                            ? exchange
                            : exchange.doFinally(signal -> ended(call, unprocessed));
                });
    }

    /**
     * What an exchange needs while reading its response.
     *
     * @param id The id of the request awaiting its response.
     * @param initializing Whether the request is {@code initialize}.
     * @param context The context the server's requests on the stream are answered with.
     * @param answers The answers to the server's requests, cancelled once the call is answered or
     *     the exchange ends.
     * @param release Frees the call slot of the exchange.
     * @param session The session id of the stream, which the replies to the server's requests on it
     *     are sent with, or null.
     * @param request The request, aborted when a reply to a server request on its stream finds the
     *     session expired.
     * @param call The call on a session, or null.
     */
    private record Exchange(
            Object id,
            boolean initializing,
            ContextView context,
            Disposable.Composite answers,
            Runnable release,
            String session,
            Request request,
            Call call) {}

    /** A call on a session the server opened, from before its request is sent. */
    private static final class Call {
        private final String session;
        private final Unprocessed unprocessed;
        private Runnable release;
        private Request request;
        private boolean accepted;
        private boolean orphaned;

        /**
         * Creates a call.
         *
         * @param session The session id it is sent with.
         * @param unprocessed What it learns if its request finds the session expired, or null.
         */
        private Call(String session, Unprocessed unprocessed) {
            this.session = session;
            this.unprocessed = unprocessed;
        }

        /**
         * The worker of the call starts.
         *
         * @param slot Frees its call slot.
         */
        private synchronized void start(Runnable slot) {
            release = slot;
            if (orphaned) {
                slot.run();
            }
        }

        /**
         * The request is about to be sent.
         *
         * @param sent The request.
         * @return False if the session expired already: the request must not be sent.
         */
        private synchronized boolean send(Request sent) {
            request = sent;
            return !orphaned;
        }

        /** The server accepted the request, and may be processing it. */
        private synchronized void accept() throws IOException {
            if (orphaned) {
                throw new IOException("MCP session " + session + " replaced");
            }
            accepted = true;
        }

        /**
         * Frees the slot of the call, whose session expired. The call is told if its request is
         * still to be waited for.
         *
         * @return True unless already orphaned.
         */
        private synchronized boolean orphan() {
            if (orphaned) {
                return false;
            }
            orphaned = true;
            if (release != null) {
                release.run();
            }
            if (!accepted && unprocessed != null) {
                unprocessed.awaited = true;
            }
            return true;
        }

        /**
         * Aborts the request of the orphaned call, if sent: at once, or shortly if it is waited
         * for.
         */
        private void abort(Duration wait) {
            if (unprocessed == null || !unprocessed.awaited) {
                abort();
                return;
            }
            CompletableFuture.delayedExecutor(wait.toMillis(), TimeUnit.MILLISECONDS)
                    .execute(
                            () -> {
                                if (!unprocessed.ended.isDone()) {
                                    abort();
                                }
                            });
        }

        private void abort() {
            Request sent;
            synchronized (this) {
                sent = request;
            }
            if (sent != null) {
                sent.abort();
            }
        }
    }

    /**
     * Registers a request on the session the server opened, if any, before its worker starts: the
     * SDK client already awaits its answer, and fails it as soon as that session is found expired.
     *
     * @param message The message.
     * @param unprocessed What its call learns if it finds the session expired, or null.
     * @return The call, or null if the message is none, or has no such session.
     */
    private synchronized Call register(McpSchema.JSONRPCMessage message, Unprocessed unprocessed) {
        // A call sent before that handshake is answered is one the SDK client made on the expired
        // session: it must run on no other, and is failed as those registered in time.
        String expired = replacing;
        String current = expired != null ? expired : session;
        if (current == null
                || !(message instanceof McpSchema.JSONRPCRequest rpc)
                || McpSchema.METHOD_INITIALIZE.equals(rpc.method())) {
            return null;
        }
        Call call = new Call(current, unprocessed);
        if (expired != null) {
            call.orphan();
        } else {
            calls.add(call);
        }
        return call;
    }

    /** A call ended, sent or not. */
    private void ended(Call call, Unprocessed unprocessed) {
        if (call != null) {
            calls.remove(call);
        }
        if (unprocessed != null) {
            unprocessed.ended.complete(null);
        }
    }

    /**
     * Completes once the SDK client has heard of the last expiry, and started its new handshake: at
     * once if none. Each expiry has its own.
     *
     * @return The signal.
     */
    synchronized CompletableFuture<Void> heard() {
        return heard;
    }

    private void exchange(
            McpSchema.JSONRPCMessage message,
            AtomicReference<Request> active,
            ContextView context,
            Runnable release,
            Exchange answered,
            Call call)
            throws IOException {
        if (call != null) {
            call.start(release);
        }
        if (closed || incoming == null) {
            throw new IOException("MCP transport is not connected");
        }
        boolean initializing =
                message instanceof McpSchema.JSONRPCRequest rpc
                        && McpSchema.METHOD_INITIALIZE.equals(rpc.method());
        if (initializing) {
            McpLegacyHandshake resume = resuming;
            if (resume != null) {
                resuming = null;
                resume((McpSchema.JSONRPCRequest) message, resume, release);
                return;
            }
            // A new handshake, after an expired session too, starts without one, and its
            // notifications/initialized is sent.
            session = null;
            negotiated = null;
            handshake = null;
            resumed.set(false);
        }
        // A reply belongs to the session of the stream that carried the request it answers: sent
        // with a newer one, it would be lost, and the stale call left reading.
        // Likewise a call belongs to the session it was registered with: the SDK client fails it
        // with that session, so it must not run on the next one.
        String sent;
        if (answered != null) {
            sent = answered.session();
        } else {
            sent = call != null ? call.session : getSessionId();
        }
        byte[] bytes = McpMessages.encode(mapper, message, maxMessageBytes);
        Request request =
                new Request(Method.POST, target, McpModernHttpTransport.repeatable(bytes));
        customizer.accept(request);
        String version = negotiated;
        request.getHeaders()
                .set(McpProtocol.VERSION_HEADER, version == null ? versions.getFirst() : version);
        if (sent != null) {
            request.getHeaders().set(McpProtocol.SESSION_HEADER, sent);
        }
        request.getClientInfo()
                .setAcceptedMediaTypes(
                        List.of(
                                new Preference<>(MediaType.APPLICATION_JSON),
                                new Preference<>(MediaType.TEXT_EVENT_STREAM)));
        active.set(request);
        requests.add(request);
        if (closed || Thread.currentThread().isInterrupted()) {
            requests.remove(request);
            request.abort();
            throw new IOException("MCP exchange cancelled");
        }
        Response response = null;
        Disposable.Composite exchangeAnswers = Disposables.composite();
        try {
            if (call != null && !call.send(request)) {
                expired(sent, call, release, null);
            }
            response = client.handle(request);
            if (sent != null && expired(response)) {
                if (sent.equals(owned)) {
                    throw new IOException("MCP session " + sent + " expired");
                }
                expired(sent, call, release, answered);
            }
            if (!response.getStatus().isSuccess()) {
                throw new McpHttpStatusException(
                        "MCP HTTP failure: " + response.getStatus(),
                        response.getStatus().getCode(),
                        response.getStatus().getThrowable());
            }
            if (call != null) {
                call.accept();
            }
            String opened = response.getHeaders().getFirstValue(McpProtocol.SESSION_HEADER, true);
            if (opened != null && owned == null) {
                if (!sessions) {
                    throw new IOException(
                            "MCP session responses need legacy sessions to be turned on");
                }
                if (initializing) {
                    session = opened;
                }
            }
            if (message instanceof McpSchema.JSONRPCNotification
                    || message instanceof McpSchema.JSONRPCResponse) {
                accepted(response);
                return;
            }
            // A handshake, after an expired session too, is the SDK's own: not the call's
            readResponse(
                    response,
                    new Exchange(
                            ((McpSchema.JSONRPCRequest) message).id(),
                            initializing,
                            // Nor is what the call learns of its request that of the calls the
                            // handlers of the server's requests make with this context
                            initializing
                                    ? Context.empty()
                                    : Context.of(context).delete(UNPROCESSED),
                            exchangeAnswers,
                            release,
                            // A handshake opens the session its replies are sent with, if any
                            initializing ? getSessionId() : sent,
                            request,
                            call));
        } finally {
            exchangeAnswers.dispose();
            if (response != null && response.getEntity() != null) {
                response.getEntity().release();
            }
            requests.remove(request);
        }
    }

    /**
     * Whether a response to a message sent with a session id reports that session expired: a {@code
     * 404}, as the 2025-03-26 Streamable HTTP transport specifies, or another HTTP error status the
     * caller's predicate matches, given the JSON-RPC error of its JSON body, if any. A connector
     * error, such as a timeout or a lost connection, is never offered: the server may have
     * processed the request.
     *
     * @param response The response.
     * @return True if it does.
     */
    private boolean expired(Response response) {
        int status = response.getStatus().getCode();
        if (status == 404) {
            return true;
        }
        Predicate<McpLegacyRejection> test = expiry;
        if (test == null
                || !(response.getStatus().isClientError()
                        || response.getStatus().isServerError())) {
            return false;
        }
        Integer code = null;
        String text = null;
        if (response.getEntity() != null
                && response.getEntity().getMediaType() != null
                && MediaType.APPLICATION_JSON.isCompatible(response.getEntity().getMediaType())) {
            // Read as a map: such an error often has a null id, which the SDK's types refuse
            try (InputStream input = response.getEntity().getStream()) {
                if (input != null
                        && mapper.readValue(
                                                McpMessages.utf8(
                                                        McpMessages.read(input, maxMessageBytes)),
                                                MAP)
                                        .get("error")
                                instanceof Map<?, ?> error) {
                    code = error.get("code") instanceof Integer number ? number : null;
                    text = error.get("message") instanceof String message ? message : null;
                }
            } catch (IOException | RuntimeException e) {
                LOGGER.log(Level.FINE, "MCP error body not read", e);
            }
        }
        return test.test(new McpLegacyRejection(status, code, text));
    }

    /**
     * Answers the SDK client's first handshake with what the resumed session negotiated, without
     * asking the server, which initialized that session already. The SDK client requires the
     * server's information: an unknown one is sent blank.
     */
    private void resume(McpSchema.JSONRPCRequest rpc, McpLegacyHandshake resume, Runnable release) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("protocolVersion", resume.protocolVersion());
        result.put("capabilities", mapper.convertValue(resume.capabilities(), MAP));
        result.put(
                "serverInfo",
                resume.serverInfo() == null
                        ? Map.of("name", "", "version", "")
                        : mapper.convertValue(resume.serverInfo(), MAP));
        negotiated = resume.protocolVersion();
        handshake = resume;
        resumed.set(true);
        release.run();
        incoming.apply(
                        Mono.just(
                                new McpSchema.JSONRPCResponse(
                                        McpSchema.JSONRPC_VERSION, rpc.id(), result, null)))
                .block(timeout);
    }

    /**
     * What an {@code initialize} result negotiated, on the modern types. Capabilities or
     * information the modern types can't hold are left out rather than failing the handshake: they
     * are only reported, and the SDK client checks the result itself.
     *
     * @param mapper The JSON mapper.
     * @param version The revision negotiated.
     * @param capabilities The server's capabilities, in any shape the mapper converts, or null.
     * @param serverInfo The server's information, in any shape the mapper converts, or null.
     * @return The handshake.
     */
    public static McpLegacyHandshake handshake(
            McpJsonMapper mapper, String version, Object capabilities, Object serverInfo) {
        return new McpLegacyHandshake(
                version,
                convert(
                        mapper,
                        capabilities,
                        io.modelcontextprotocol.modern.McpSchema.ServerCapabilities.class),
                convert(
                        mapper,
                        serverInfo,
                        io.modelcontextprotocol.modern.McpSchema.Implementation.class));
    }

    /** A value on another type, or null if absent or not convertible. */
    private static <T> T convert(McpJsonMapper mapper, Object value, Class<T> type) {
        if (value == null) {
            return null;
        }
        try {
            return mapper.convertValue(value, type);
        } catch (RuntimeException e) {
            LOGGER.log(Level.FINE, "MCP handshake field not kept: " + type.getSimpleName(), e);
            return null;
        }
    }

    /** A notification, or an answer to a server request, gets an empty acceptance. */
    private static void accepted(Response response) throws IOException {
        if (response.getStatus().getCode() != 202 && response.getStatus().getCode() != 204) {
            throw new IOException("MCP notification must return an empty acceptance response");
        }
        if (response.getEntity() != null
                && response.getEntity().isAvailable()
                && response.getEntity().getSize() != 0) {
            throw new IOException("MCP notification unexpectedly returned an entity");
        }
    }

    /**
     * Fails a message whose session expired, which the server never processed: refused, or not sent
     * as another exchange found the expiry first. If that session is still the current one, it is
     * forgotten and the SDK client told, which initializes again at once. A delayed answer for a
     * session already replaced leaves the replacement alone. Either way, the message's call, if it
     * may be sent again, is told once the SDK client has heard of the last expiry, and started its
     * new handshake: a request finding the session forgotten by another one waits until that one
     * has told the SDK client.
     *
     * <p>That handshake must not be refused for want of a slot: the one this exchange still holds,
     * that of the call a reply answers, whose answer can no longer come, and those of the other
     * calls on that session, such as those a notification follows, are freed first. The SDK client
     * fails all these calls on hearing of the expiry, and their requests are then aborted.
     *
     * @param sent The expired session id.
     * @param finding The call whose request found the expiry, or null for another message.
     * @param release Frees the slot of this exchange.
     * @param answered The call the message, a reply, answers, or null.
     */
    private void expired(String sent, Call finding, Runnable release, Exchange answered)
            throws IOException {
        // Told before the SDK client fails the call, which may then be sent again
        Unprocessed unprocessed = finding == null ? null : finding.unprocessed;
        if (unprocessed != null) {
            unprocessed.found = true;
        }
        release.run();
        if (answered != null) {
            answered.release().run();
        }
        boolean current;
        CompletableFuture<Void> told;
        List<Call> stale = new ArrayList<>();
        // At once, for register(): a call is either orphaned here or not on that session
        synchronized (this) {
            for (Call call : calls) {
                if (call != finding && sent.equals(call.session) && call.orphan()) {
                    stale.add(call);
                }
            }
            current = sent.equals(session);
            if (current) {
                replacing = sent;
                session = null;
                negotiated = null;
                handshake = null;
                heard = new CompletableFuture<>();
            }
            told = heard;
        }
        var expired = new McpTransportSessionNotFoundException(sent);
        try {
            if (current) {
                exceptionHandler.accept(expired);
            }
        } finally {
            if (current) {
                told.complete(null);
            }
            if (unprocessed != null) {
                told.whenComplete((done, failure) -> unprocessed.ready.complete(null));
            }
            if (answered != null) {
                answered.request().abort();
            }
            Duration wait = timeout.compareTo(REFUSAL_WAIT) < 0 ? timeout : REFUSAL_WAIT;
            stale.forEach(call -> call.abort(wait));
        }
        throw new IOException("MCP session " + sent + " expired", expired);
    }

    private void readResponse(Response response, Exchange exchange) throws IOException {
        if (response.getEntity() == null || response.getEntity().getMediaType() == null) {
            throw new IOException("Missing MCP response entity or media type");
        }
        MediaType mediaType = response.getEntity().getMediaType();
        InputStream stream = response.getEntity().getStream();
        if (stream == null) {
            throw new IOException("MCP response without content");
        }
        try (InputStream input = stream) {
            if (MediaType.APPLICATION_JSON.isCompatible(mediaType)) {
                if (!deliver(
                        McpSchema.deserializeJsonRpcMessage(
                                mapper, McpMessages.utf8(McpMessages.read(input, maxMessageBytes))),
                        exchange)) {
                    throw new IOException("MCP JSON response must contain the correlated response");
                }
            } else if (MediaType.TEXT_EVENT_STREAM.isCompatible(mediaType)) {
                readEvents(input, exchange);
            } else {
                throw new IOException("Unsupported MCP response media type: " + mediaType);
            }
        }
    }

    private void readEvents(InputStream input, Exchange exchange) throws IOException {
        Reader decoded =
                new InputStreamReader(
                        input,
                        StandardCharsets.UTF_8
                                .newDecoder()
                                .onMalformedInput(CodingErrorAction.REPORT));
        try (var events = new EventStreamReader(new LineBudgetReader(decoded, maxMessageBytes))) {
            events.setMaxEventSize(maxMessageBytes);
            ServerSentEvent event;
            while ((event = events.readEvent()) != null) {
                if (event.getData() != null
                        && !event.getData().isEmpty()
                        && deliver(
                                McpSchema.deserializeJsonRpcMessage(mapper, event.getData()),
                                exchange)) {
                    return;
                }
            }
            throw new IOException("MCP SSE ended before the correlated response");
        }
    }

    private boolean deliver(McpSchema.JSONRPCMessage message, Exchange exchange)
            throws IOException {
        if (message instanceof McpSchema.JSONRPCResponse rpc
                && !Objects.equals(exchange.id(), rpc.id())) {
            throw new IOException("MCP response id does not match its HTTP request");
        }
        if (message instanceof McpSchema.JSONRPCRequest request) {
            // Answered, or refused, on its own exchange, without holding up the stream: by the
            // handler of a declared capability, with the context of the call this stream answers.
            // Its handler is cancelled once the call is answered or this exchange ends: the server
            // no longer awaits it.
            exchange.answers()
                    .add(
                            answers.answer(
                                    request, exchange.context(), reply -> send(reply, exchange)));
            return false;
        }
        if (exchange.initializing()
                && message instanceof McpSchema.JSONRPCResponse rpc
                && rpc.result() instanceof java.util.Map<?, ?> result
                && result.get("protocolVersion") instanceof String version
                && versions.contains(version)) {
            negotiated = version;
            handshake =
                    handshake(
                            mapper, version, result.get("capabilities"), result.get("serverInfo"));
        }
        if (exchange.initializing() && message instanceof McpSchema.JSONRPCResponse) {
            // Before the SDK client hears of it, and sends calls on the new session
            synchronized (this) {
                replacing = null;
            }
        }
        if (message instanceof McpSchema.JSONRPCResponse) {
            // The call is answered: its handlers left are cancelled, freeing their places, and its
            // slot is free, for the call its caller may make next.
            exchange.answers().dispose();
            // Answered, it is left out of an expiry found before its exchange ends
            if (exchange.call() != null) {
                calls.remove(exchange.call());
            }
            exchange.release().run();
        }
        incoming.apply(Mono.just(message)).block(timeout);
        return message instanceof McpSchema.JSONRPCResponse;
    }

    @Override
    public <T> T unmarshalFrom(Object data, TypeRef<T> type) {
        return mapper.convertValue(data, type);
    }

    @Override
    public Mono<Void> closeGracefully() {
        return Mono.fromCallable(
                        () -> {
                            closed = true;
                            answers.close();
                            requests.forEach(Request::abort);
                            try {
                                workers.close();
                                if (!resumes) {
                                    deleteSession();
                                }
                            } finally {
                                replies.close();
                            }
                            return Boolean.TRUE;
                        })
                .then();
    }

    /**
     * Ends the session on the server, if one is open; a server may refuse, which is fine. The
     * exchange runs on its own thread, aborted at the request timeout, so that a stalled server
     * never holds up the close.
     */
    private void deleteSession() {
        String open = session;
        session = null;
        if (open == null) {
            return;
        }
        Request request = new Request(Method.DELETE, target);
        customizer.accept(request);
        request.getHeaders().set(McpProtocol.SESSION_HEADER, open);
        String version = negotiated;
        if (version != null) {
            request.getHeaders().set(McpProtocol.VERSION_HEADER, version);
        }
        Thread exchange =
                Thread.ofVirtual()
                        .name("mcp-session-delete")
                        .start(
                                () -> {
                                    Response response = null;
                                    try {
                                        response = client.handle(request);
                                    } catch (RuntimeException e) {
                                        LOGGER.log(Level.FINE, "MCP session not deleted", e);
                                    } finally {
                                        if (response != null && response.getEntity() != null) {
                                            response.getEntity().release();
                                        }
                                    }
                                });
        try {
            if (!exchange.join(timeout)) {
                LOGGER.log(Level.FINE, "MCP session deletion timed out");
                request.abort();
                exchange.interrupt();
            }
        } catch (InterruptedException e) {
            request.abort();
            exchange.interrupt();
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Hands the event parser at most one line per read and charges the UTF-8 bytes of each line it
     * takes. The parser only asks for a line until the correlated response is complete, so earlier
     * comments count against the budget, while bytes decoded ahead of a complete response don't.
     */
    private static final class LineBudgetReader extends Reader {
        private final Reader input;
        private final char[] buffer = new char[8192];
        private int position;
        private int limit;
        private long remaining;

        private LineBudgetReader(Reader input, int bytes) {
            this.input = input;
            remaining = bytes;
        }

        @Override
        public int read(char[] target, int offset, int length) throws IOException {
            if (length == 0) {
                return 0;
            }
            if (position == limit) {
                position = 0;
                limit = Math.max(0, input.read(buffer, 0, buffer.length));
                if (limit == 0) {
                    return -1;
                }
            }
            int count = 0;
            char c = 0;
            while (count < length && position < limit && c != '\n' && c != '\r') {
                c = buffer[position++];
                remaining -= utf8Length(c);
                if (remaining < 0) {
                    throw new IOException("MCP response byte budget exceeded");
                }
                target[offset + count++] = c;
            }
            return count;
        }

        /** Surrogates count 2 bytes each, the 4 bytes of their supplementary character. */
        private static int utf8Length(char c) {
            if (c < 0x80) {
                return 1;
            }
            return c < 0x800 || Character.isSurrogate(c) ? 2 : 3;
        }

        @Override
        public void close() throws IOException {
            input.close();
        }
    }
}
