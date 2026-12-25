/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.smithy.internal;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.Header;
import org.restlet.data.MediaType;
import org.restlet.data.Status;
import org.restlet.representation.OutputRepresentation;
import org.restlet.representation.Representation;
import software.amazon.smithy.java.core.schema.ApiOperation;
import software.amazon.smithy.java.core.serde.event.EventStreamingException;
import software.amazon.smithy.java.framework.model.UnknownOperationException;
import software.amazon.smithy.java.http.api.HttpHeaders;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.java.server.Service;
import software.amazon.smithy.java.server.core.Handler;
import software.amazon.smithy.java.server.core.HandlerAssembler;
import software.amazon.smithy.java.server.core.HttpJob;
import software.amazon.smithy.java.server.core.HttpRequest;
import software.amazon.smithy.java.server.core.HttpResponse;
import software.amazon.smithy.java.server.core.OperationHandler;
import software.amazon.smithy.java.server.core.ProtocolHandler;
import software.amazon.smithy.java.server.core.ProtocolResolver;
import software.amazon.smithy.java.server.core.ServiceMatcher;
import software.amazon.smithy.java.server.core.ServiceProtocolResolutionRequest;
import software.amazon.smithy.java.server.core.ServiceProtocolResolutionResult;

/**
 * Runs the calls of the smithy-java services of a started adapter: resolves their operation, runs
 * the SDK's handler chain on the request's thread, rather than the SDK's single-thread
 * orchestrator, and writes the SDK response, within the adapter's limits.
 */
public final class SmithyServerHost implements AutoCloseable {
    /** Whether smithy-java's event stream framing, an optional dependency, is available. */
    private static final boolean EVENT_FRAMING =
            isPresent("software.amazon.smithy.java.aws.events.AwsEventEncoderFactory");

    /** The index of the operation handler in the SDK's handler chain. */
    private static final int OPERATION_HANDLER = 2;

    private static final String CONTENT_TYPE = "content-type";

    private static final String CONTENT_ENCODING = "content-encoding";

    private final String preparedKey = SmithyServerHost.class.getName() + "@" + hashCode();
    private final ProtocolResolver resolver;
    private final List<Handler> handlers;
    private final long maxRequestBytes;
    private final Semaphore slots;
    private final Duration maxCallDuration;
    private final ScheduledThreadPoolExecutor timer;
    private final Set<Call> running = ConcurrentHashMap.newKeySet();

    /** The output event streams being written. */
    private final Set<EventBody> streams = ConcurrentHashMap.newKeySet();

    private volatile boolean closed;

    public SmithyServerHost(
            List<Service> services,
            long maxRequestBytes,
            int maxConcurrentCalls,
            Duration maxCallDuration) {
        resolver =
                new ProtocolResolver(
                        new ServiceMatcher(
                                List.of(
                                        software.amazon.smithy.java.server.Route.builder()
                                                .pathPrefix("/")
                                                .services(services)
                                                .build())));
        handlers = new HandlerAssembler().assembleHandlers(services);
        this.maxRequestBytes = maxRequestBytes;
        this.slots = new Semaphore(maxConcurrentCalls);
        this.maxCallDuration = maxCallDuration;
        timer =
                new ScheduledThreadPoolExecutor(
                        1, Thread.ofPlatform().daemon().name("restlet-smithy-deadlines").factory());
        timer.setRemoveOnCancelPolicy(true);
    }

    /** A request mapped to the SDK below a routing base, with its operation, or none. */
    private record Prepared(
            String remaining, HttpRequest request, ServiceProtocolResolutionResult resolution) {}

    /**
     * Indicates whether a request calls a hosted operation.
     *
     * @param request The request.
     * @return True if the request calls a hosted operation.
     */
    public boolean resolves(Request request) {
        return prepare(request).resolution() != null;
    }

