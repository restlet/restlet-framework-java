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
import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.spec.McpSchema;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.restlet.ext.mcp.McpClientAdapter;
import org.restlet.ext.mcp.internal.McpLegacyEdge;
import reactor.core.Disposable;
import reactor.core.Disposables;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;
import reactor.util.context.ContextView;

/**
 * Answers the requests a legacy server sends a client: {@code roots/list}, {@code
 * sampling/createMessage} and {@code elicitation/create}, each only if the client declared its
 * capability in {@code initialize} and has its handler. A {@code ping} gets an empty result at
 * once. A sampling request offering tools, or an elicitation of a mode not declared, is refused
 * with invalid params once the capability is declared; any other request is refused as not found.
 *
 * <p>A handler runs on a virtual thread of its own, never on the thread reading the stream that
 * carried the request, and within the request timeout. Its {@link Mono} is subscribed with the
 * Reactor context the answer is subscribed with. A handler failing with an {@link McpException}
 * answers with its JSON-RPC error; another failure, an empty {@link Mono} or a timeout with an
 * internal error that names no detail, logged at {@code FINE}.
 *
 * <p>At most as many requests as the client makes calls at once are answered at a time: past it, a
 * request is refused at once with an internal error, without running its handler, so a server can't
 * start handlers (and their model calls) without bound. A request no handler answers takes no
 * place: it is answered at once, a {@code ping} with an empty result, any other with a refusal. As
 * many such replies and refusals at most are sent at a time; past both, a request is dropped,
 * logged at {@code FINE}, and the server's own timeout applies. A place is freed once the reply is
 * sent, or when the call whose stream carried the request is answered or its exchange ends: a
 * handler still running then is cancelled, and nothing is sent, as the server no longer waits.
 * Cancelling a handler interrupts its thread, if it still runs there: a handler that blocks, or
 * whose {@link Mono} goes on elsewhere, must stop on interruption or cancellation, or its work goes
 * on past the place it freed. A reply already being sent then goes on, holding a reply slot of the
 * transport. The transport is sized for the usual case, one slot per answer, per refusal and per
 * reply whose exchange just ended: a reply finding no slot is dropped, logged at {@code FINE}, and
 * the server's own timeout applies. Closing the client cancels everything.
 */
final class McpLegacyAnswers {
    private static final Logger LOGGER = Logger.getLogger(McpLegacyAnswers.class.getName());

    private static final TypeRef<Map<String, Object>> MAP = new TypeRef<>() {};

    /**
     * The handlers' threads: one virtual thread each, no shared pool to exhaust. An executor
     * service, so that cancelling a handler interrupts its thread.
     */
    private static final Scheduler HANDLERS =
            Schedulers.fromExecutorService(
                    Executors.newThreadPerTaskExecutor(
                            Thread.ofVirtual().name("restlet-mcp-legacy-answer").factory()),
                    "restlet-mcp-legacy-answer");

    private final McpJsonMapper mapper = McpJsonDefaults.getMapper();
    private final McpLegacyEdge.Answers answers;
    private final Duration timeout;
    private final Semaphore running;
    private final Semaphore refusing;
    private final Disposable.Composite pending = Disposables.composite();

    /**
     * @param answers What the client declared, and the handlers.
     * @param timeout The time limit of a handler.
     * @param maxAnswers The most requests answered at a time, and the most refused at a time: the
     *     transport has three times as many reply slots, for as many replies whose exchange just
     *     ended too.
     */
    McpLegacyAnswers(McpLegacyEdge.Answers answers, Duration timeout, int maxAnswers) {
        this.answers = Objects.requireNonNull(answers, "answers");
        this.timeout = Objects.requireNonNull(timeout, "timeout");
        running = new Semaphore(maxAnswers);
        refusing = new Semaphore(maxAnswers);
    }

