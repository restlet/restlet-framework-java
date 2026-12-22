/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp.internal;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.JsonRpc;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.client.McpResponseLostException;
import io.modelcontextprotocol.modern.client.transport.McpClientTransport;
import io.modelcontextprotocol.modern.client.transport.McpTransportRequest;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.InterruptedIOException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import org.restlet.Client;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.data.Preference;
import org.restlet.data.ServerSentEvent;
import org.restlet.data.Status;
import org.restlet.ext.mcp.McpProtocol;
import org.restlet.representation.EventStreamReader;
import org.restlet.representation.Representation;
import org.restlet.representation.StringRepresentation;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Operators;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;
import reactor.util.context.ContextView;

/**
 * Sends MCP {@code 2026-07-28} requests over a borrowed, started Restlet HTTP connector, one POST
 * each, and streams back what answers them: the notifications the server sends first, then the
 * response. Calls are admitted within the call limit and timeout; listen streams within their own
 * limit, without timeout. Messages are read as they are demanded, so a slow subscriber holds back
 * the server rather than filling memory. Cancelling a request aborts its HTTP exchange, which the
 * server sees as a cancellation. It never retries or reconnects. It is the transport of the SDK's
 * modern client, which it serves within the same limits.
 */
public final class McpModernHttpTransport implements McpClientTransport {
    private static final String BASE64_PREFIX = "=?base64?";
    private static final String BASE64_SUFFIX = "?=";

    /**
     * The JSON-RPC errors the SDK's client, or a dual-era client, acts on by their code, whatever
     * their {@code 4xx} status: an unsupported version, a header mismatch, a missing client
     * capability. Keep in step with the modern errors of {@code McpClientAdapter.isLegacy}.
     */
    private static final Set<Integer> SDK_ERRORS =
            Set.of(
                    McpProtocol.UNSUPPORTED_PROTOCOL_VERSION,
                    McpSchema.ErrorCodes.HEADER_MISMATCH,
                    McpSchema.ErrorCodes.MISSING_REQUIRED_CLIENT_CAPABILITY);

    /**
     * The characters an event may have beyond its message: field names, comments and the other
     * fields. Each message is limited in bytes on its own.
     */
    private static final int MAX_FRAMING_CHARS = 8192;

    /** Delivers the messages received, each run on a new virtual thread. */
    private static final Scheduler DELIVERY =
            Schedulers.fromExecutorService(
                    Executors.newVirtualThreadPerTaskExecutor(), "restlet-mcp-delivery");

    private final Client client;
    private final String target;
    private final McpJsonMapper mapper;
    private final int maxMessageBytes;
    private final Consumer<Request> customizer;
    private final BiConsumer<Request, ContextView> callCustomizer;
    private final Duration timeout;
    private final McpWorkers calls;
    private final McpWorkers listeners;
    private final Set<Request> requests = ConcurrentHashMap.newKeySet();
    private volatile McpSchema.LoggingLevel logLevel;
    private volatile Function<McpSchema.LoggingMessageParams, Mono<Void>> logHandler;
    private volatile boolean closed;

    /**
     * @param client The borrowed, started HTTP connector, not following redirects.
     * @param target The MCP endpoint URI.
     * @param mapper The JSON mapper.
     * @param maxMessageBytes The size limit of each message, sent or received.
     * @param maxConcurrentCalls The number of calls in flight at once.
     * @param timeout The time limit of each call, listen streams excepted.
     * @param customizer Adds to each request, such as credentials.
     * @param callCustomizer Adds to each request what its call carries: it gets the Reactor context
     *     the call was subscribed with.
     */
    public McpModernHttpTransport(
            Client client,
            String target,
            McpJsonMapper mapper,
            int maxMessageBytes,
            int maxConcurrentCalls,
            Duration timeout,
            Consumer<Request> customizer,
            BiConsumer<Request, ContextView> callCustomizer) {
        this.client = Objects.requireNonNull(client, "client");
        this.target = Objects.requireNonNull(target, "target");
        this.mapper = Objects.requireNonNull(mapper, "mapper");
        this.maxMessageBytes = maxMessageBytes;
        this.customizer = Objects.requireNonNull(customizer, "customizer");
        this.callCustomizer = Objects.requireNonNull(callCustomizer, "callCustomizer");
        this.timeout = timeout;
        calls = new McpWorkers(maxConcurrentCalls, timeout);
        listeners = new McpWorkers(McpProtocol.DEFAULT_MAX_LISTEN_STREAMS, null, timeout);
    }

