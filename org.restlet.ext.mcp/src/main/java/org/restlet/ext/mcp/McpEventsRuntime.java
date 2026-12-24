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
import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.json.schema.JsonSchemaValidator;
import io.modelcontextprotocol.modern.JsonRpc;
import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.McpAsyncResponse;
import io.modelcontextprotocol.modern.server.McpHeaders;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import org.restlet.Client;
import org.restlet.Context;
import org.restlet.data.Protocol;
import org.restlet.ext.mcp.internal.McpCallbackAddresses;
import org.restlet.ext.mcp.internal.McpCanonicalJson;
import org.restlet.ext.mcp.internal.McpParamHeaders;
import org.restlet.ext.mcp.internal.McpStreamCredit;
import org.restlet.ext.mcp.internal.McpWebhookSignature;
import reactor.core.publisher.Mono;

/**
 * The running MCP Events extension of a started adapter: its methods, open streams, webhook
 * subscriptions and their delivery.
 */
final class McpEventsRuntime {
    private static final Logger LOGGER = Logger.getLogger(McpEventsRuntime.class.getName());

    /** The most events read from the source at once for a stream or a webhook subscription. */
    static final int PAGE = 100;

    /** The longest callback URL accepted. */
    private static final int MAX_URL_LENGTH = 2048;

    /** How long a verified (principal, URL) needs no new challenge. */
    private static final Duration VERIFIED_FOR = Duration.ofHours(24);

    /** How many verification challenges a destination host gets per minute at most. */
    private static final int VERIFICATIONS_PER_HOST = 10;

    /** How long the replaced secret of a rotation still signs. */
    private static final Duration ROTATION_GRACE = Duration.ofMinutes(5);

    /** How often subscriptions kept by the store but delivered by no pump are picked up. */
    private static final Duration RECOVERY_INTERVAL = Duration.ofMinutes(1);

    private static final Pattern IPV4 = Pattern.compile("[0-9.]+");

    private static final SecureRandom RANDOM = new SecureRandom();

    /** The configuration, as fixed at start. */
    record Settings(
            McpEventSource source,
            McpEventSubscriptionStore store,
            McpWebhookDelivery delivery,
            McpEventAuthorizer authorizer,
            Function<McpRequestContext, String> principals,
            Set<String> allowedOrigins,
            BiPredicate<String, URI> trustedCallbacks,
            Duration pollInterval,
            int defaultPollEvents,
            int maxPollEvents,
            Duration heartbeat,
            Duration minHeartbeat,
            Duration checkInterval,
            int maxStreams,
            Duration webhookTtl,
            Duration minWebhookTtl,
            Duration maxWebhookTtl,
            int maxSubscriptions,
            Duration webhookTimeout,
            List<Duration> retryDelays,
            Duration maxRetryWindow,
            Client webhookClient,
            Clock clock) {}

    /** The delivery status of a webhook subscription, as this process saw it. */
    private record Status(Instant lastDeliveryAt, String lastError, Instant failedSince) {}

    private final McpEvents events;
    private final McpServerAdapter adapter;
    private final McpJsonMapper mapper;
    private final Settings settings;
    private final JsonSchemaValidator validator = McpJsonDefaults.getSchemaValidator();
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledExecutorService timer =
            Executors.newSingleThreadScheduledExecutor(
                    Thread.ofPlatform().daemon().name("restlet-mcp-events-timer").factory());
    private final Set<McpEventStream> streams = ConcurrentHashMap.newKeySet();

    /** The stream slots reserved by requests not yet streaming, with when, guarded by itself. */
    private final Map<Object, Long> reservations = new java.util.HashMap<>();

    private final Map<String, McpWebhookPump> pumps = new ConcurrentHashMap<>();
    private final Map<String, Status> statuses = new ConcurrentHashMap<>();
    private final Map<String, McpEventSubscription> tombstones = new ConcurrentHashMap<>();
    private final Map<String, Instant> verified = new ConcurrentHashMap<>();
    private final Map<String, List<Instant>> challenges = new ConcurrentHashMap<>();
    private final Object[] locks = new Object[64];
    private final Duration readTimeout;
    private Client client;
    private boolean ownClient;
    private McpWebhookSender sender;
    private volatile boolean stopped;

    McpEventsRuntime(
            McpEvents events, McpServerAdapter adapter, McpJsonMapper mapper, Settings settings) {
        this.events = events;
        this.adapter = adapter;
        this.mapper = mapper;
        this.settings = settings;
        this.readTimeout = adapter.getRequestTimeout();
        for (int i = 0; i < locks.length; i++) {
            locks[i] = new Object();
        }
    }

    void start() {
        client = settings.webhookClient();
        if (client == null) {
            Context context = new Context();
            context.getParameters().set("followRedirects", "false");
            context.getParameters()
                    .set("connectTimeout", Long.toString(settings.webhookTimeout().toMillis()));
            context.getParameters()
                    .set("idleTimeout", Long.toString(settings.webhookTimeout().toMillis()));
            client = new Client(context, List.of(Protocol.HTTP, Protocol.HTTPS));
            ownClient = true;
        }
        sender =
                new McpWebhookSender(
                        client,
                        settings.allowedOrigins(),
                        settings.webhookTimeout(),
                        settings.clock());
        long check = settings.checkInterval().toMillis();
        timer.scheduleWithFixedDelay(this::tick, check, check, TimeUnit.MILLISECONDS);
        timer.scheduleWithFixedDelay(
                this::recover, 0, RECOVERY_INTERVAL.toMillis(), TimeUnit.MILLISECONDS);
    }

    void stop() {
        synchronized (reservations) {
            // Ordered with run(): a stream either is closed here, or never starts.
            stopped = true;
        }
        for (McpEventStream stream : streams) {
            stream.close();
        }
        for (McpWebhookPump pump : pumps.values()) {
            pump.stop();
        }
        timer.shutdownNow();
        executor.shutdown();
        if (ownClient && client.isStarted()) {
            try {
                client.stop();
            } catch (Exception e) {
                LOGGER.log(Level.FINE, "Unable to stop the MCP webhook client", e);
            }
        }
    }

    /** Runs a task on a virtual thread of the extension. */
    void execute(Runnable task) {
        if (!stopped) {
            executor.execute(task);
        }
    }