    /**
     * Answers a request of the server, and sends the response, unless too many are being answered
     * already: the request is then refused at once.
     *
     * @param request The request.
     * @param context The Reactor context the handler gets.
     * @param reply Sends the response.
     * @return What cancels the handler, if it hasn't answered yet, and frees its place: a reply
     *     being sent goes on.
     */
    Disposable answer(
            McpSchema.JSONRPCRequest request,
            ContextView context,
            Function<McpSchema.JSONRPCResponse, Mono<Void>> reply) {
        if (pending.isDisposed()) {
            // Closing: the request is dropped, as the transport no longer replies.
            return Disposables.disposed();
        }
        Mono<Void> answered;
        Sinks.Empty<Void> ended = Sinks.empty();
        Runnable free = () -> {};
        Supplier<Mono<?>> handler = handler(request);
        if (handler != null && running.tryAcquire()) {
            AtomicBoolean held = new AtomicBoolean(true);
            free =
                    () -> {
                        if (held.compareAndSet(true, false)) {
                            running.release();
                        }
                    };
            Runnable release = free;
            answered =
                    answer(request)
                            .contextWrite(context)
                            // Cancels the handler only: once answered, the reply is sent.
                            .takeUntilOther(ended.asMono())
                            .flatMap(reply)
                            .doFinally(signal -> release.run());
        } else if (refusing.tryAcquire()) {
            // A request no handler answers, ping included, is answered at once without a place
            answered =
                    Mono.defer(
                                    () ->
                                            reply.apply(
                                                    handler == null
                                                            ? immediate(request)
                                                            : refusal(
                                                                    request,
                                                                    McpSchema.ErrorCodes
                                                                            .INTERNAL_ERROR,
                                                                    "Too many requests at once")))
                            .doFinally(signal -> refusing.release());
        } else {
            LOGGER.log(Level.FINE, "MCP server request dropped: too many at once");
            return Disposables.disposed();
        }
        var self = new AtomicReference<Disposable>();
        Disposable subscription =
                answered.doFinally(
                                signal -> {
                                    Disposable done = self.get();
                                    if (done != null) {
                                        pending.remove(done);
                                    }
                                })
                        .subscribe(
                                null,
                                error ->
                                        LOGGER.log(
                                                Level.FINE,
                                                "MCP server request not answered",
                                                error));
        self.set(subscription);
        if (!pending.add(subscription) || subscription.isDisposed()) {
            // Closed already, or done already
            pending.remove(subscription);
            subscription.dispose();
        }
        // The exchange's end frees the place at once: a reply still being sent holds a reply slot
        Runnable freed = free;
        return () -> {
            ended.tryEmitEmpty();
            freed.run();
        };
    }

    private static McpSchema.JSONRPCResponse refusal(
            McpSchema.JSONRPCRequest request, int code, String message) {
        return new McpSchema.JSONRPCResponse(
                McpSchema.JSONRPC_VERSION,
                request.id(),
                null,
                new McpSchema.JSONRPCResponse.JSONRPCError(code, message, null));
    }

    /** Cancels the answers still running, and refuses none after: the client is closing. */
    void close() {
        pending.dispose();
    }

    /**
     * Answers a request of the server, never failing: a refusal or a failure is an error response.
     *
     * @param request The request.
     * @return The response to send back.
     */
    Mono<McpSchema.JSONRPCResponse> answer(McpSchema.JSONRPCRequest request) {
        Supplier<Mono<?>> handler = handler(request);
        if (handler == null) {
            return Mono.fromSupplier(() -> immediate(request));
        }
        return Mono.defer(handler::get)
                .subscribeOn(HANDLERS)
                .timeout(timeout)
                .switchIfEmpty(
                        Mono.error(
                                () ->
                                        new IllegalStateException(
                                                "The "
                                                        + request.method()
                                                        + " handler completed without a result")))
                .map(
                        result ->
                                new McpSchema.JSONRPCResponse(
                                        McpSchema.JSONRPC_VERSION,
                                        request.id(),
                                        mapper.convertValue(result, MAP),
                                        null))
                .onErrorResume(
                        error ->
                                Mono.just(
                                        new McpSchema.JSONRPCResponse(
                                                McpSchema.JSONRPC_VERSION,
                                                request.id(),
                                                null,
                                                error(request, error))));
    }