    /**
     * Sets the log level each request asks for, unless it asks for one itself, and what receives
     * the log messages the server sends on a request's stream (see {@link McpLogMessages}). To be
     * set before the first request.
     *
     * @param level The level, or null for none.
     * @param handler The handler, or null to pass the log messages on as the other messages.
     */
    public void setLogs(
            McpSchema.LoggingLevel level,
            Function<McpSchema.LoggingMessageParams, Mono<Void>> handler) {
        logLevel = level;
        logHandler = handler;
    }

    /**
     * Sends a request of the SDK's client, within the call limit, or the listen limit for a {@code
     * subscriptions/listen} stream. The round timeout the client gives is the request's only time
     * limit: the client sends a round without one on purpose, such as after an accepted URL
     * elicitation. Once the request reached the connector, an exchange that breaks before its
     * response, such as a stream the server or a proxy closes, or a connection lost before the
     * response's head (statuses 1001 and 1002), fails with {@link McpResponseLostException}, as the
     * client expects. A request refused before it is sent, such as over a limit, fails as it is,
     * and so does an HTTP failure, which keeps its status.
     */
    @Override
    public Flux<JsonRpc.JSONRPCMessage> exchange(McpTransportRequest request) {
        boolean listen = McpSchema.METHOD_SUBSCRIPTIONS_LISTEN.equals(request.method());
        Flux<JsonRpc.JSONRPCMessage> sent =
                send(
                        request.message(),
                        request.protocolVersion(),
                        request.name(),
                        request.paramHeaders(),
                        listen,
                        null,
                        (error, dispatched) ->
                                dispatched && isLost(error)
                                        ? new McpResponseLostException(request.method(), error)
                                        : error);
        return listen ? sent : request.withRoundTimeout(sent);
    }

    /** Whether a failure after dispatch broke the exchange, rather than answered it. */
    private static boolean isLost(Throwable error) {
        if (error instanceof McpHttpStatusException status) {
            return status.getStatusCode() == Status.CONNECTOR_ERROR_COMMUNICATION.getCode()
                    || status.getStatusCode() == Status.CONNECTOR_ERROR_INTERNAL.getCode();
        }
        return error instanceof IOException;
    }

    /** Sends the {@code Mcp-Param-*} headers of the tools' {@code x-mcp-header} arguments. */
    @Override
    public boolean mirrorsToolParams() {
        return true;
    }

    /**
     * Sends a request, and streams back the messages answering it: notifications, then its
     * response, after which the stream completes. Responses to other requests are dropped, and the
     * stream fails if it ends without its response. Cancelling the stream aborts the exchange.
     *
     * @param rpc The request.
     * @param version The value of the {@code MCP-Protocol-Version} header.
     * @param name The value of the {@code Mcp-Name} header, or null.
     * @param params The values of the {@code Mcp-Param-*} headers, by name.
     * @param listen Whether this is a {@code subscriptions/listen} stream, without time limit.
     * @return The messages answering the request.
     */
    public Flux<JsonRpc.JSONRPCMessage> send(
            JsonRpc.JSONRPCRequest rpc,
            String version,
            String name,
            Map<String, String> params,
            boolean listen) {
        return send(
                rpc,
                version,
                name,
                params,
                listen,
                listen ? null : timeout,
                (error, sent) -> error);
    }

