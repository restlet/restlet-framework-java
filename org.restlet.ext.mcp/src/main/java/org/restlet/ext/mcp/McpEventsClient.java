/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.modern.JsonRpc;
import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.ToolParamHeaderAnnotations;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;
import org.restlet.ext.mcp.internal.McpModernHttpTransport;
import org.restlet.ext.mcp.internal.McpServerErrorException;
import org.restlet.util.ReconnectListener;
import org.restlet.util.ReconnectPolicy;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;

/**
 * The client side of the Events extension ({@link McpEvents#EXTENSION_ID}, SEP-3415) of MCP
 * revision {@link McpProtocol#MODERN_VERSION}: {@code events/list}, {@code events/poll}, {@code
 * events/stream} resumed from its cursor after a drop, and webhook subscriptions, whose deliveries
 * an {@link McpWebhookReceiver} verifies and answers.
 *
 * <p>Arguments the event types annotate with {@code x-mcp-header} are mirrored into {@code
 * Mcp-Param-*} headers. A request the server answers with {@code HeaderMismatch} is sent once more
 * after listing the types again, as SEP-3415 advises, with the headers the current {@code
 * inputSchema} calls for; a second mismatch fails the request.
 *
 * <p>Obtained from {@link McpClientAdapter#getEventsClient()}, which owns its lifecycle; over HTTP
 * only. Experimental.
 */
public final class McpEventsClient {
    private static final TypeRef<Map<String, Object>> MAP = new TypeRef<>() {};
    private static final String META = "_meta";
    private static final String NAME = "name";
    private static final String CURSOR = "cursor";
    private static final String ARGUMENTS = "arguments";

    /** The most pages of {@code events/list} followed, against a server cycling its cursors. */
    private static final int MAX_LIST_PAGES = 1_000;

    private static final Logger LOGGER = Logger.getLogger(McpEventsClient.class.getName());

    /**
     * The tombstone a {@code HeaderMismatch} leaves for a type the server no longer lists, or lists
     * with invalid annotations: requests about it are sent without {@code Mcp-Param-*} headers
     * rather than listing the types again, until a listing has it again.
     */
    private static final ToolParamHeaderAnnotations NO_ANNOTATIONS =
            ToolParamHeaderAnnotations.parse(
                    McpSchema.Tool.builder("event", Map.of("type", "object")).build());

    private final McpModernHttpTransport transport;
    private final McpJsonMapper mapper;
    private final Map<String, Object> capabilities;
    private final AtomicLong ids = new AtomicLong();

    /** The {@code x-mcp-header} annotations of each event type listed, by name, and tombstones. */
    private final Map<String, ToolParamHeaderAnnotations> annotations = new ConcurrentHashMap<>();

    McpEventsClient(McpModernHttpTransport transport, McpJsonMapper mapper) {
        this.transport = transport;
        this.mapper = mapper;
        this.capabilities =
                Map.of("extensions", Map.of(McpEvents.EXTENSION_ID, Map.<String, Object>of()));
    }

    /**
     * Reads the server's settings of the extension in {@code server/discover}, such as {@code
     * listChanged}.
     *
     * @return The settings, or empty when the server doesn't offer the extension.
     */
    public Mono<Map<String, Object>> getExtension() {
        return result("server/discover", Map.of(), null, false)
                .flatMap(
                        discovered -> {
                            if (discovered.get("capabilities") instanceof Map<?, ?> capabilities
                                    && capabilities.get("extensions") instanceof Map<?, ?> all
                                    && all.get(McpEvents.EXTENSION_ID) instanceof Map<?, ?> own) {
                                return Mono.just(mapper.convertValue(own, MAP));
                            }
                            return Mono.empty();
                        });
    }

    /**
     * Lists the event types the server offers this client, with {@code events/list}, following its
     * {@code nextCursor} through every page.
     *
     * @return The types, each with the delivery modes offered.
     */
    public Mono<List<McpEventType>> list() {
        return page(null)
                .expand(
                        listed ->
                                listed.get("nextCursor") instanceof String next && !next.isEmpty()
                                        ? page(next)
                                        : Mono.empty())
                .take(MAX_LIST_PAGES)
                .concatMapIterable(
                        listed -> {
                            List<McpEventType> types = new ArrayList<>();
                            if (listed.get("events") instanceof List<?> descriptors) {
                                for (Object descriptor : descriptors) {
                                    McpEventType type =
                                            annotated(type(mapper.convertValue(descriptor, MAP)));
                                    if (type != null) {
                                        types.add(type);
                                    }
                                }
                            }
                            return types;
                        })
                .collectList()
                .map(List::copyOf);
    }