    /**
     * The response to a request no handler answers, sent at once: an empty result to {@code ping},
     * as the receiver of a ping must answer promptly; invalid params for a request of a declared
     * capability that the client can't take (see {@link #invalid}); not found otherwise.
     *
     * @param request The request.
     * @return The response.
     */
    private McpSchema.JSONRPCResponse immediate(McpSchema.JSONRPCRequest request) {
        if (McpSchema.METHOD_PING.equals(request.method())) {
            return new McpSchema.JSONRPCResponse(
                    McpSchema.JSONRPC_VERSION, request.id(), Map.of(), null);
        }
        String invalid = invalid(request);
        return invalid != null
                ? refusal(request, McpSchema.ErrorCodes.INVALID_PARAMS, invalid)
                : refusal(
                        request,
                        McpSchema.ErrorCodes.METHOD_NOT_FOUND,
                        "Method not found: " + request.method());
    }

    /**
     * Why a request of a declared capability can't be answered, or null if it can or the capability
     * isn't declared. A sampling request offering tools: the client never declares {@code
     * sampling.tools}, as neither the modern nor the legacy types of the SDK hold tools, a tool
     * choice or tool use content, so the server mustn't send one, and it's refused rather than
     * answered without its tools. An elicitation of a mode not declared, or unknown, which the
     * revision {@code 2025-11-25} refuses with invalid params once elicitation is declared. A URL
     * elicitation without its {@code elicitationId}, or with a blank one.
     *
     * @param request The request.
     * @return The reason, or null.
     */
    private String invalid(McpSchema.JSONRPCRequest request) {
        var declared = answers.capabilities();
        Map<?, ?> params = request.params() instanceof Map<?, ?> map ? map : Map.of();
        switch (request.method()) {
            case McpSchema.METHOD_SAMPLING_CREATE_MESSAGE -> {
                if (declared.supportsSampling()
                        && (params.get("tools") != null || params.get("toolChoice") != null)) {
                    return "Tool use in sampling is not supported: sampling.tools isn't declared";
                }
            }
            case McpSchema.METHOD_ELICITATION_CREATE -> {
                Object mode =
                        Objects.requireNonNullElse(
                                params.get("mode"),
                                io.modelcontextprotocol.modern.McpSchema.ElicitFormRequest.MODE);
                if (declared.elicitation() != null
                        && !(io.modelcontextprotocol.modern.McpSchema.ElicitFormRequest.MODE.equals(
                                        mode)
                                && declared.supportsElicitationForm())
                        && !(io.modelcontextprotocol.modern.McpSchema.ElicitUrlRequest.MODE.equals(
                                        mode)
                                && declared.supportsElicitationUrl())) {
                    return "Elicitation mode not declared: " + mode;
                }
                if (io.modelcontextprotocol.modern.McpSchema.ElicitUrlRequest.MODE.equals(mode)
                        && declared.supportsElicitationUrl()
                        && elicitationId(params) == null) {
                    return "Missing elicitationId";
                }
            }
            default -> {
                // None.
            }
        }
        return null;
    }