    /**
     * Sends a request within a time limit, or none, its failure mapped knowing whether the request
     * reached the connector.
     */
    private Flux<JsonRpc.JSONRPCMessage> send(
            JsonRpc.JSONRPCRequest given,
            String version,
            String name,
            Map<String, String> params,
            boolean listen,
            Duration limit,
            BiFunction<Throwable, Boolean, Throwable> failure) {
        JsonRpc.JSONRPCRequest rpc = McpLogMessages.withLevel(given, logLevel);
        Flux<JsonRpc.JSONRPCMessage> received =
                Flux.<JsonRpc.JSONRPCMessage>create(
                                sink -> {
                                    ContextView context = sink.contextView();
                                    AtomicReference<Request> active = new AtomicReference<>();
                                    AtomicBoolean dispatched = new AtomicBoolean();
                                    Demand demand = new Demand();
                                    sink.onRequest(demand::add);
                                    Emitter emitter =
                                            message -> {
                                                demand.take();
                                                sink.next(message);
                                            };
                                    Disposable running =
                                            (listen ? listeners : calls)
                                                    .submit(
                                                            release ->
                                                                    exchange(
                                                                            rpc,
                                                                            version,
                                                                            name,
                                                                            params,
                                                                            active,
                                                                            dispatched,
                                                                            emitter,
                                                                            context,
                                                                            release),
                                                            () -> abort(active.get()),
                                                            limit)
                                                    .subscribe(
                                                            null,
                                                            error ->
                                                                    sink.error(
                                                                            failure.apply(
                                                                                    error,
                                                                                    dispatched
                                                                                            .get())),
                                                            sink::complete);
                                    sink.onCancel(running);
                                })
                        // What follows runs off the worker, which then frees its slot without
                        // waiting. The worker reads only what this bounded queue has room for.
                        // Each delivery runs on a thread of its own: a subscriber that cancels on
                        // the response, as the SDK's client does, and then blocks, such as an
                        // elicitation handler making a call, holds no pooled thread that the next
                        // exchange would wait behind.
                        .publishOn(DELIVERY);
        return McpLogMessages.deliver(received, mapper, logHandler);
    }

    private void exchange(
            JsonRpc.JSONRPCRequest rpc,
            String version,
            String name,
            Map<String, String> params,
            AtomicReference<Request> active,
            AtomicBoolean dispatched,
            Emitter sink,
            ContextView context,
            Runnable release)
            throws IOException {
        if (closed) {
            throw new IOException("MCP client is closed");
        }
        Request request = request(rpc, version, name, params, context);
        active.set(request);
        requests.add(request);
        Response response = null;
        try {
            if (closed || Thread.currentThread().isInterrupted()) {
                request.abort();
                throw new IOException("MCP exchange cancelled");
            }
            dispatched.set(true);
            response = client.handle(request);
            Representation entity = response.getEntity();
            MediaType type = entity == null ? null : entity.getMediaType();
            if (type != null && MediaType.TEXT_EVENT_STREAM.isCompatible(type)) {
                stream(entity, response, rpc, sink, release);
            } else if (type != null && MediaType.APPLICATION_JSON.isCompatible(type)) {
                JsonRpc.JSONRPCMessage message = single(entity, response, rpc);
                // Before the answer is handed over: its subscriber may answer it with a call of its
                // own, such as an elicitation handler, which would find the permit still held.
                release.run();
                sink.emit(message);
            } else {
                throw new McpHttpStatusException(
                        "MCP HTTP failure: " + response.getStatus(),
                        response.getStatus().getCode(),
                        response.getStatus().getThrowable());
            }
        } finally {
            if (response != null && response.getEntity() != null) {
                response.getEntity().release();
            }
            requests.remove(request);
        }
    }

    /**
     * The message as an entity that can be read again, which a request customizer may need: the
     * signer of AWS Signature Version 4 hashes the body before it is sent, and refuses, or leaves
     * unsigned, a transient entity such as a {@code ByteArrayRepresentation}.
     */
    public static Representation repeatable(byte[] message) {
        return new StringRepresentation(
                new String(message, StandardCharsets.UTF_8), MediaType.APPLICATION_JSON);
    }