    /**
     * Maps a request to the SDK and resolves its operation, once per request and routing base: the
     * SDK resolves operations on the path below the route that matched, which nested routers move.
     */
    private Prepared prepare(Request request) {
        String remaining = request.getResourceRef().getRemainingPart(false, true);
        if (request.getAttributes().get(preparedKey) instanceof Prepared prepared
                && prepared.remaining().equals(remaining)) {
            return prepared;
        }
        var headers = HttpHeaders.ofModifiable();
        for (Header header : request.getHeaders()) {
            headers.addHeader(header.getName(), header.getValue());
        }
        Representation entity = request.getEntity();
        if (entity != null && entity.getMediaType() != null && !headers.hasHeader(CONTENT_TYPE)) {
            headers.addHeader(CONTENT_TYPE, entity.getMediaType().toString());
        }
        Prepared prepared;
        try {
            URI uri = URI.create(remaining.startsWith("/") ? remaining : "/" + remaining);
            var smithyRequest = new HttpRequest(headers, uri, request.getMethod().getName());
            ServiceProtocolResolutionResult resolution =
                    resolver.resolve(
                            new ServiceProtocolResolutionRequest(
                                    uri, headers, smithyRequest.context(), smithyRequest.method()));
            prepared = new Prepared(remaining, smithyRequest, resolution);
        } catch (UnknownOperationException | IllegalArgumentException e) {
            prepared = new Prepared(remaining, null, null);
        }
        request.getAttributes().put(preparedKey, prepared);
        return prepared;
    }

    /**
     * Handles a call.
     *
     * @param request The request.
     * @param response The response.
     */
    public void handle(Request request, Response response) {
        Prepared prepared = prepare(request);
        if (prepared.resolution() == null) {
            response.setStatus(Status.CLIENT_ERROR_NOT_FOUND);
            return;
        }
        EventStreams events = null;
        if (hasEventStream(prepared.resolution().operation().getApiOperation())) {
            // The server protocols of smithy-java 1.9.1 set no event codec: an input event stream
            // would fail in the SDK's deserializer, and an output one in its serializer, once the
            // operation ran. The adapter reads and writes them in their place.
            events = eventStreams(prepared.resolution());
            if (events == null) {
                response.setStatus(
                        Status.SERVER_ERROR_NOT_IMPLEMENTED,
                        "Event streams of this protocol are not supported by the Smithy server");
                return;
            }
        }
        Representation entity = request.getEntity();
        if ((events == null || !events.hasInputStream())
                && entity != null
                && entity.getSize() > maxRequestBytes) {
            response.setStatus(Status.CLIENT_ERROR_REQUEST_ENTITY_TOO_LARGE);
            return;
        }
        if (!slots.tryAcquire()) {
            response.setStatus(
                    Status.SERVER_ERROR_SERVICE_UNAVAILABLE, "Too many concurrent Smithy calls");
            return;
        }
        Exchange exchange = new Exchange();
        // Runs on a connector I/O thread: a body neither written nor released, as when the peer
        // left before the response was committed, is closed elsewhere.
        response.getDeliverySignal().whenComplete((failure, error) -> delivered(exchange));
        try {
            serve(prepared, events, request, response, exchange);
        } finally {
            // A bodyless response holds no resource of the call once it returns.
            if (response.getEntity() == null) {
                exchange.release();
            }
        }
    }

    /** Ends a delivered call: frees its slot, and closes the body that was not written. */
    private void delivered(Exchange exchange) {
        exchange.release();
        DataStream unsent = exchange.take();
        if (unsent != null) {
            if (unsent instanceof EventBody eventBody) {
                streams.remove(eventBody);
            }
            // Cancelling an event stream waits for the operation's writer to close.
            Thread.ofVirtual().name("restlet-smithy-body-close").start(unsent::close);
        }
    }

    /** Indicates whether an operation streams events in its input or its output. */
    private static boolean hasEventStream(ApiOperation<?, ?> operation) {
        return operation.inputEventBuilderSupplier() != null
                || operation.outputEventBuilderSupplier() != null;
    }

    /**
     * Returns the event streams of a resolved operation, or null if its protocol's are not
     * supported, or if the {@code aws-event-streams} module of smithy-java, which frames them, is
     * missing.
     */
    private EventStreams eventStreams(ServiceProtocolResolutionResult resolution) {
        // The chain is the SDK's protocol, validation and operation handlers.
        if (!EVENT_FRAMING
                || handlers.size() != OPERATION_HANDLER + 1
                || !(handlers.get(0) instanceof ProtocolHandler)
                || !(handlers.get(OPERATION_HANDLER) instanceof OperationHandler)) {
            return null;
        }
        return EventStreams.of(resolution.operation().getApiOperation(), resolution.protocol());
    }