    private Mono<Map<String, Object>> page(String cursor) {
        Map<String, Object> params = new LinkedHashMap<>();
        if (cursor != null) {
            params.put(CURSOR, cursor);
        }
        return result("events/list", params, null, false);
    }

    /**
     * Keeps the {@code x-mcp-header} annotations of a type, which mirror its arguments into {@code
     * Mcp-Param-*} headers; a type whose annotations are invalid is left out, as SEP-3415 says.
     */
    private McpEventType annotated(McpEventType type) {
        ToolParamHeaderAnnotations parsed =
                ToolParamHeaderAnnotations.parse(
                        McpSchema.Tool.builder(
                                        "event",
                                        type.inputSchema() == null
                                                ? Map.of("type", "object")
                                                : type.inputSchema())
                                .build());
        if (!parsed.isValid()) {
            LOGGER.warning(
                    () ->
                            "Leaving out the MCP event type "
                                    + type.name()
                                    + ": invalid "
                                    + ToolParamHeaderAnnotations.KEYWORD
                                    + " annotations");
            annotations.remove(type.name());
            return null;
        }
        annotations.put(type.name(), parsed);
        return type;
    }

    /**
     * The {@code Mcp-Param-*} headers of a request about an event type, from the annotations {@link
     * #list()} read, listing the types first when none were read for it.
     */
    private Mono<Map<String, String>> headers(String name, Object arguments) {
        if (name == null || !(arguments instanceof Map<?, ?> given) || given.isEmpty()) {
            return Mono.just(Map.of());
        }
        ToolParamHeaderAnnotations known = annotations.get(name);
        Mono<ToolParamHeaderAnnotations> parsed =
                known != null
                        ? Mono.just(known)
                        : list().onErrorResume(_ -> Mono.empty())
                                .then(Mono.fromSupplier(() -> annotations.get(name)));
        return parsed.map(
                        found -> {
                            Map<String, Object> values = mapper.convertValue(given, MAP);
                            Map<String, String> headers = new LinkedHashMap<>();
                            for (ToolParamHeaderAnnotations.Annotation annotation : found.valid()) {
                                String value =
                                        McpTasksClient.headerValue(
                                                McpTasksClient.argument(values, annotation.path()));
                                if (value != null) {
                                    headers.put(annotation.name(), value);
                                }
                            }
                            return headers;
                        })
                .defaultIfEmpty(Map.of());
    }

    @SuppressWarnings("unchecked")
    private static McpEventType type(Map<String, Object> descriptor) {
        Set<McpEventMode> modes = EnumSet.noneOf(McpEventMode.class);
        if (descriptor.get("delivery") instanceof List<?> delivery) {
            for (McpEventMode mode : McpEventMode.values()) {
                if (delivery.contains(mode.wireName())) {
                    modes.add(mode);
                }
            }
        }
        return new McpEventType(
                (String) descriptor.get(NAME),
                (String) descriptor.get("description"),
                (Map<String, Object>) descriptor.get("inputSchema"),
                (Map<String, Object>) descriptor.get("payloadSchema"),
                modes.isEmpty() ? EnumSet.of(McpEventMode.POLL) : modes,
                (Map<String, Object>) descriptor.get(META),
                null);
    }

    /**
     * Polls for the events after a cursor, with {@code events/poll}.
     *
     * @param name The event name.
     * @param arguments The subscription arguments, or null.
     * @param cursor The cursor of the previous poll, or null to start from now.
     * @param maxEvents The most events wanted, or null for the server's default.
     * @return The page: its events, without cursors of their own, the cursor to poll from next, and
     *     the server's {@code nextPollMs}.
     */
    public Mono<McpEventPage> poll(
            String name, Map<String, ?> arguments, String cursor, Integer maxEvents) {
        Map<String, Object> params = params(name, arguments, cursor);
        if (maxEvents != null) {
            params.put("maxEvents", maxEvents);
        }
        return result("events/poll", params, name, false)
                .map(
                        page -> {
                            List<McpEvent> events = new ArrayList<>();
                            boolean malformed = false;
                            if (page.get("events") instanceof List<?> listed) {
                                for (Object each : listed) {
                                    McpEvent event = event(mapper.convertValue(each, MAP));
                                    if (event == null) {
                                        // Skipped as a gap rather than failing every poll.
                                        malformed = true;
                                    } else {
                                        events.add(event);
                                    }
                                }
                            }
                            return new McpEventPage(
                                    events,
                                    (String) page.get(CURSOR),
                                    malformed || Boolean.TRUE.equals(page.get("truncated")),
                                    Boolean.TRUE.equals(page.get("hasMore")),
                                    page.get("nextPollMs") instanceof Number next
                                            ? next.longValue()
                                            : null,
                                    null);
                        });
    }