    private Request request(
            JsonRpc.JSONRPCRequest rpc,
            String version,
            String name,
            Map<String, String> params,
            ContextView context)
            throws IOException {
        Request request =
                new Request(
                        Method.POST,
                        target,
                        repeatable(McpMessages.encode(mapper, rpc, maxMessageBytes)));
        customizer.accept(request);
        callCustomizer.accept(request, context);
        request.getHeaders().set(McpProtocol.VERSION_HEADER, version);
        request.getHeaders().set("Mcp-Method", rpc.method());
        if (name != null) {
            request.getHeaders().set("Mcp-Name", headerValue(name));
        }
        params.forEach(
                (header, value) ->
                        request.getHeaders().set("Mcp-Param-" + header, headerValue(value)));
        request.getClientInfo()
                .setAcceptedMediaTypes(
                        List.of(
                                new Preference<>(MediaType.APPLICATION_JSON),
                                new Preference<>(MediaType.TEXT_EVENT_STREAM)));
        return request;
    }

    /** A JSON reply: the response, success or error, whatever the HTTP status. */
    private JsonRpc.JSONRPCMessage single(
            Representation entity, Response response, JsonRpc.JSONRPCRequest rpc)
            throws IOException {
        Object id = rpc.id();
        byte[] body;
        try (InputStream input = entity.getStream()) {
            body = McpMessages.read(input, maxMessageBytes);
        }
        JsonRpc.JSONRPCMessage message;
        try {
            message = JsonRpc.deserializeMessage(mapper, McpMessages.utf8(body));
        } catch (IOException | RuntimeException e) {
            throw new McpHttpStatusException(
                    "MCP HTTP failure: " + response.getStatus(), response.getStatus().getCode(), e);
        }
        if (!(message instanceof JsonRpc.JSONRPCResponse reply) || !sameId(reply.id(), id)) {
            if (response.getStatus().isError()) {
                // Not an answer to this request, such as a legacy server's error without an id.
                throw new McpHttpStatusException(
                        "MCP HTTP failure: " + response.getStatus(),
                        response.getStatus().getCode(),
                        null);
            }
            throw new IOException("MCP JSON reply must be the response to its request");
        }
        if (reply.error() != null && response.getStatus().isServerError()) {
            // Keeps the status, which tells a failing server from a legacy one.
            throw new McpServerErrorException(reply.error(), response.getStatus().getCode());
        }
        refused(reply, response.getStatus(), rpc);
        return message;
    }

    /**
     * Throws the JSON-RPC error answering {@code server/discover} with a {@code 4xx} that refuses
     * the client, such as a 401 or 429, keeping that status, which tells a refused client from a
     * legacy server. Other requests, and the errors the SDK's client acts on, go to the SDK's
     * client as before.
     */
    private static void refused(
            JsonRpc.JSONRPCResponse reply, Status status, JsonRpc.JSONRPCRequest rpc) {
        if (reply.error() != null
                && McpSchema.METHOD_SERVER_DISCOVER.equals(rpc.method())
                && status.isClientError()
                && !McpHttpStatusException.isUnsupportedRequest(status.getCode())
                && !SDK_ERRORS.contains(reply.error().code())) {
            throw new McpClientRefusedException(reply.error(), status.getCode());
        }
    }