    /** Indicates whether a class is on the class path of this extension. */
    private static boolean isPresent(String className) {
        try {
            Class.forName(className, false, SmithyServerHost.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError _) {
            return false;
        }
    }

    /**
     * The resources a call holds after its operation returned: its slot, and the SDK body of its
     * response until written or closed. Each is given up once, by the first of the response's
     * write, its release and its delivery.
     */
    private final class Exchange {
        private final AtomicBoolean held = new AtomicBoolean(true);
        private final AtomicReference<DataStream> body = new AtomicReference<>();

        void release() {
            if (held.getAndSet(false)) {
                slots.release();
            }
        }

        /** Takes the body, which the caller then writes or closes; null if already taken. */
        DataStream take() {
            return body.getAndSet(null);
        }
    }

    private void serve(
            Prepared prepared,
            EventStreams events,
            Request request,
            Response response,
            Exchange exchange) {
        Call call = new Call(Thread.currentThread());
        running.add(call);
        if (closed) {
            call.interrupt();
        }
        request.getDisconnectSignal().thenAccept(cause -> call.interrupt());
        ScheduledFuture<?> deadline;
        try {
            deadline =
                    timer.schedule(call::expire, maxCallDuration.toNanos(), TimeUnit.NANOSECONDS);
        } catch (RejectedExecutionException e) {
            // The host stopped while this call started.
            call.finish();
            running.remove(call);
            response.setStatus(
                    Status.SERVER_ERROR_SERVICE_UNAVAILABLE, "The Smithy server stopped");
            return;
        }
        var job =
                new HttpJob(
                        prepared.resolution().operation(),
                        prepared.resolution().protocol(),
                        prepared.request(),
                        new HttpResponse(HttpHeaders.ofModifiable()));
        // A call with event streams runs its own first handler, which reads and writes them.
        EventStreamHandler streamHandler = events == null ? null : new EventStreamHandler(events);
        boolean inputEvents = events != null && events.hasInputStream();
        LimitedInputStream body = null;
        boolean expired;
        try {
            Representation entity = request.getEntity();
            if (entity == null || !entity.isAvailable()) {
                prepared.request().setDataStream(DataStream.ofEmpty());
            } else {
                // An input event stream has no overall size: each of its events is bounded.
                body = new LimitedInputStream(entity.getStream(), maxRequestBytes, inputEvents);
                prepared.request()
                        .setDataStream(
                                DataStream.ofInputStream(
                                        body,
                                        prepared.request().headers().contentType(),
                                        inputEvents ? -1 : entity.getSize()));
            }
            run(job, streamHandler);
        } catch (IOException e) {
            response.setStatus(Status.CLIENT_ERROR_BAD_REQUEST, e);
            return;
        } finally {
            deadline.cancel(false);
            expired = call.finish();
            running.remove(call);
        }
        if (body != null && body.isExceeded()) {
            close(job.response().getSerializedValue());
            response.setStatus(Status.CLIENT_ERROR_REQUEST_ENTITY_TOO_LARGE);
        } else if (expired) {
            close(job.response().getSerializedValue());
            response.setStatus(
                    Status.SERVER_ERROR_SERVICE_UNAVAILABLE,
                    "The operation exceeded its maximum duration");
        } else if (streamHandler != null && streamHandler.isStreaming()) {
            writeEvents(job, events, response, exchange);
        } else {
            write(job, response, exchange);
        }
    }

    /**
     * Runs the handlers as the SDK's orchestrator does, but joining on this thread. The protocol
     * handler, first in the chain, serializes a failure in its after step.
     *
     * @param job The call.
     * @param events The handler taking the place of the protocol and validation handlers, or null.
     */
    private void run(HttpJob job, Handler events) {
        var done = new ArrayDeque<Handler>();
        List<Handler> chain =
                events == null ? handlers : List.of(events, handlers.get(OPERATION_HANDLER));
        for (Handler handler : chain) {
            if (job.isFailure() || job.isCompleted()) {
                break;
            }
            done.push(handler);
            join(job, () -> handler.before(job));
        }
        while (!done.isEmpty()) {
            Handler handler = done.pop();
            join(job, () -> handler.after(job));
        }
    }

    /**
     * Runs a step, which may also fail synchronously, recording its failure in the job. An
     * interrupted wait cancels the pending step and keeps the thread interrupted, so the waits of
     * the remaining steps end at once too.
     */
    private static void join(HttpJob job, Supplier<CompletableFuture<Void>> step) {
        CompletableFuture<Void> future;
        try {
            future = step.get();
        } catch (RuntimeException e) {
            job.setFailure(e);
            return;
        }
        try {
            future.get();
        } catch (ExecutionException e) {
            job.setFailure(e.getCause());
        } catch (InterruptedException e) {
            future.cancel(true);
            job.setFailure(e);
            Thread.currentThread().interrupt();
        } catch (CancellationException e) {
            job.setFailure(e);
        }
    }

    private static void write(HttpJob job, Response response, Exchange exchange) {
        var smithyResponse = job.response();
        response.setStatus(Status.valueOf(smithyResponse.getStatusCode()));
        copyHeaders(smithyResponse, response);
        DataStream body = smithyResponse.getSerializedValue();
        if (body == null || body.contentLength() == 0) {
            close(body);
        } else {
            exchange.body.set(body);
            response.setEntity(
                    new OutputRepresentation(
                            body.contentType() == null
                                    ? null
                                    : MediaType.valueOf(body.contentType()),
                            body.contentLength() < 0
                                    ? Representation.UNKNOWN_SIZE
                                    : body.contentLength()) {
                        @Override
                        public void write(OutputStream out) throws IOException {
                            DataStream owned = exchange.take();
                            try (InputStream in =
                                    owned == null
                                            ? InputStream.nullInputStream()
                                            : owned.asInputStream()) {
                                in.transferTo(out);
                            } finally {
                                close(owned);
                                exchange.release();
                            }
                        }

                        @Override
                        public void release() {
                            try {
                                super.release();
                                close(exchange.take());
                            } finally {
                                exchange.release();
                            }
                        }
                    });
        }
    }

    /**
     * Copies the headers of a Smithy response to the Restlet response. The body decides of the
     * type and of the encoding of the entity, the connector of the framing: the other headers are
     * written as serialized.
     */
    private static void copyHeaders(HttpResponse smithyResponse, Response response) {
        smithyResponse
                .headers()
                .forEachEntry(
                        (name, value) -> {
                            if (CONTENT_TYPE.equalsIgnoreCase(name)
                                    || CONTENT_ENCODING.equalsIgnoreCase(name)) {
                                org.restlet.Context.getCurrentLogger()
                                        .log(
                                                java.util.logging.Level.FINE,
                                                "The header \"{0}\" of the Smithy response is not written: the body decides of it.",
                                                name);
                            } else {
                                response.getHeaders().add(name, value);
                            }
                        });
    }

    /**
     * Writes a response whose body is an output event stream, each event as soon as the operation
     * writes it. The stream holds the call's slot until it ends, and the server's stop ends it.
     */
    private void writeEvents(
            HttpJob job, EventStreams events, Response response, Exchange exchange) {
        var smithyResponse = job.response();
        response.setStatus(Status.valueOf(smithyResponse.getStatusCode()));
        copyHeaders(smithyResponse, response);
        EventBody body = (EventBody) smithyResponse.getSerializedValue();
        exchange.body.set(body);
        streams.add(body);
        if (closed) {
            body.abort(stopped());
        }
        response.setEntity(
                new OutputRepresentation(MediaType.valueOf(EventStreams.CONTENT_TYPE)) {
                    @Override
                    public void write(OutputStream out) throws IOException {
                        DataStream owned = exchange.take();
                        try {
                            if (owned != null) {
                                events.writeEvents(body, out);
                            }
                        } finally {
                            try {
                                close(owned);
                            } finally {
                                streams.remove(body);
                                exchange.release();
                            }
                        }
                    }

                    @Override
                    public void release() {
                        try {
                            super.release();
                            DataStream unsent = exchange.take();
                            if (unsent != null) {
                                // Cancelling waits for the operation's writer to close.
                                Thread.ofVirtual()
                                        .name("restlet-smithy-body-close")
                                        .start(unsent::close);
                            }
                        } finally {
                            streams.remove(body);
                            exchange.release();
                        }
                    }
                });
    }

    /** Closes an SDK body that is not written, or no longer needed. */
    private static void close(DataStream body) {
        if (body != null) {
            body.close();
        }
    }

    /**
     * Interrupts the operations still running, ends the output event streams, and stops the
     * deadline timer.
     */
    @Override
    public void close() {
        closed = true;
        running.forEach(Call::interrupt);
        streams.forEach(body -> body.abort(stopped()));
        timer.shutdownNow();
    }

    /** The error message ending an output event stream once the server stops. */
    private static EventStreamingException stopped() {
        return new EventStreamingException("ServiceUnavailableException", "The server stopped");
    }

    /** A running call, interrupted only while its handler chain runs. */
    private static final class Call {
        private final Thread thread;
        private boolean active = true;
        private boolean expired;

        private Call(Thread thread) {
            this.thread = thread;
        }

        synchronized void interrupt() {
            if (active) {
                thread.interrupt();
            }
        }

        synchronized void expire() {
            if (active) {
                expired = true;
                thread.interrupt();
            }
        }

        /** Ends the call on its thread, clearing any interrupt; returns whether it expired. */
        synchronized boolean finish() {
            active = false;
            Thread.interrupted();
            return expired;
        }
    }

    /**
     * A request body that fails once it exceeds the adapter's limit, or, for an input event stream,
     * once one of its events does: each event message starts with its total length.
     */
    static final class LimitedInputStream extends FilterInputStream {
        private final long limit;
        private final boolean perEvent;
        private long count;

        /** The bytes of the current event's length read so far, and their value. */
        private int preludeBytes;

        private long prelude;

        private volatile boolean exceeded;

        /** The byte read by {@link #read()}, counted as the bytes of the other reads. */
        private final byte[] single = new byte[1];

        LimitedInputStream(InputStream in, long limit, boolean perEvent) {
            super(in);
            this.limit = limit;
            this.perEvent = perEvent;
        }

        @Override
        public int read() throws IOException {
            int result = super.read();
            if (result >= 0) {
                single[0] = (byte) result;
                count(single, 0, 1);
            }
            return result;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int result = super.read(buffer, offset, length);
            if (result > 0) {
                count(buffer, offset, result);
            }
            return result;
        }

        @Override
        public long skip(long n) throws IOException {
            if (perEvent) {
                if (n <= 0) {
                    return 0;
                }
                // Reads the skipped bytes, whose event lengths are needed.
                byte[] buffer = new byte[(int) Math.min(n, 8192)];
                return Math.max(read(buffer, 0, buffer.length), 0);
            }
            // At most one byte beyond the limit, so that an oversized body fails as it is consumed.
            long result = super.skip(Math.min(n, limit - count + 1));
            if (result > 0) {
                count += result;
                check(count);
            }
            return result;
        }

        /** Not supported: replayed bytes would be counted twice. */
        @Override
        public boolean markSupported() {
            return false;
        }

        @Override
        public synchronized void mark(int readLimit) {
            // Not supported.
        }

        @Override
        public synchronized void reset() throws IOException {
            throw new IOException("mark/reset not supported");
        }

        boolean isExceeded() {
            return exceeded;
        }

        private void count(byte[] buffer, int offset, int length) throws IOException {
            if (!perEvent) {
                count += length;
                check(count);
                return;
            }
            int end = offset + length;
            int i = offset;
            while (i < end) {
                if (count > 0) {
                    // Within an event: skips its remaining bytes.
                    int skipped = (int) Math.min(count, (long) end - i);
                    count -= skipped;
                    i += skipped;
                } else {
                    prelude = (prelude << 8) | (buffer[i] & 0xFF);
                    i++;
                    if (++preludeBytes == 4) {
                        long total = prelude & 0xFFFFFFFFL;
                        preludeBytes = 0;
                        prelude = 0;
                        check(total);
                        // The decoder rejects lengths below that of the prelude.
                        count = Math.max(0, total - 4);
                    }
                }
            }
        }

        private void check(long size) throws IOException {
            if (size > limit) {
                exceeded = true;
                throw new IOException(
                        (perEvent ? "Request event" : "Request body")
                                + " larger than "
                                + limit
                                + " bytes");
            }
        }
    }
}