    /**
     * Streams events with {@code events/stream}, opening it again from the last cursor received
     * when it drops or the server ends it gracefully, as a policy says. A JSON-RPC error answering
     * the request ends the stream, ResourceExhausted excepted, which is retried as a drop. After a
     * HeaderMismatch, each connection is opened once more with the types listed afresh. The cursor
     * moves as notices are handed to the subscriber, so that a drop never loses one waiting for
     * demand; a subscriber slower than three heartbeats makes the stream reconnect, without loss.
     * Cancelling the stream closes it.
     *
     * @param name The event name.
     * @param arguments The subscription arguments, or null.
     * @param cursor Where to start, or null to start from now.
     * @param policy When to open the stream again.
     * @param listener Told of connections, drops and the end of attempts, or null.
     * @return The notices, completing after a {@link McpEventNotice.Terminated} or when the policy
     *     gives up after a graceful end; failing when it gives up after a failure, on a JSON-RPC
     *     error other than ResourceExhausted, or once the client adapter stops.
     */
    public Flux<McpEventNotice> stream(
            String name,
            Map<String, ?> arguments,
            String cursor,
            ReconnectPolicy policy,
            ReconnectListener listener) {
        Objects.requireNonNull(name, NAME);
        Objects.requireNonNull(policy, "policy");
        ReconnectListener told = listener == null ? ReconnectListener.NONE : listener;
        return Flux.defer(
                () -> {
                    Resume state = new Resume(cursor);
                    return Flux.defer(() -> once(name, arguments, state, told))
                            .onErrorResume(
                                    McpEventsClient::isHeaderMismatch,
                                    _ ->
                                            refresh(name)
                                                    .thenMany(
                                                            Flux.defer(
                                                                    () ->
                                                                            once(
                                                                                    name, arguments,
                                                                                    state, told))))
                            .retryWhen(
                                    Retry.from(
                                            signals ->
                                                    signals.concatMap(
                                                            signal ->
                                                                    transport.isClosed()
                                                                            ? closed(
                                                                                    state,
                                                                                    told,
                                                                                    signal
                                                                                            .failure())
                                                                            : again(
                                                                                    state,
                                                                                    policy,
                                                                                    told,
                                                                                    signal
                                                                                            .failure()))))
                            .onErrorResume(GracefulEnd.class, _ -> Flux.empty())
                            .takeUntil(McpEventNotice.Terminated.class::isInstance)
                            // The cursor moves once a notice is handed over, never before: one
                            // waiting for demand when the connection drops is received again.
                            .doOnNext(notice -> track(notice, state, told));
                });
    }