    /**
     * What answers a request: the handler of a declared capability, the mode of an elicitation
     * included, unless the request is {@link #invalid}.
     *
     * @param request The request.
     * @return Calls the handler, or null if none answers the request.
     */
    private Supplier<Mono<?>> handler(McpSchema.JSONRPCRequest request) {
        var declared = answers.capabilities();
        Map<?, ?> params = request.params() instanceof Map<?, ?> map ? map : Map.of();
        switch (request.method()) {
            case McpSchema.METHOD_ROOTS_LIST -> {
                if (declared.supportsRoots() && answers.roots() != null) {
                    return () -> answers.roots().get();
                }
            }
            case McpSchema.METHOD_SAMPLING_CREATE_MESSAGE -> {
                if (declared.supportsSampling()
                        && answers.sampling() != null
                        && params.get("tools") == null
                        && params.get("toolChoice") == null) {
                    return () ->
                            answers.sampling()
                                    .apply(
                                            params(
                                                    request,
                                                    io.modelcontextprotocol.modern.McpSchema
                                                            .CreateMessageRequest.class));
                }
            }
            case McpSchema.METHOD_ELICITATION_CREATE -> {
                Object mode = params.get("mode");
                if (io.modelcontextprotocol.modern.McpSchema.ElicitUrlRequest.MODE.equals(mode)) {
                    String id = elicitationId(params);
                    if (declared.supportsElicitationUrl() && answers.url() != null && id != null) {
                        return () -> answers.url().elicit(url(request, id));
                    }
                } else if ((mode == null
                                || io.modelcontextprotocol.modern.McpSchema.ElicitFormRequest.MODE
                                        .equals(mode))
                        && declared.supportsElicitationForm()
                        && answers.form() != null) {
                    return () ->
                            answers.form()
                                    .elicit(
                                            params(
                                                    request,
                                                    io.modelcontextprotocol.modern.McpSchema
                                                            .ElicitFormRequest.class));
                }
            }
            default -> {
                // None.
            }
        }
        return null;
    }

    /**
     * A URL elicitation on the modern type, which has no {@code elicitationId}: the server's,
     * required and not blank, is kept in its {@code _meta}, under {@link
     * McpClientAdapter#LEGACY_ELICITATION_ID}.
     */
    private io.modelcontextprotocol.modern.McpSchema.ElicitUrlRequest url(
            McpSchema.JSONRPCRequest request, String id) {
        var url = params(request, io.modelcontextprotocol.modern.McpSchema.ElicitUrlRequest.class);
        Map<String, Object> meta = new LinkedHashMap<>();
        if (url.meta() != null) {
            meta.putAll(url.meta());
        }
        meta.put(McpClientAdapter.LEGACY_ELICITATION_ID, id);
        return new io.modelcontextprotocol.modern.McpSchema.ElicitUrlRequest(
                url.message(), url.url(), meta);
    }

    /** A URL elicitation's {@code elicitationId}, or null if missing or blank. */
    private static String elicitationId(Map<?, ?> params) {
        return params.get("elicitationId") instanceof String id && !id.isBlank() ? id : null;
    }

    /** The request's params on the modern type, or an invalid params error. */
    private <T> T params(McpSchema.JSONRPCRequest request, Class<T> type) {
        try {
            return mapper.convertValue(
                    request.params() == null ? Map.of() : request.params(), type);
        } catch (RuntimeException e) {
            throw new McpException(
                    McpSchema.ErrorCodes.INVALID_PARAMS, "Invalid params of " + request.method());
        }
    }

    /** The error a failure answers with: its own JSON-RPC error, or an internal one. */
    private static McpSchema.JSONRPCResponse.JSONRPCError error(
            McpSchema.JSONRPCRequest request, Throwable failure) {
        if (failure instanceof McpException mcp && mcp.error().code() != null) {
            return new McpSchema.JSONRPCResponse.JSONRPCError(
                    mcp.error().code(),
                    Objects.requireNonNullElse(mcp.error().message(), "Error"),
                    mcp.error().data());
        }
        LOGGER.log(Level.FINE, "MCP server request " + request.method() + " not answered", failure);
        return new McpSchema.JSONRPCResponse.JSONRPCError(
                McpSchema.ErrorCodes.INTERNAL_ERROR,
                failure instanceof TimeoutException ? "Timed out" : "Internal error",
                null);
    }
}