    /** The methods of the extension. */
    List<McpMethod> methods() {
        return List.of(
                McpMethod.of("events/list", (ctx, params) -> blocking(() -> list(ctx, params))),
                McpMethod.of("events/poll", (ctx, params) -> blocking(() -> poll(ctx, params)))
                        .withNameParam("name"),
                McpMethod.of("events/stream", this::stream).withNameParam("name"),
                McpMethod.of(
                                "events/subscribe",
                                (ctx, params) -> blocking(() -> subscribe(ctx, params)))
                        .withNameParam("name"),
                McpMethod.of(
                                "events/unsubscribe",
                                (ctx, params) -> blocking(() -> unsubscribe(ctx, params)))
                        .withNameParam("name"));
    }

    @FunctionalInterface
    private interface Answer {
        McpJsonResult answer() throws Exception;
    }

    private static Mono<? extends McpAsyncResponse<? extends McpSchema.Result>> blocking(
            Answer answer) {
        return Mono.fromCallable(() -> McpAsyncResponse.<McpSchema.Result>result(answer.answer()));
    }

    // ---------------------------------------------------------------- shared reads

    McpEventType type(String name) {
        return events.getType(name).orElse(null);
    }

    boolean authorized(McpEventType type, Map<String, Object> arguments, McpEventContext context) {
        McpEventAuthorizer authorizer = settings.authorizer();
        if (authorizer == null) {
            return true;
        }
        return Boolean.TRUE.equals(
                authorizer.authorize(type, arguments, context).block(readTimeout));
    }

    McpEventPage check(
            McpEventType type,
            Map<String, Object> arguments,
            String cursor,
            int limit,
            McpEventContext context) {
        McpEventPage page =
                settings.source().check(type, arguments, cursor, limit, context).block(readTimeout);
        if (page == null) {
            throw new McpException(
                    McpSchema.ErrorCodes.INTERNAL_ERROR, "The event source answered nothing");
        }
        return page;
    }

    private static McpRequestContext requestContext(
            io.modelcontextprotocol.modern.server.McpRequestContext ctx) {
        return ctx.transportContext().get(McpProtocol.CONTEXT_KEY)
                        instanceof McpRequestContext restlet
                ? restlet
                : new McpRequestContext(null);
    }

    private String principal(McpRequestContext context) {
        return settings.principals().apply(context);
    }

    private Instant now() {
        return settings.clock().instant();
    }

    // ---------------------------------------------------------------- envelopes