    /**
     * An event stream: each message as it comes, until the response to the request. Responses to
     * other requests are dropped. The stream must be valid UTF-8, and each message within the
     * message size limit, in bytes.
     */
    private void stream(
            Representation entity,
            Response answer,
            JsonRpc.JSONRPCRequest rpc,
            Emitter sink,
            Runnable release)
            throws IOException {
        Object id = rpc.id();
        InputStream stream = entity.getStream();
        if (stream == null) {
            throw new IOException("MCP event stream without content");
        }
        try (InputStream input = stream;
                EventStreamReader reader =
                        new EventStreamReader(
                                new InputStreamReader(
                                        input,
                                        StandardCharsets.UTF_8
                                                .newDecoder()
                                                .onMalformedInput(CodingErrorAction.REPORT)
                                                .onUnmappableCharacter(
                                                        CodingErrorAction.REPORT)))) {
            // Characters bound the event as read, its framing included; bytes bound its message.
            reader.setMaxEventSize(
                    (int) Math.min(Integer.MAX_VALUE, (long) maxMessageBytes + MAX_FRAMING_CHARS));
            for (ServerSentEvent event = reader.readEvent();
                    event != null;
                    event = reader.readEvent()) {
                String data = event.getData();
                if (data == null || data.isEmpty()) {
                    continue; // A heartbeat.
                }
                if (utf8Length(data) > maxMessageBytes) {
                    throw new McpMessages.MessageLimitException(
                            "MCP message exceeds " + maxMessageBytes + " bytes");
                }
                JsonRpc.JSONRPCMessage message = JsonRpc.deserializeMessage(mapper, data);
                boolean response = message instanceof JsonRpc.JSONRPCResponse;
                boolean ours = response && sameId(((JsonRpc.JSONRPCResponse) message).id(), id);
                if (ours) {
                    // As for a single reply: a probe's error keeps the status of its stream.
                    JsonRpc.JSONRPCResponse reply = (JsonRpc.JSONRPCResponse) message;
                    if (reply.error() != null
                            && answer.getStatus().isServerError()
                            && McpSchema.METHOD_SERVER_DISCOVER.equals(rpc.method())) {
                        throw new McpServerErrorException(
                                reply.error(), answer.getStatus().getCode());
                    }
                    refused(reply, answer.getStatus(), rpc);
                    release.run(); // As for a single reply: the subscriber may call at once.
                }
                if (!response || ours) {
                    sink.emit(message); // Another request's response is dropped.
                }
                if (ours) {
                    return;
                }
            }
        }
        if (answer.getStatus().isError() && McpSchema.METHOD_SERVER_DISCOVER.equals(rpc.method())) {
            // As for a single reply without its response: the probe goes by its status.
            throw new McpHttpStatusException(
                    "MCP HTTP failure: " + answer.getStatus(), answer.getStatus().getCode(), null);
        }
        throw new IOException("MCP event stream ended without a response");
    }

    /** The number of UTF-8 bytes of a well-formed string. */
    private static long utf8Length(String value) {
        long bytes = 0;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x80) {
                bytes += 1;
            } else if (c < 0x800 || Character.isSurrogate(c)) {
                bytes += 2; // Each surrogate: 2 of its supplementary character's 4 bytes.
            } else {
                bytes += 3;
            }
        }
        return bytes;
    }

    /**
     * Whether two JSON-RPC ids are the same, across their JSON number forms, exactly: 1 and 1.0
     * are, 1 and 1.5 aren't.
     *
     * @param a An id.
     * @param b Another id.
     * @return True if they are the same.
     */
    public static boolean sameId(Object a, Object b) {
        return Objects.equals(McpMessages.idKey(a), McpMessages.idKey(b));
    }

    /**
     * A header value as MCP sends it: as is when it is printable ASCII without surrounding spaces,
     * else UTF-8 in base64 between {@code =?base64?} and {@code ?=}.
     *
     * @param value The value.
     * @return The header value.
     */
    public static String headerValue(String value) {
        boolean plain =
                !value.startsWith(BASE64_PREFIX)
                        && value.strip().equals(value)
                        && value.chars().allMatch(c -> c >= 0x20 && c <= 0x7e);
        return plain
                ? value
                : BASE64_PREFIX
                        + Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8))
                        + BASE64_SUFFIX;
    }

    private static void abort(Request request) {
        if (request != null) {
            request.abort();
        }
    }

    /** Hands a message on, once it is demanded. */
    @FunctionalInterface
    private interface Emitter {
        void emit(JsonRpc.JSONRPCMessage message) throws IOException;
    }

    /** The messages demanded and not handed on yet. Cancelling interrupts a worker waiting. */
    private static final class Demand {
        private long requested;

        synchronized void add(long count) {
            requested = Operators.addCap(requested, count);
            notifyAll();
        }

        synchronized void take() throws InterruptedIOException {
            try {
                while (requested == 0) {
                    wait();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("MCP exchange cancelled");
            }
            if (requested != Long.MAX_VALUE) {
                requested--;
            }
        }
    }

    /**
     * Whether this transport was closed, such as by the stop of its client adapter.
     *
     * @return True once closed.
     */
    public boolean isClosed() {
        return closed;
    }

    /** Aborts the exchanges in flight and refuses new ones. */
    public void close() throws IOException {
        closed = true;
        requests.forEach(Request::abort);
        try {
            calls.close();
        } finally {
            listeners.close();
        }
    }
}