    /** The server ended a stream gracefully, such as at its credential's expiry. */
    private static final class GracefulEnd extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private GracefulEnd() {
            super("The event stream ended", null, false, false);
        }
    }

    /** The state of a stream across its connections. */
    private static final class Resume {
        private volatile String cursor;
        private final AtomicInteger attempts = new AtomicInteger();
        private volatile boolean connected;

        private Resume(String cursor) {
            this.cursor = cursor;
        }
    }

    /** Ends a stream whose client stopped: no attempt can follow on its transport. */
    private static Mono<Long> closed(Resume state, ReconnectListener listener, Throwable failure) {
        IOException stopped = new IOException("The MCP client is stopped", failure);
        if (state.connected) {
            state.connected = false;
            listener.onDisconnect(failure instanceof GracefulEnd ? null : failure);
        }
        listener.onGiveUp(stopped);
        return Mono.error(stopped);
    }

    /**
     * Waits before the next attempt, or fails or ends the stream as the policy says. A JSON-RPC
     * error answering the request is the server's final answer, unless it is ResourceExhausted or
     * came with a 5xx status: those, HTTP statuses and transport failures go to the policy.
     */
    private static Mono<Long> again(
            Resume state, ReconnectPolicy policy, ReconnectListener listener, Throwable failure) {
        if (failure instanceof McpException e
                && !(failure instanceof McpServerErrorException)
                && e.error().code() != McpEventErrors.RESOURCE_EXHAUSTED) {
            if (state.connected) {
                state.connected = false;
                listener.onDisconnect(failure);
            }
            listener.onGiveUp(failure);
            return Mono.error(failure);
        }
        if (state.connected) {
            state.connected = false;
            listener.onDisconnect(failure instanceof GracefulEnd ? null : failure);
        }
        int attempt = state.attempts.incrementAndGet();
        // A graceful end is judged as a normal end.
        Throwable judged = failure instanceof GracefulEnd ? null : failure;
        if (!policy.shouldRetry(attempt, judged)) {
            listener.onGiveUp(judged);
            return Mono.error(failure);
        }
        return Mono.delay(policy.delay(attempt));
    }

    /** One {@code events/stream} request, from the state's cursor. */
    private Flux<McpEventNotice> once(
            String name, Map<String, ?> arguments, Resume state, ReconnectListener listener) {
        Map<String, Object> params = params(name, arguments, state.cursor);
        long id = ids.incrementAndGet();
        boolean[] responded = {false};
        long[] heartbeat = {0};
        return headers(name, params.get(ARGUMENTS))
                .flatMapMany(headers -> send("events/stream", params, name, true, id, headers))
                .concatMap(
                        message -> {
                            if (message instanceof JsonRpc.JSONRPCResponse response) {
                                if (!McpModernHttpTransport.sameId(response.id(), id)) {
                                    return Flux.empty();
                                }
                                if (response.error() != null) {
                                    return Flux.error(new McpException(response.error()));
                                }
                                // A graceful end: opened again from the cursor.
                                responded[0] = true;
                                return Flux.empty();
                            }
                            if (message instanceof JsonRpc.JSONRPCNotification notification) {
                                McpEventNotice notice = notice(notification, state);
                                if (notice == null) {
                                    return Flux.empty();
                                }
                                return Flux.just(notice);
                            }
                            return Flux.empty();
                        })
                .timeout(Mono.never(), notice -> silence(notice, heartbeat))
                .onErrorMap(
                        TimeoutException.class,
                        e ->
                                new IOException(
                                        "The event stream sent nothing for three heartbeats", e))
                .concatWith(
                        Flux.defer(
                                () ->
                                        Flux.error(
                                                responded[0]
                                                        ? new GracefulEnd()
                                                        : new IOException(
                                                                "The event stream dropped"))));
    }

    /**
     * How long the stream may stay silent after a notice: three heartbeat intervals, as SEP-3415
     * advises, once the server announced one; else without limit.
     */
    private static Mono<Long> silence(McpEventNotice notice, long[] heartbeat) {
        if (notice instanceof McpEventNotice.Active active && active.heartbeatMs() > 0) {
            heartbeat[0] = active.heartbeatMs();
        }
        return heartbeat[0] > 0
                ? Mono.delay(Duration.ofMillis(3 * Math.min(heartbeat[0], Long.MAX_VALUE / 3)))
                : Mono.never();
    }

    private static void track(McpEventNotice notice, Resume state, ReconnectListener listener) {
        switch (notice) {
            case McpEventNotice.Active active -> {
                if (active.cursor() != null) {
                    state.cursor = active.cursor();
                }
                if (!state.connected) {
                    state.connected = true;
                    listener.onConnect(state.attempts.get());
                }
            }
            case McpEventNotice.Event event -> {
                if (event.event().cursor() != null) {
                    state.cursor = event.event().cursor();
                }
                state.attempts.set(0);
            }
            case McpEventNotice.Heartbeat heartbeat -> {
                if (heartbeat.cursor() != null) {
                    state.cursor = heartbeat.cursor();
                }
                state.attempts.set(0);
            }
            case McpEventNotice.Terminated terminated -> {
                // Ends the stream for good, as stream() takes until it.
                state.connected = false;
                listener.onDisconnect(terminated.error());
                listener.onGiveUp(terminated.error());
            }
            case McpEventNotice.Failure failure -> {
                // The stream goes on; past an event that can't be read, eventNotice moved it.
            }
        }
    }

    /** A notification of the stream, or null for another. */
    private McpEventNotice notice(JsonRpc.JSONRPCNotification notification, Resume state) {
        Map<String, Object> params =
                notification.params() == null
                        ? Map.of()
                        : mapper.convertValue(notification.params(), MAP);
        return switch (notification.method()) {
            case "notifications/events/active" ->
                    new McpEventNotice.Active(
                            (String) params.get(CURSOR),
                            Boolean.TRUE.equals(params.get("truncated")),
                            params.get("heartbeatMs") instanceof Number ms ? ms.longValue() : 0);
            case "notifications/events/event" -> eventNotice(params, state);
            case "notifications/events/heartbeat" ->
                    new McpEventNotice.Heartbeat((String) params.get(CURSOR));
            case "notifications/events/error" -> new McpEventNotice.Failure(error(params));
            case "notifications/events/terminated" -> new McpEventNotice.Terminated(error(params));
            default -> null;
        };
    }

    private McpException error(Map<String, Object> params) {
        Object error = params.get("error");
        if (error == null) {
            return new McpException(McpSchema.ErrorCodes.INTERNAL_ERROR, "Unknown error");
        }
        return new McpException(
                mapper.convertValue(error, JsonRpc.JSONRPCResponse.JSONRPCError.class));
    }

    /**
     * An event notice, or a failure for an event that can't be read, which still moves the stream's
     * cursor past it, so that it isn't replayed again and again.
     */
    private static McpEventNotice eventNotice(Map<String, Object> params, Resume state) {
        McpEvent event = event(params);
        if (event != null && params.get(NAME) instanceof String name) {
            return new McpEventNotice.Event(name, event);
        }
        if (params.get(CURSOR) instanceof String cursor) {
            state.cursor = cursor;
        }
        return new McpEventNotice.Failure(
                new McpException(
                        McpSchema.ErrorCodes.INTERNAL_ERROR,
                        "Skipped an event that can't be read"));
    }

    /** An event, or null when the envelope isn't one. */
    @SuppressWarnings("unchecked")
    private static McpEvent event(Map<String, Object> envelope) {
        try {
            return new McpEvent(
                    (String) envelope.get("eventId"),
                    Instant.parse((String) envelope.get("timestamp")),
                    envelope.get("data") instanceof Map<?, ?> data
                            ? (Map<String, Object>) data
                            : Map.of(),
                    envelope.get(META) instanceof Map<?, ?> meta
                            ? (Map<String, Object>) meta
                            : null,
                    envelope.get(CURSOR) instanceof String cursor ? cursor : null);
        } catch (RuntimeException _) {
            return null;
        }
    }

    /**
     * Subscribes a webhook endpoint, with {@code events/subscribe}: the server verifies it with a
     * challenge first, which an {@link McpWebhookReceiver} answers. Subscribing again with the same
     * name, arguments and URL refreshes the subscription, and rotates its secret.
     *
     * @param name The event name.
     * @param arguments The subscription arguments, or null.
     * @param url The endpoint.
     * @param secret The signing secret, {@code whsec_} and the base64 of 24 to 64 bytes.
     * @param cursor Where deliveries start, or null for now.
     * @param ttl The lifetime asked for, or null for the server's default.
     * @return The subscription.
     */
    public Mono<McpWebhookRegistration> subscribe(
            String name,
            Map<String, ?> arguments,
            URI url,
            String secret,
            String cursor,
            Duration ttl) {
        Objects.requireNonNull(url, "url");
        Objects.requireNonNull(secret, "secret");
        Map<String, Object> params = params(name, arguments, cursor);
        params.put("delivery", Map.of("mode", "webhook", "url", url.toString(), "secret", secret));
        if (ttl != null) {
            params.put("ttlMs", ttl.toMillis());
        }
        return result("events/subscribe", params, name, false)
                .map(
                        answer ->
                                new McpWebhookRegistration(
                                        (String) answer.get("id"),
                                        answer.get("refreshBefore") instanceof String at
                                                ? Instant.parse(at)
                                                : null,
                                        (String) answer.get(CURSOR),
                                        Boolean.TRUE.equals(answer.get("truncated")),
                                        answer.get("deliveryStatus") instanceof Map<?, ?> status
                                                ? mapper.convertValue(status, MAP)
                                                : null));
    }

    /**
     * Ends a webhook subscription, with {@code events/unsubscribe}: the one of this name, arguments
     * and URL.
     *
     * @param name The event name.
     * @param arguments The subscription arguments, or null.
     * @param url The endpoint.
     * @return Completes once ended; fails with NotFound when there was none.
     */
    public Mono<Void> unsubscribe(String name, Map<String, ?> arguments, URI url) {
        Objects.requireNonNull(url, "url");
        Map<String, Object> params = params(name, arguments, null);
        params.remove(CURSOR);
        params.put("delivery", Map.of("mode", "webhook", "url", url.toString()));
        return result("events/unsubscribe", params, name, false).then();
    }

    private static Map<String, Object> params(
            String name, Map<String, ?> arguments, String cursor) {
        Objects.requireNonNull(name, NAME);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put(NAME, name);
        params.put(ARGUMENTS, arguments == null ? Map.of() : arguments);
        params.put(CURSOR, cursor);
        return params;
    }

    /**
     * Whether a failure is the server's {@code HeaderMismatch}: the {@code Mcp-Param-*} headers
     * didn't match the annotations it checks, which may have changed since they were listed.
     */
    private static boolean isHeaderMismatch(Throwable failure) {
        return failure instanceof McpException e
                && !(failure instanceof McpServerErrorException)
                && e.error().code() == McpEventErrors.HEADER_MISMATCH;
    }

    /**
     * Lists the types again after a {@code HeaderMismatch}, as SEP-3415 advises, so that the retry
     * sends the headers the current {@code inputSchema} calls for. A type no longer listed is
     * marked as annotating nothing, so that the retry doesn't list the types a second time; a
     * failed listing leaves the annotations as they were.
     */
    private Mono<Void> refresh(String name) {
        LOGGER.fine(() -> "Listing the MCP event types again after a header mismatch on " + name);
        return list().doOnNext(
                        types -> {
                            if (types.stream().noneMatch(type -> name.equals(type.name()))) {
                                annotations.put(name, NO_ANNOTATIONS);
                            }
                        })
                .onErrorResume(_ -> Mono.empty())
                .then();
    }

    /**
     * Sends a request and returns its result; an error response fails with an McpException. A
     * request about an event type answered with {@code HeaderMismatch} is sent once more after
     * listing the types again; a second mismatch fails.
     */
    private Mono<Map<String, Object>> result(
            String method, Map<String, Object> params, String name, boolean longLived) {
        Mono<Map<String, Object>> once = attempt(method, params, name, longLived);
        return name == null
                ? once
                : once.onErrorResume(
                        McpEventsClient::isHeaderMismatch, _ -> refresh(name).then(once));
    }

    private Mono<Map<String, Object>> attempt(
            String method, Map<String, Object> params, String name, boolean longLived) {
        return Mono.defer(
                () -> {
                    long id = ids.incrementAndGet();
                    return headers(name, params.get(ARGUMENTS))
                            .flatMapMany(
                                    headers -> send(method, params, name, longLived, id, headers))
                            .ofType(JsonRpc.JSONRPCResponse.class)
                            .filter(response -> McpModernHttpTransport.sameId(response.id(), id))
                            .next()
                            .switchIfEmpty(
                                    Mono.error(
                                            () -> new IOException("MCP request got no response")))
                            .map(
                                    response -> {
                                        if (response.error() != null) {
                                            throw new McpException(response.error());
                                        }
                                        return mapper.convertValue(response.result(), MAP);
                                    });
                });
    }

    private Flux<JsonRpc.JSONRPCMessage> send(
            String method,
            Map<String, Object> given,
            String name,
            boolean longLived,
            long id,
            Map<String, String> headers) {
        Map<String, Object> params = new LinkedHashMap<>(given);
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put(McpSchema.MetaKeys.PROTOCOL_VERSION, McpProtocol.MODERN_VERSION);
        meta.put(McpSchema.MetaKeys.CLIENT_CAPABILITIES, capabilities);
        params.put(META, meta);
        return transport.send(
                new JsonRpc.JSONRPCRequest(method, id, params),
                McpProtocol.MODERN_VERSION,
                name,
                headers,
                longLived);
    }
}