    private Map<String, Object> envelope(String name, McpEvent event) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("eventId", event.eventId());
        envelope.put("name", name);
        envelope.put("timestamp", event.timestamp().toString());
        envelope.put("data", event.data());
        if (event.meta() != null) {
            envelope.put("_meta", event.meta());
        }
        return envelope;
    }

    Map<String, Object> pushEnvelope(String name, McpEvent event, String cursor) {
        Map<String, Object> envelope = envelope(name, event);
        envelope.put("cursor", cursor);
        return envelope;
    }

    /** The most bytes an event envelope may take, leaving room for its JSON-RPC message. */
    int eventBudget() {
        return Math.max(1024, adapter.getMaxMessageBytes() - 4096);
    }

    /**
     * The size of an envelope in JSON, past any budget when it can't be written: such an event is
     * skipped as undeliverable.
     */
    int size(Map<String, Object> envelope) {
        try {
            return mapper.writeValueAsBytes(envelope).length;
        } catch (IOException | RuntimeException e) {
            LOGGER.log(Level.FINE, "An MCP event can't be written as JSON", e);
            return Integer.MAX_VALUE;
        }
    }

    /**
     * The fresh cursor of a gap at the head of a first page: the position the source gives, else
     * the cursor of the last event the age floor skips at its head, else the cursor asked for, so
     * that the events kept are never behind it.
     *
     * @param page The page.
     * @param from The cursor asked for.
     * @param floor The age floor, or null.
     * @return The cursor.
     */
    static String freshCursor(McpEventPage page, String from, Instant floor) {
        if (page.start() != null) {
            return page.start();
        }
        if (page.truncated()) {
            return page.cursor();
        }
        String fresh = from;
        if (floor != null) {
            for (McpEvent event : page.events()) {
                if (!event.timestamp().isBefore(floor)) {
                    break;
                }
                if (event.cursor() != null) {
                    fresh = event.cursor();
                }
            }
        }
        return fresh;
    }

    Map<String, Object> webhookEnvelope(String name, McpEvent event, String cursor) {
        return pushEnvelope(name, event, cursor);
    }

    static Map<String, Object> errorObject(JsonRpc.JSONRPCResponse.JSONRPCError error) {
        Map<String, Object> object = new LinkedHashMap<>();
        object.put("code", error.code());
        object.put("message", error.message());
        if (error.data() != null) {
            object.put("data", error.data());
        }
        return object;
    }

    /**
     * A new {@code webhook-id}: high-entropy, of letters, digits, {@code _} and {@code -}.
     *
     * @param type The control envelope type, or null for an event.
     */
    static String messageId(String type) {
        return (type == null ? "msg_" : "msg_" + type + "_") + random(16);
    }

    private static String random(int bytes) {
        byte[] value = new byte[bytes];
        RANDOM.nextBytes(value);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }

    // ---------------------------------------------------------------- params

    private static String name(Map<String, Object> params) {
        if (!(params.get("name") instanceof String name) || name.isEmpty()) {
            throw McpException.invalidParams("name is required");
        }
        return name;
    }

    private McpEventType knownType(String name, McpEventMode mode) {
        return knownType(type(name), name, mode);
    }

    private static McpEventType knownType(McpEventType type, String name, McpEventMode mode) {
        if (type == null) {
            throw McpEventErrors.unknownEvent(name);
        }
        if (mode != null && !type.offers(mode)) {
            throw McpEventErrors.unsupportedMode(name, mode);
        }
        return type;
    }

    /**
     * Checks the {@code Mcp-Param-*} headers of a request about a type against its arguments, by
     * the transport's server validation rules, before the arguments are validated or the rest of
     * the request is read; an {@code arguments} that isn't an object is left to {@link #arguments}.
     *
     * @throws McpException {@code HeaderMismatch}, which the HTTP transport answers with 400, or an
     *     internal error when the transport gave no headers for a type annotating its arguments.
     */
    @SuppressWarnings("unchecked")
    private static void checkHeaders(
            io.modelcontextprotocol.modern.server.McpRequestContext ctx,
            McpEventType type,
            Map<String, Object> params) {
        Object raw = params.get("arguments");
        if (raw != null && !(raw instanceof Map<?, ?>)) {
            return;
        }
        Map<String, Object> arguments = raw == null ? Map.of() : (Map<String, Object>) raw;
        String problem =
                McpParamHeaders.mismatch(
                        "event " + type.name(),
                        type.inputSchema(),
                        arguments,
                        ctx.transportContext().get(McpHeaders.TRANSPORT_CONTEXT_KEY));
        if (problem != null) {
            throw new McpException(McpEventErrors.HEADER_MISMATCH, problem);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> arguments(Map<String, Object> params, McpEventType type) {
        Object raw = params.get("arguments");
        if (raw == null) {
            raw = Map.of();
        }
        if (!(raw instanceof Map<?, ?> map)) {
            throw McpException.invalidParams("arguments must be an object");
        }
        Map<String, Object> arguments = (Map<String, Object>) map;
        if (type != null) {
            JsonSchemaValidator.ValidationResponse valid =
                    validator.validate(type.inputSchema(), arguments);
            if (!valid.valid()) {
                throw McpException.invalidParams(
                        "Invalid arguments for event " + type.name() + ": " + valid.errorMessage());
            }
        }
        return arguments;
    }

    private static String cursor(Map<String, Object> params) {
        Object cursor = params.get("cursor");
        if (cursor != null && !(cursor instanceof String)) {
            throw McpException.invalidParams("cursor must be a string or null");
        }
        return (String) cursor;
    }

    /** A non-negative integer param, or null when absent. */
    private static Long count(Map<String, Object> params, String key) {
        Object value = params.get(key);
        if (value == null) {
            return null;
        }
        if (!(value instanceof Number number)
                || number.doubleValue() != Math.rint(number.doubleValue())
                || number.doubleValue() < 0
                || number.doubleValue() > Long.MAX_VALUE) {
            throw McpException.invalidParams(key + " must be a non-negative integer");
        }
        return number.longValue();
    }

    /** The oldest event time to replay for a cursor and {@code maxAgeMs}, or null. */
    private Instant notBefore(String cursor, Long maxAgeMs) {
        return cursor == null || maxAgeMs == null ? null : now().minusMillis(maxAgeMs);
    }

    private McpEventContext authorize(
            McpEventType type,
            Map<String, Object> arguments,
            McpEventMode mode,
            String principal,
            Instant notBefore,
            McpRequestContext request) {
        McpEventContext context = new McpEventContext(mode, principal, notBefore, request);
        if (!authorized(type, arguments, context)) {
            throw McpEventErrors.forbidden(null);
        }
        return context;
    }

    // ---------------------------------------------------------------- events/list

    private McpJsonResult list(
            io.modelcontextprotocol.modern.server.McpRequestContext ctx,
            Map<String, Object> params) {
        if (params.get("cursor") != null) {
            throw McpException.invalidParams("Invalid cursor");
        }
        boolean webhook = principal(requestContext(ctx)) != null;
        List<Map<String, Object>> descriptors = new ArrayList<>();
        for (McpEventType type : events.snapshot()) {
            Set<McpEventMode> modes = EnumSet.copyOf(type.delivery());
            if (!webhook) {
                modes.remove(McpEventMode.WEBHOOK);
            }
            if (modes.isEmpty()) {
                continue;
            }
            Map<String, Object> descriptor = new LinkedHashMap<>();
            descriptor.put("name", type.name());
            if (type.description() != null) {
                descriptor.put("description", type.description());
            }
            descriptor.put("delivery", modes.stream().map(McpEventMode::wireName).toList());
            descriptor.put("inputSchema", type.inputSchema());
            descriptor.put("payloadSchema", type.payloadSchema());
            if (type.meta() != null) {
                descriptor.put("_meta", type.meta());
            }
            descriptors.add(descriptor);
        }
        return McpJsonResult.complete(Map.of("events", descriptors));
    }

    // ---------------------------------------------------------------- events/poll

    private McpJsonResult poll(
            io.modelcontextprotocol.modern.server.McpRequestContext ctx,
            Map<String, Object> params) {
        String name = name(params);
        McpEventType type = knownType(name, McpEventMode.POLL);
        checkHeaders(ctx, type, params);
        Map<String, Object> arguments = arguments(params, type);
        String cursor = cursor(params);
        Long maxEvents = count(params, "maxEvents");
        Long maxAgeMs = count(params, "maxAgeMs");
        int limit =
                maxEvents == null
                        ? settings.defaultPollEvents()
                        : Math.clamp(maxEvents, 1, settings.maxPollEvents());
        McpRequestContext request = requestContext(ctx);
        Instant floor = notBefore(cursor, maxAgeMs);
        McpEventContext context =
                authorize(type, arguments, McpEventMode.POLL, principal(request), floor, request);
        McpEventPage page = check(type, arguments, cursor, limit, context);
        Fitted fitted;
        if (cursor != null) {
            fitted = fit(name, page, floor, limit, false);
            if (fitted.refit() > 0) {
                // Can't be cut where the source says: read again, as many as fit.
                page = check(type, arguments, cursor, fitted.refit(), context);
                fitted = fit(name, page, floor, fitted.refit(), true);
            }
        } else {
            // Null starts from now: nothing is replayed.
            fitted = new Fitted(List.of(), page.cursor(), false, false, 0);
        }
        List<Map<String, Object>> envelopes = fitted.envelopes();
        String position = fitted.position();
        boolean truncated = fitted.truncated();
        boolean hasMore = fitted.hasMore();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("events", envelopes);
        result.put("cursor", position);
        result.put("truncated", position != null && truncated);
        result.put("hasMore", hasMore);
        result.put(
                "nextPollMs",
                page.nextPollMs() != null ? page.nextPollMs() : settings.pollInterval().toMillis());
        return McpJsonResult.complete(result);
    }

    /**
     * The envelopes of a poll page that fit in its limit and a message.
     *
     * @param refit When the page has to be read again with this limit, else 0.
     */
    private record Fitted(
            List<Map<String, Object>> envelopes,
            String position,
            boolean truncated,
            boolean hasMore,
            int refit) {}

    /**
     * Fits a page in a limit and a message: cut where an event has its own cursor, else read again
     * with fewer events, else, on that second read, what doesn't fit is skipped as a gap.
     */
    private Fitted fit(String name, McpEventPage page, Instant floor, int limit, boolean last) {
        List<Map<String, Object>> envelopes = new ArrayList<>();
        String position = page.cursor();
        boolean truncated = page.truncated();
        boolean hasMore = page.hasMore();
        List<McpEvent> found = page.events();
        int budget = eventBudget();
        int used = 0;
        for (int i = 0; i < found.size(); i++) {
            McpEvent event = found.get(i);
            if (floor != null && event.timestamp().isBefore(floor)) {
                truncated = true;
                continue;
            }
            Map<String, Object> envelope = envelope(name, event);
            int size = size(envelope);
            if (size > budget) {
                // Never deliverable: skipped as a gap, so that it doesn't block the others.
                LOGGER.warning(() -> "Skipping an MCP event too large to send: " + name);
                truncated = true;
                continue;
            }
            if (envelopes.size() == limit || used + size > budget) {
                McpEvent previous = found.get(i - 1);
                if (previous.cursor() != null) {
                    // More than asked for, or than a message holds: cut where the source says.
                    position = previous.cursor();
                    hasMore = true;
                } else if (!last && !envelopes.isEmpty()) {
                    return new Fitted(List.of(), position, truncated, hasMore, envelopes.size());
                } else {
                    // The source can't cut its page: the rest is skipped as a gap.
                    LOGGER.warning(() -> "Skipping MCP events past a message's size: " + name);
                    truncated = true;
                }
                break;
            }
            used += size;
            envelopes.add(envelope);
        }
        return new Fitted(envelopes, position, truncated, hasMore, 0);
    }

    // ---------------------------------------------------------------- events/stream

    private Mono<? extends McpAsyncResponse<? extends McpSchema.Result>> stream(
            io.modelcontextprotocol.modern.server.McpRequestContext ctx,
            Map<String, Object> params) {
        return Mono.fromCallable(
                () -> {
                    String name = name(params);
                    McpEvents.Versioned versioned = events.versioned(name);
                    McpEventType type = knownType(versioned.type(), name, McpEventMode.PUSH);
                    checkHeaders(ctx, type, params);
                    Map<String, Object> arguments = arguments(params, type);
                    String cursor = cursor(params);
                    Long maxAgeMs = count(params, "maxAgeMs");
                    Long suggested = count(params, "heartbeatMs");
                    McpRequestContext request = requestContext(ctx);
                    String principal = principal(request);
                    Instant floor = notBefore(cursor, maxAgeMs);
                    McpEventContext context =
                            authorize(
                                    type, arguments, McpEventMode.PUSH, principal, floor, request);
                    Object slot = reserve();
                    McpEventPage first;
                    try {
                        // Read before the stream opens, so that a failure is the request's error.
                        first = check(type, arguments, cursor, PAGE, context);
                    } catch (RuntimeException e) {
                        release(slot);
                        throw e;
                    }
                    long max = settings.heartbeat().toMillis();
                    long heartbeat =
                            suggested == null
                                    ? max
                                    : Math.clamp(
                                            suggested, settings.minHeartbeat().toMillis(), max);
                    Object id = ctx.requestId();
                    return McpAsyncResponse.<McpSchema.Result>streaming(
                            notifier ->
                                    Mono.deferContextual(
                                            reactor ->
                                                    Mono.create(
                                                            sink -> {
                                                                McpEventStream stream =
                                                                        new McpEventStream(
                                                                                this,
                                                                                name,
                                                                                arguments,
                                                                                principal,
                                                                                cursor,
                                                                                floor,
                                                                                request,
                                                                                id,
                                                                                notifier,
                                                                                reactor
                                                                                        .getOrDefault(
                                                                                                McpStreamCredit
                                                                                                        .KEY,
                                                                                                null),
                                                                                heartbeat,
                                                                                settings.checkInterval()
                                                                                        .toMillis(),
                                                                                first);
                                                                sink.onDispose(stream::cancel);
                                                                run(
                                                                        stream,
                                                                        sink,
                                                                        slot,
                                                                        versioned.generation());
                                                            })));
                });
    }

    /**
     * Reserves one of the {@code maxStreams} slots for a stream about to open.
     *
     * @return The reservation, released once the stream runs, fails to open, or never opens.
     */
    private Object reserve() {
        synchronized (reservations) {
            if (streams.size() + reservations.size() >= settings.maxStreams()) {
                throw McpEventErrors.resourceExhausted("streams", settings.maxStreams());
            }
            Object slot = new Object();
            reservations.put(slot, System.nanoTime());
            return slot;
        }
    }

    private void release(Object slot) {
        synchronized (reservations) {
            reservations.remove(slot);
        }
    }

    /**
     * Runs a stream on its own virtual thread, ending the response with its result.
     *
     * @param slot The stream's reservation.
     * @param generation The generation of its type when it was asked for.
     */
    private void run(
            McpEventStream stream,
            reactor.core.publisher.MonoSink<McpSchema.Result> sink,
            Object slot,
            long generation) {
        synchronized (reservations) {
            reservations.remove(slot);
            if (stopped) {
                sink.success(McpJsonResult.complete(Map.of()));
                return;
            }
            streams.add(stream);
        }
        // A replace since the request missed this stream: it ends as the others did.
        McpException replaced = events.replacedSince(stream.name(), generation);
        if (replaced != null) {
            stream.terminate(replaced);
        }
        Thread.ofVirtual()
                .name("restlet-mcp-event-stream")
                .start(
                        () -> {
                            try {
                                sink.success(stream.run());
                            } catch (CancellationException _) {
                                // The client went away: nobody reads the result.
                            } catch (InterruptedException _) {
                                // Likewise, interrupted on the way out.
                                Thread.currentThread().interrupt();
                            } catch (RuntimeException | Error e) {
                                sink.error(e);
                            } finally {
                                streams.remove(stream);
                            }
                        });
    }

    // ---------------------------------------------------------------- events/subscribe

    private McpJsonResult subscribe(
            io.modelcontextprotocol.modern.server.McpRequestContext ctx,
            Map<String, Object> params) {
        McpRequestContext request = requestContext(ctx);
        String principal = principal(request);
        if (principal == null) {
            throw new McpException(
                    McpEventErrors.FORBIDDEN,
                    "Webhook subscriptions need an authenticated principal");
        }
        String name = name(params);
        McpEvents.Versioned versioned = events.versioned(name);
        McpEventType type = knownType(versioned.type(), name, McpEventMode.WEBHOOK);
        checkHeaders(ctx, type, params);
        if (!(params.get("delivery") instanceof Map<?, ?> delivery)) {
            throw McpException.invalidParams("delivery is required");
        }
        if (delivery.get("mode") != null && !"webhook".equals(delivery.get("mode"))) {
            throw McpException.invalidParams("delivery.mode must be webhook");
        }
        URI url = callbackUrl(delivery.get("url"));
        Object secret = delivery.get("secret");
        if (!(secret instanceof String whsec) || !McpWebhookSignature.isValidSecret(whsec)) {
            throw McpException.invalidParams(
                    "delivery.secret must be whsec_ followed by base64 of 24 to 64 bytes");
        }
        Map<String, Object> arguments = arguments(params, type);
        String cursor = cursor(params);
        Long maxAgeMs = count(params, "maxAgeMs");
        boolean forever = params.containsKey("ttlMs") && params.get("ttlMs") == null;
        Long ttlMs = count(params, "ttlMs");
        Instant floor = notBefore(cursor, maxAgeMs);
        authorize(type, arguments, McpEventMode.WEBHOOK, principal, floor, request);
        String id = subscriptionId(principal, url.toString(), name, arguments);
        McpJsonResult refreshed = refresh(id, whsec, forever, ttlMs, cursor);
        if (refreshed != null) {
            return refreshed;
        }
        if (pumps.size() >= settings.maxSubscriptions()) {
            throw McpEventErrors.resourceExhausted("subscriptions", settings.maxSubscriptions());
        }
        // The endpoint and the source are called outside the lock, then the store checked again.
        verify(principal, url, id, whsec);
        McpEventContext context =
                new McpEventContext(McpEventMode.WEBHOOK, principal, floor, request);
        McpEventPage start = check(type, arguments, cursor, PAGE, context);
        boolean truncated = cursor != null && start.cursor() != null && start.truncated();
        if (floor != null) {
            for (McpEvent event : start.events()) {
                truncated |= start.cursor() != null && event.timestamp().isBefore(floor);
            }
        }
        // Delivery starts from the cursor given, or the head; a gap is told here, not again.
        String position = cursor == null ? start.cursor() : cursor;
        synchronized (lock(id)) {
            refreshed = refresh(id, whsec, forever, ttlMs, cursor);
            if (refreshed != null) {
                return refreshed;
            }
            if (pumps.size() >= settings.maxSubscriptions()) {
                throw McpEventErrors.resourceExhausted(
                        "subscriptions", settings.maxSubscriptions());
            }
            Instant now = now();
            Instant expiresAt = expiry(now, forever, ttlMs);
            McpEventSubscription subscription =
                    new McpEventSubscription(
                            id,
                            principal,
                            name,
                            arguments,
                            url.toString(),
                            whsec,
                            null,
                            null,
                            expiresAt,
                            now,
                            position);
            // Claimed before it is stored, so that no other replica's recovery pass takes it first.
            boolean claimed = claimed(id);
            settings.store().put(subscription).block(readTimeout);
            // Unless another replica delivers it, as the store says.
            McpWebhookPump pump = claimed ? pump(subscription, position, floor, truncated) : null;
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("id", id);
            result.put("refreshBefore", expiresAt == null ? null : expiresAt.toString());
            result.put(
                    "cursor",
                    cursor == null
                            ? start.cursor()
                            : truncated ? freshCursor(start, cursor, floor) : cursor);
            result.put("truncated", truncated);
            McpException replaced = events.replacedSince(name, versioned.generation());
            if (replaced != null) {
                // A replace since the request missed this subscription: it ends as the others did.
                terminateSubscription(id, replaced);
            } else if (pump != null) {
                pump.wake();
            }
            return McpJsonResult.complete(result);
        }
    }

    /**
     * Refreshes a subscription that exists: extends it, rotates its secret, and answers with its
     * delivery position and status; or null when there is none.
     *
     * @param cursor The cursor the client gave, to resume from when no pump delivers it.
     */
    private McpJsonResult refresh(
            String id, String secret, boolean forever, Long ttlMs, String cursor) {
        synchronized (lock(id)) {
            Instant now = now();
            McpEventSubscriptionStore store = settings.store();
            McpEventSubscription existing = store.get(id).block(readTimeout);
            if (existing != null && existing.isExpired(now)) {
                forget(id);
                existing = null;
            }
            if (existing == null) {
                return null;
            }
            Instant expiresAt = expiry(now, forever, ttlMs);
            McpEventSubscription refreshed =
                    existing.withSecret(secret, now.plus(ROTATION_GRACE)).withExpiry(expiresAt);
            store.put(refreshed).block(readTimeout);
            McpWebhookPump pump = pumps.get(id);
            if (pump == null && claimed(id)) {
                // Not delivered here yet, such as after a restart: from the client's cursor.
                pump = pump(refreshed, cursor != null ? cursor : refreshed.cursor(), null, false);
            }
            String position;
            if (pump != null) {
                pump.setExpiresAt(expiresAt);
                pump.wake();
                position = pump.watermark();
            } else {
                // Delivered by another replica, which saves its position.
                position = refreshed.cursor() != null ? refreshed.cursor() : cursor;
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("id", id);
            result.put("refreshBefore", expiresAt == null ? null : expiresAt.toString());
            result.put("cursor", position);
            result.put("truncated", false);
            result.put(
                    "deliveryStatus",
                    deliveryStatus(statuses.getOrDefault(id, new Status(null, null, null))));
            return McpJsonResult.complete(result);
        }
    }

    private Instant expiry(Instant now, boolean forever, Long ttlMs) {
        if (forever && settings.store().isDurable()) {
            return null;
        }
        Duration ttl = ttlMs == null ? settings.webhookTtl() : Duration.ofMillis(ttlMs);
        if (ttl.compareTo(settings.minWebhookTtl()) < 0) {
            ttl = settings.minWebhookTtl();
        }
        if (ttl.compareTo(settings.maxWebhookTtl()) > 0 || forever) {
            ttl = settings.maxWebhookTtl();
        }
        return now.plus(ttl);
    }

    private Map<String, Object> deliveryStatus(Status status) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("active", true);
        value.put(
                "lastDeliveryAt",
                status.lastDeliveryAt() == null ? null : status.lastDeliveryAt().toString());
        value.put("lastError", status.lastError());
        if (status.failedSince() != null) {
            value.put("failedSince", status.failedSince().toString());
        }
        return value;
    }

    /** Checks a callback URL: absolute, https or allowed, and not a local address literal. */
    private URI callbackUrl(Object value) {
        if (!(value instanceof String text) || text.isEmpty()) {
            throw McpException.invalidParams("delivery.url is required");
        }
        if (text.length() > MAX_URL_LENGTH) {
            throw McpException.invalidParams(
                    "delivery.url must be at most " + MAX_URL_LENGTH + " characters");
        }
        URI url;
        try {
            url = new URI(text);
        } catch (URISyntaxException _) {
            throw McpException.invalidParams("delivery.url must be an absolute https URL");
        }
        if (!url.isAbsolute()
                || url.getHost() == null
                || url.getRawUserInfo() != null
                || url.getRawFragment() != null) {
            throw McpException.invalidParams("delivery.url must be an absolute https URL");
        }
        if (sender.isAllowed(url)) {
            return url;
        }
        if (!"https".equalsIgnoreCase(url.getScheme())) {
            throw McpException.invalidParams("delivery.url must be an absolute https URL");
        }
        String host = url.getHost();
        if (host.startsWith("[") || IPV4.matcher(host).matches()) {
            try {
                if (!McpCallbackAddresses.isGlobal(InetAddress.getByName(host))) {
                    throw McpException.invalidParams(
                            "delivery.url must not address a local or private network");
                }
            } catch (UnknownHostException _) {
                throw McpException.invalidParams("delivery.url must be an absolute https URL");
            }
        }
        return url;
    }

    /**
     * The identifier of a subscription key: {@code sub_} and the first 22 base64url characters of
     * the SHA-256 of the canonical JSON {@code [principal, url, name, arguments]}.
     */
    String subscriptionId(String principal, String url, String name, Map<String, Object> args) {
        String key = McpCanonicalJson.of(mapper, List.of(principal, url, name, args));
        try {
            byte[] digest =
                    MessageDigest.getInstance("SHA-256")
                            .digest(key.getBytes(StandardCharsets.UTF_8));
            return "sub_"
                    + Base64.getUrlEncoder()
                            .withoutPadding()
                            .encodeToString(digest)
                            .substring(0, 22);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private Object lock(String id) {
        return locks[Math.floorMod(id.hashCode(), locks.length)];
    }

    /**
     * Verifies that a callback endpoint asked for deliveries, unless trusted or verified recently
     * for the principal: POSTs a signed challenge, and expects it echoed in a 2xx answer.
     */
    private void verify(String principal, URI url, String id, String secret) {
        BiPredicate<String, URI> trusted = settings.trustedCallbacks();
        if (trusted != null && trusted.test(principal, url)) {
            return;
        }
        String key = principal + "\n" + url;
        Instant now = now();
        Instant at = verified.get(key);
        if (at != null && now.isBefore(at.plus(VERIFIED_FOR))) {
            return;
        }
        throttle(url.getHost().toLowerCase(java.util.Locale.ROOT), now);
        String challenge = random(32);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", "verification");
        body.put("challenge", challenge);
        McpWebhookSender.Answer answer;
        try {
            answer =
                    sender.post(
                            url,
                            messageId("verification"),
                            mapper.writeValueAsBytes(body),
                            List.of(secret),
                            id,
                            true);
        } catch (IOException e) {
            throw new IllegalStateException("Unable to write a verification challenge", e);
        }
        if (answer.error() != null) {
            throw McpEventErrors.callbackEndpoint(answer.error());
        }
        if (!answer.isSuccess() || !echoes(answer.body(), challenge)) {
            throw McpEventErrors.callbackEndpoint("challenge_failed");
        }
        verified.put(key, now);
    }

    /** Refuses a verification past the per-host rate. */
    private void throttle(String host, Instant now) {
        boolean[] refused = {false};
        challenges.compute(
                host,
                (key, recent) -> {
                    List<Instant> kept = recent == null ? new ArrayList<>() : recent;
                    kept.removeIf(each -> each.isBefore(now.minus(Duration.ofMinutes(1))));
                    if (kept.size() >= VERIFICATIONS_PER_HOST) {
                        refused[0] = true;
                    } else {
                        kept.add(now);
                    }
                    return kept;
                });
        if (refused[0]) {
            throw McpEventErrors.resourceExhausted("verification", VERIFICATIONS_PER_HOST);
        }
    }

    /** Whether an answer echoes a challenge, compared in constant time. */
    private boolean echoes(String body, String challenge) {
        if (body == null) {
            return false;
        }
        try {
            Map<String, Object> answer =
                    mapper.readValue(body, new TypeRef<Map<String, Object>>() {});
            return answer != null
                    && answer.get("challenge") instanceof String echoed
                    && MessageDigest.isEqual(
                            echoed.getBytes(StandardCharsets.UTF_8),
                            challenge.getBytes(StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException _) {
            return false;
        }
    }

    private McpWebhookPump pump(
            McpEventSubscription subscription,
            String position,
            Instant notBefore,
            boolean quietGap) {
        McpWebhookPump created =
                new McpWebhookPump(this, subscription, position, notBefore, quietGap);
        McpWebhookPump previous = pumps.putIfAbsent(subscription.id(), created);
        return previous != null ? previous : created;
    }

    /**
     * Whether this process should deliver a subscription, as the store says; false when the store
     * fails to answer.
     */
    private boolean claimed(String id) {
        try {
            return Boolean.TRUE.equals(settings.store().claim(id).block(readTimeout));
        } catch (RuntimeException e) {
            LOGGER.log(
                    Level.WARNING, e, () -> "Unable to claim the MCP webhook subscription " + id);
            return false;
        }
    }

    /** Stops delivering a subscription here, leaving its record to the replica delivering it. */
    private void release(String id) {
        McpWebhookPump pump = pumps.remove(id);
        if (pump != null) {
            pump.stop();
        }
        statuses.remove(id);
    }

    /** Whether a pump delivers a subscription in this process. */
    boolean delivers(String id) {
        return pumps.containsKey(id);
    }

    /** Drops a subscription: its pump, record and status. */
    private void forget(String id) {
        McpWebhookPump pump = pumps.remove(id);
        if (pump != null) {
            pump.stop();
        }
        // Before the delete, which may fail, as the status goes with the pump.
        statuses.remove(id);
        settings.store().delete(id).block(readTimeout);
    }

    // ---------------------------------------------------------------- events/unsubscribe

    private McpJsonResult unsubscribe(
            io.modelcontextprotocol.modern.server.McpRequestContext ctx,
            Map<String, Object> params) {
        McpRequestContext request = requestContext(ctx);
        String principal = principal(request);
        if (principal == null) {
            throw new McpException(
                    McpEventErrors.FORBIDDEN,
                    "Webhook subscriptions need an authenticated principal");
        }
        String name = name(params);
        checkHeaders(ctx, knownType(name, null), params);
        if (!(params.get("delivery") instanceof Map<?, ?> delivery)
                || !(delivery.get("url") instanceof String url)) {
            throw McpException.invalidParams("delivery.url is required");
        }
        Map<String, Object> arguments = arguments(params, null);
        String id = subscriptionId(principal, url, name, arguments);
        synchronized (lock(id)) {
            McpEventSubscription existing = settings.store().get(id).block(readTimeout);
            if (existing == null || existing.isExpired(now())) {
                if (existing != null) {
                    forget(id);
                }
                throw McpEventErrors.unknownSubscription();
            }
            forget(id);
        }
        return McpJsonResult.complete(Map.of());
    }

    // ---------------------------------------------------------------- delivery

    /** Hands a message to the delivery. */
    void schedule(McpWebhookMessage message) {
        McpWebhookDelivery delivery = settings.delivery();
        if (delivery != null) {
            delivery.schedule(message);
        } else {
            retry(message, 1, System.nanoTime());
        }
    }

    /** The default delivery: one attempt now, the next after its delay, within the window. */
    private void retry(McpWebhookMessage message, int attempt, long first) {
        execute(
                () -> {
                    McpWebhookOutcome outcome;
                    try {
                        outcome = attempt(message).block();
                    } catch (RuntimeException e) {
                        LOGGER.log(Level.FINE, "MCP webhook attempt failed", e);
                        outcome = McpWebhookOutcome.failed("connection_refused", true);
                    }
                    List<Duration> delays = settings.retryDelays();
                    if (outcome == null
                            || !outcome.retryable()
                            || attempt > delays.size()
                            || stopped) {
                        settle(message, outcome == null ? McpWebhookOutcome.DELIVERED : outcome);
                        return;
                    }
                    Duration delay = delays.get(attempt - 1);
                    long elapsed = System.nanoTime() - first;
                    if (Duration.ofNanos(elapsed).plus(delay).compareTo(settings.maxRetryWindow())
                            > 0) {
                        settle(message, outcome);
                        return;
                    }
                    timer.schedule(
                            () -> retry(message, attempt + 1, first),
                            delay.toMillis(),
                            TimeUnit.MILLISECONDS);
                });
    }

    /** One attempt to deliver a message. */
    Mono<McpWebhookOutcome> attempt(McpWebhookMessage message) {
        return Mono.fromCallable(
                () -> {
                    String id = message.subscriptionId();
                    McpEventSubscription subscription =
                            message.isEvent()
                                    ? settings.store().get(id).block(readTimeout)
                                    : current(id);
                    Instant now = now();
                    if (subscription == null || message.isEvent() && subscription.isExpired(now)) {
                        return McpWebhookOutcome.failed("http_4xx", false);
                    }
                    McpWebhookOutcome outcome =
                            McpWebhookSender.outcome(
                                    sender.post(
                                            URI.create(subscription.url()),
                                            message.webhookId(),
                                            mapper.writeValueAsBytes(message.body()),
                                            subscription.signingSecrets(now),
                                            id,
                                            false));
                    record(id, outcome, now);
                    return outcome;
                });
    }

    /** The subscription of a control envelope: stored, or just terminated. */
    private McpEventSubscription current(String id) {
        McpEventSubscription stored = settings.store().get(id).block(readTimeout);
        return stored != null ? stored : tombstones.get(id);
    }

    private void record(String id, McpWebhookOutcome outcome, Instant now) {
        statuses.compute(
                id,
                (key, status) ->
                        outcome.delivered()
                                ? new Status(now, null, null)
                                : new Status(
                                        status == null ? null : status.lastDeliveryAt(),
                                        outcome.error(),
                                        status == null || status.failedSince() == null
                                                ? now
                                                : status.failedSince()));
    }

    void settle(McpWebhookMessage message, McpWebhookOutcome outcome) {
        McpWebhookPump pump = pumps.get(message.subscriptionId());
        if (pump != null) {
            pump.settled(message.webhookId());
        }
    }

    /** Persists the delivery position of a subscription, for a restart to resume from. */
    void persistCursor(String id, String cursor) {
        if (cursor == null) {
            return;
        }
        synchronized (lock(id)) {
            // The cursor alone, so that a refresh stored meanwhile by another replica stays.
            settings.store().updateCursor(id, cursor).block(readTimeout);
        }
    }

    /** Ends a webhook subscription with a {@code terminated} envelope. */
    void terminateSubscription(String id, McpException error) {
        McpEventSubscription subscription;
        synchronized (lock(id)) {
            subscription = settings.store().get(id).block(readTimeout);
            if (subscription == null) {
                McpWebhookPump pump = pumps.remove(id);
                if (pump != null) {
                    pump.stop();
                }
                return;
            }
            tombstones.put(id, subscription);
            forget(id);
        }
        timer.schedule(
                () -> tombstones.remove(id),
                settings.maxRetryWindow().toMillis(),
                TimeUnit.MILLISECONDS);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", "terminated");
        body.put("error", errorObject(error.error()));
        schedule(new McpWebhookMessage(id, messageId("terminated"), "terminated", body, null));
    }

    // ---------------------------------------------------------------- signals and timers

    void signal(String name) {
        for (McpEventStream stream : streams) {
            if (stream.name().equals(name)) {
                stream.signal();
            }
        }
        for (McpWebhookPump pump : pumps.values()) {
            if (pump.name().equals(name)) {
                pump.wake();
            }
        }
    }

    void terminate(String name, String principal, McpException error) {
        for (McpEventStream stream : streams) {
            if (stream.name().equals(name)
                    && (principal == null || principal.equals(stream.principal()))) {
                stream.terminate(error);
            }
        }
        execute(
                () -> {
                    List<McpEventSubscription> listed =
                            settings.store().list(name).collectList().block(readTimeout);
                    if (listed == null) {
                        return;
                    }
                    for (McpEventSubscription subscription : listed) {
                        if (principal == null || principal.equals(subscription.principal())) {
                            terminateSubscription(subscription.id(), error);
                        }
                    }
                });
    }

    void listChanged() {
        adapter.getChanges()
                .broadcast(
                        McpNotification.of(
                                "notifications/events/list_changed",
                                Map.of(),
                                McpEvents.LIST_CHANGED_FIELD));
    }

    /** Expires subscriptions, and checks the source for the others. */
    private void tick() {
        try {
            Instant now = now();
            verified.values().removeIf(at -> !now.isBefore(at.plus(VERIFIED_FOR)));
            long stale = System.nanoTime() - readTimeout.toNanos() - TimeUnit.MINUTES.toNanos(1);
            synchronized (reservations) {
                // A response never subscribed to: its stream never opens.
                reservations.values().removeIf(at -> at - stale < 0);
            }
            for (String host : List.copyOf(challenges.keySet())) {
                challenges.computeIfPresent(
                        host,
                        (key, recent) -> {
                            recent.removeIf(
                                    each -> each.isBefore(now.minus(Duration.ofMinutes(1))));
                            return recent.isEmpty() ? null : recent;
                        });
            }
            int unchecked = 0;
            RuntimeException failure = null;
            for (McpWebhookPump pump : List.copyOf(pumps.values())) {
                if (pump.isExpired(now)) {
                    RuntimeException e = expire(pump, now);
                    if (e != null) {
                        unchecked++;
                        failure = failure == null ? e : failure;
                    }
                } else {
                    pump.wake();
                }
            }
            if (failure != null) {
                // Once per tick, however many pumps expired while the store is down.
                int count = unchecked;
                LOGGER.log(
                        Level.WARNING,
                        failure,
                        () ->
                                "Unable to check "
                                        + count
                                        + " expired MCP webhook subscription(s), checked again"
                                        + " on the next tick");
            }
        } catch (RuntimeException e) {
            LOGGER.log(Level.WARNING, "Unable to check the MCP webhook subscriptions", e);
        }
    }

    /**
     * Forgets an expired subscription, or takes the later expiry another replica stored for it;
     * when the store fails to answer, leaves the pump as it is until the next tick, so that the
     * other pumps are still checked.
     *
     * @return The store's failure, or null.
     */
    private RuntimeException expire(McpWebhookPump pump, Instant now) {
        String id = pump.id();
        synchronized (lock(id)) {
            try {
                McpEventSubscription stored = settings.store().get(id).block(readTimeout);
                if (stored == null || stored.isExpired(now)) {
                    forget(id);
                } else {
                    pump.setExpiresAt(stored.expiresAt());
                }
                return null;
            } catch (RuntimeException e) {
                LOGGER.log(
                        Level.FINE,
                        e,
                        () -> "Unable to check the expired MCP webhook subscription " + id);
                return e;
            }
        }
    }

    /**
     * Stops the pumps of the subscriptions another replica took over or removed, then picks up the
     * stored subscriptions no pump delivers, such as after a restart.
     */
    void recover() {
        try {
            Instant now = now();
            for (McpWebhookPump pump : List.copyOf(pumps.values())) {
                keep(pump.id());
            }
            for (McpEventType type : events.snapshot()) {
                List<McpEventSubscription> listed =
                        settings.store().list(type.name()).collectList().block(readTimeout);
                if (listed == null) {
                    continue;
                }
                for (McpEventSubscription listedOne : listed) {
                    if (pumps.containsKey(listedOne.id())) {
                        continue;
                    }
                    synchronized (lock(listedOne.id())) {
                        // Read again under the lock, so that one just dropped stays dropped.
                        McpEventSubscription subscription =
                                settings.store().get(listedOne.id()).block(readTimeout);
                        if (subscription != null
                                && !subscription.isExpired(now)
                                && !pumps.containsKey(subscription.id())
                                && pumps.size() < settings.maxSubscriptions()
                                && claimed(subscription.id())) {
                            pump(subscription, subscription.cursor(), null, false).wake();
                        }
                    }
                }
            }
        } catch (RuntimeException e) {
            LOGGER.log(Level.WARNING, "Unable to recover the MCP webhook subscriptions", e);
        }
    }

    /**
     * Stops delivering a subscription here when the store no longer has it, or when this process no
     * longer holds it. When the subscription can't be read, the claim still decides, so that a
     * store which answers claims on its own, such as with a lease timed by this process, can stop a
     * pump cut off from it; keeps it when the claim fails to answer too.
     */
    private void keep(String id) {
        synchronized (lock(id)) {
            if (!pumps.containsKey(id)) {
                return;
            }
            boolean read = false;
            try {
                if (settings.store().get(id).block(readTimeout) == null) {
                    release(id);
                    return;
                }
                read = true;
            } catch (RuntimeException e) {
                LOGGER.log(
                        Level.WARNING,
                        e,
                        () -> "Unable to read the MCP webhook subscription " + id);
            }
            try {
                if (!Boolean.TRUE.equals(settings.store().claim(id).block(readTimeout))) {
                    release(id);
                }
            } catch (RuntimeException e) {
                boolean wasRead = read;
                LOGGER.log(
                        Level.WARNING,
                        e,
                        () ->
                                "Unable to claim the MCP webhook subscription "
                                        + id
                                        + (wasRead ? "" : ", kept until the store answers"));
            }
        }
    }
}
