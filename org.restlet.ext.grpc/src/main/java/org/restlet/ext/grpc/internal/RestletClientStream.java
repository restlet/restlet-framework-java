/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.grpc.internal;

import io.grpc.Attributes;
import io.grpc.CallOptions;
import io.grpc.ClientStreamTracer;
import io.grpc.Deadline;
import io.grpc.InternalMetadata;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Status;
import io.grpc.internal.AbstractClientStream;
import io.grpc.internal.GrpcUtil;
import io.grpc.internal.Http2ClientStreamTransportState;
import io.grpc.internal.ReadableBuffers;
import io.grpc.internal.SerializingExecutor;
import io.grpc.internal.StatsTraceContext;
import io.grpc.internal.TransportFrameUtil;
import io.grpc.internal.TransportTracer;
import io.grpc.internal.WritableBuffer;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;
import org.restlet.Client;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.Header;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.engine.connector.StreamResetException;
import org.restlet.engine.header.HeaderConstants;
import org.restlet.representation.OutputRepresentation;
import org.restlet.representation.Representation;
import org.restlet.util.Series;

/**
 * One gRPC call over one HTTP/2 exchange of a borrowed Restlet client, streaming in both
 * directions. The SDK frames and deframes messages; this stream only moves their bytes.
 *
 * <p>The exchange starts with the request headers. The request body is fed frame by frame from a
 * bounded queue, written by the client's background writer, and ends at the half-close; written
 * bytes are reported to the SDK, which derives its readiness from them. The response body is read
 * as it arrives, while the request is still written: bytes handed to the SDK but not yet consumed
 * by its deframer, which only reads the messages the application requested, stay within the queue
 * budget too, so a slow consumer stops the reads, and HTTP/2 flow control stops the server.
 */
@SuppressWarnings("null")
final class RestletClientStream extends AbstractClientStream {
    /**
     * The metadata not sent as headers: set by the transport (the user agent), describing the gRPC
     * body, or changing the routing (the authority, the proxy credentials). The connector already
     * ignores the connection-specific ones, such as "te" or "content-length".
     */
    private static final Set<String> EXCLUDED_METADATA =
            Set.of("user-agent", "content-type", "content-encoding", "host", "proxy-authorization");

    private static final MediaType GRPC = MediaType.valueOf("application/grpc");

    private final SerializingExecutor serial = new SerializingExecutor(Runnable::run);
    private final State state;
    private final Client client;
    private final String target;
    private final String authority;

    /** The transport attributes, with the security level. */
    private final Attributes attributes;

    private final int limit;
    private final int queueBytes;
    private final ExecutorService io;
    private final Consumer<RestletClientStream> finished;
    private final StatsTraceContext stats;

    /** Request frames waiting for the network; also guards the outbound fields below. */
    private final ArrayDeque<byte[]> outbound = new ArrayDeque<>();

    /** Guards {@link #unread}, and wakes the response reader. */
    private final Object inbound = new Object();

    private Metadata headers;
    private volatile Request request;
    private volatile Thread worker;
    private volatile Deadline deadline;
    private volatile boolean done;
    private volatile boolean failed;

    /** Whether the peer reset the stream or the connection failed. */
    private volatile boolean peerGone;

    private boolean started;

    /** Request bytes queued; guarded by {@link #outbound}. */
    private int queued;

    /** Bytes of the latest request message prefix seen, up to 5; guarded by {@link #outbound}. */
    private int prefix;

    /** Message length read from the prefix so far; guarded by {@link #outbound}. */
    private long declared;

    /** Bytes of the latest request message still to come; guarded by {@link #outbound}. */
    private long remaining;

    /** Whether the SDK half-closed the request; guarded by {@link #outbound}. */
    private boolean halfClosed;

    /** Response bytes handed to the SDK but not consumed yet; guarded by {@link #inbound}. */
    private long unread;

    RestletClientStream(
            Client client,
            String origin,
            String authority,
            Attributes attributes,
            MethodDescriptor<?, ?> method,
            Metadata headers,
            CallOptions options,
            ClientStreamTracer[] tracers,
            int limit,
            int queueBytes,
            ExecutorService io,
            Consumer<RestletClientStream> finished) {
        this(
                client,
                origin,
                authority,
                attributes,
                method,
                headers,
                options,
                limit,
                queueBytes,
                io,
                finished,
                StatsTraceContext.newClientContext(tracers, attributes, headers),
                TransportTracer.getDefaultFactory().create());
    }

    private RestletClientStream(
            Client client,
            String origin,
            String authority,
            Attributes attributes,
            MethodDescriptor<?, ?> method,
            Metadata headers,
            CallOptions options,
            int limit,
            int queueBytes,
            ExecutorService io,
            Consumer<RestletClientStream> finished,
            StatsTraceContext stats,
            TransportTracer tracer) {
        super(
                hint -> new Buffer(Math.max(1, Math.min(hint, 16384))),
                stats,
                tracer,
                headers,
                options,
                false);
        this.client = client;
        this.authority = authority;
        this.attributes = attributes;
        target = origin + "/" + method.getFullMethodName();
        this.limit = limit;
        this.queueBytes = queueBytes;
        this.io = io;
        this.finished = finished;
        this.stats = stats;
        state = new State(limit, stats, tracer, options);
        setOnReadyThreshold(Math.max(1, queueBytes / 2));
    }

    @Override
    protected State transportState() {
        return state;
    }

    @Override
    public Attributes getAttributes() {
        return attributes;
    }

    @Override
    public void setDeadline(Deadline value) {
        deadline = value;
        super.setDeadline(value);
    }

    @Override
    public void setAuthority(String value) {
        if (!authority.equals(value)) {
            throw new UnsupportedOperationException("Per-call authority override is not supported");
        }
    }

    @Override
    protected Sink abstractClientStreamSink() {
        return new Sink() {
            @Override
            public void writeHeaders(Metadata metadata, byte[] payload) {
                begin(metadata);
            }

            @Override
            public void writeFrame(WritableBuffer frame, boolean end, boolean flush, int messages) {
                send(frame, end);
            }

            @Override
            public void cancel(Status status) {
                fail(status);
            }
        };
    }

    /** Starts the HTTP/2 exchange with the request headers. */
    private void begin(Metadata metadata) {
        headers = metadata;
        stats.clientOutboundHeaders();
        serial.execute(state::allocated);
        Status failure = null;
        synchronized (outbound) {
            if (!done && !started) {
                started = true;
                try {
                    io.execute(this::exchange);
                } catch (RejectedExecutionException e) {
                    failure = Status.UNAVAILABLE.withCause(e);
                }
            }
        }
        if (failure != null) {
            fail(failure);
        }
    }

    /** Queues a request frame for the writer, and records the half-close. */
    private void send(WritableBuffer frame, boolean end) {
        Status failure = null;
        synchronized (outbound) {
            if (frame instanceof Buffer buffer && !done && !halfClosed) {
                failure = enqueue(buffer);
            }
            if (frame != null) {
                frame.release();
            }
            if (end) {
                halfClosed = true;
            }
            outbound.notifyAll();
        }
        if (failure != null) {
            fail(failure);
        }
    }

    /**
     * Copies a frame into the queue, within its budget; must be called holding {@link #outbound}. A
     * message may only start while the queue is within its budget, as it is for a sender that
     * respects readiness; once started, it may grow up to the message-size limit, whatever the tail
     * of the previous message still queued. The queue so stays within its budget plus one message.
     * Messages are delimited by their gRPC prefixes, since frames do not mark where they start: a
     * message of unknown length is framed before it is counted.
     *
     * @return The failure if the budget is exceeded, null otherwise.
     */
    private Status enqueue(Buffer buffer) {
        int size = buffer.size;
        int offset = 0;
        while (offset < size) {
            if (remaining > 0) {
                long skipped = Math.min(remaining, (long) size - offset);
                remaining -= skipped;
                offset += (int) skipped;
            } else if ((prefix == 0 && queued + offset > queueBytes)
                    || !prefixed(buffer.data[offset])) {
                return Status.RESOURCE_EXHAUSTED.withDescription(
                        "Request queue byte budget exceeded");
            } else {
                offset++;
            }
        }
        if (size > 0) {
            outbound.addLast(Arrays.copyOf(buffer.data, size));
            queued += size;
            onSendingBytes(size);
        }
        return null;
    }

    /**
     * Reads a byte of a message prefix: a compression flag, then a 4-byte big-endian length.
     *
     * @return False if the message exceeds the size limit.
     */
    private boolean prefixed(byte value) {
        if (prefix > 0) {
            declared = (declared << 8) | (value & 0xFF);
        }
        if (++prefix < 5) {
            return true;
        }
        remaining = declared;
        prefix = 0;
        declared = 0;
        return remaining <= limit;
    }

    private void fail(Status status) {
        failed = true;
        Deadline current = deadline;
        Status reported =
                (status.getCode() == Status.Code.UNAVAILABLE
                                && current != null
                                && current.isExpired())
                        // A connection closed once the deadline expired, rather than the stream
                        // reset with CANCEL, is reported like grpc-netty reports the reset, so
                        // that the SDK call turns it into DEADLINE_EXCEEDED.
                        ? Status.CANCELLED
                                .withDescription("gRPC stream ended after the deadline")
                                .withCause(status.getCause())
                        : status;
        serial.execute(
                () -> {
                    if (!done) {
                        state.fail(reported);
                    }
                });
        wake();
        Request active = request;
        if (active != null) {
            active.abort();
        }
        Thread activeWorker = worker;
        if (activeWorker != null && activeWorker != Thread.currentThread()) {
            activeWorker.interrupt();
        }
    }

    /** Wakes the request writer and the response reader, once the call failed or ended. */
    private void wake() {
        synchronized (outbound) {
            outbound.notifyAll();
        }
        synchronized (inbound) {
            inbound.notifyAll();
        }
    }

    private void exchange() {
        worker = Thread.currentThread();
        Response response = null;
        try {
            if (done) {
                return;
            }
            Request call = newRequest();
            request = call;
            if (done || failed || Thread.currentThread().isInterrupted()) {
                call.abort();
                return;
            }
            // A disconnect only wakes the reader and the writer: a peer that reset the stream
            // after its whole response, as a server finishing before the half-close may, leaves
            // that response to be read; one that did not fails the head or the body read.
            call.getDisconnectSignal()
                    .thenAccept(
                            cause -> {
                                peerGone = true;
                                wake();
                            });
            // Returns at the response head; the request body is still written meanwhile.
            response = client.handle(call);
            if (!done) {
                receive(response);
            }
        } catch (IOException | RuntimeException e) {
            Status reset = resetStatus(e);
            fail(
                    reset != null
                            ? reset
                            : Status.UNAVAILABLE
                                    .withDescription("Restlet gRPC exchange failed")
                                    .withCause(e));
        } finally {
            if (response != null && response.getEntity() != null) {
                response.getEntity().release();
            }
            worker = null;
        }
    }

    /** Returns the HTTP/2 request of the call, with the gRPC metadata as headers. */
    private Request newRequest() {
        Request call = new Request(Method.POST, target, requestEntity());
        byte[][] metadata = TransportFrameUtil.toHttp2Headers(headers);
        // Sent as is, so that standard header names such as "authorization" are kept too, except
        // the ones that would change the routing (the authority, the proxy credentials) or the
        // entity.
        Series<Header> raw = new Series<>(Header.class);
        for (int i = 0; i < metadata.length; i += 2) {
            String key = new String(metadata[i], StandardCharsets.US_ASCII);
            if (!key.startsWith(":") && !EXCLUDED_METADATA.contains(key)) {
                raw.add(key, new String(metadata[i + 1], StandardCharsets.US_ASCII));
            }
        }
        // The target selects the peer (the resolved address, or the unresolved target, which the
        // connector resolves or routes by its host name), and the host header the authority as
        // is, with a default port too, like native clients send it.
        raw.add("host", authority);
        call.getAttributes().put(HeaderConstants.ATTRIBUTE_RAW_REQUEST_HEADERS, raw);
        call.getClientInfo().setAgent("restlet-grpc/1.85.1");
        return call;
    }

    /**
     * Returns the status of an exchange failed because the server reset its HTTP/2 stream, mapped
     * from the RST_STREAM error code as the gRPC over HTTP/2 specification does: CANCEL to
     * CANCELLED, REFUSED_STREAM to UNAVAILABLE, ENHANCE_YOUR_CALM to RESOURCE_EXHAUSTED,
     * INADEQUATE_SECURITY to PERMISSION_DENIED, and any other code to INTERNAL.
     *
     * @param cause The failure of the exchange, or null.
     * @return The status, or null if the stream was not reset.
     */
    static Status resetStatus(Throwable cause) {
        for (Throwable t = cause; t != null; t = t.getCause()) {
            if (t instanceof StreamResetException reset) {
                long code = reset.getErrorCode();
                GrpcUtil.Http2Error error = GrpcUtil.Http2Error.forCode(code);
                // NO_ERROR maps to INTERNAL as the specification says, where grpc-netty reports
                // UNAVAILABLE. A REFUSED_STREAM is reported as processed, unlike grpc-netty does:
                // only retries would act on it, and the adapter's channel disables them.
                Status status =
                        switch (error == null ? GrpcUtil.Http2Error.INTERNAL_ERROR : error) {
                            case CANCEL -> Status.CANCELLED;
                            case REFUSED_STREAM -> Status.UNAVAILABLE;
                            case ENHANCE_YOUR_CALM -> Status.RESOURCE_EXHAUSTED;
                            case INADEQUATE_SECURITY -> Status.PERMISSION_DENIED;
                            default -> Status.INTERNAL;
                        };
                return status.withDescription(
                                "Received RST_STREAM with error code "
                                        + (error == null ? Long.toString(code) : error.name()))
                        .withCause(cause);
            }
        }
        return null;
    }

    /** Hands the response head, body and trailers to the SDK. */
    private void receive(Response response) throws IOException {
        if (response.getProtocol() == null || !"2.0".equals(response.getProtocol().getVersion())) {
            Throwable cause = response.getStatus().getThrowable();
            Status reset = resetStatus(cause);
            fail(
                    reset != null
                            ? reset
                            : Status.UNAVAILABLE
                                    .withDescription("gRPC requires an HTTP/2 response")
                                    .withCause(cause));
            return;
        }
        Metadata initial = metadata(response.getHeaders());
        initial.put(
                InternalMetadata.keyOf(":status", Metadata.ASCII_STRING_MARSHALLER),
                Integer.toString(response.getStatus().getCode()));
        if (response.getEntity() != null && response.getEntity().getMediaType() != null) {
            initial.put(
                    Metadata.Key.of("content-type", Metadata.ASCII_STRING_MARSHALLER),
                    response.getEntity().getMediaType().toString());
        }
        if (response.getHeaders().getFirstValue("grpc-status", true) != null) {
            serial.execute(() -> state.trailers(initial));
            return;
        }
        serial.execute(() -> state.headers(initial));
        if (response.getEntity() != null) {
            try (var input = response.getEntity().getStream()) {
                if (input != null && !readAll(input)) {
                    return;
                }
            }
        }
        Metadata trailers = metadata(response.getTrailers());
        serial.execute(() -> state.trailers(trailers));
    }

    /**
     * Hands the response body to the SDK as it arrives, within the queue budget.
     *
     * @return False if the call ended before the end of the body.
     */
    private boolean readAll(InputStream input) throws IOException {
        byte[] chunk = new byte[16384];
        for (; ; ) {
            int room;
            synchronized (inbound) {
                try {
                    // Once the peer is gone, what the connector received is read regardless.
                    while (unread >= queueBytes && !done && !failed && !peerGone) {
                        inbound.wait();
                    }
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException("Interrupted reading the gRPC response");
                }
                if (done || failed) {
                    return false;
                }
                // A live peer is read within the budget; once it is gone, what the connector
                // buffered is drained in whole chunks.
                room = peerGone ? chunk.length : (int) Math.min(chunk.length, queueBytes - unread);
            }
            int count = input.read(chunk, 0, room);
            if (count < 0) {
                return true;
            }
            if (count > 0) {
                synchronized (inbound) {
                    unread += count;
                }
                byte[] bytes = Arrays.copyOf(chunk, count);
                serial.execute(() -> state.data(bytes));
            }
        }
    }

    /** Returns the request entity, written by the client's background writer from the queue. */
    private Representation requestEntity() {
        return new OutputRepresentation(GRPC, Representation.UNKNOWN_SIZE) {
            @Override
            public void write(OutputStream output) throws IOException {
                for (byte[] data = nextFrame(); data != null; data = nextFrame()) {
                    output.write(data);
                    output.flush();
                    int sent = data.length;
                    serial.execute(() -> state.sent(sent));
                }
            }
        };
    }

    /**
     * Waits for the next request frame to write.
     *
     * @return The frame, or null once the request ends normally: half-closed, or the call ended.
     * @throws IOException If the call failed or the peer is gone, so the request is not complete.
     */
    private byte[] nextFrame() throws IOException {
        synchronized (outbound) {
            try {
                while (outbound.isEmpty() && !halfClosed && !done && !failed && !peerGone) {
                    outbound.wait();
                }
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("Interrupted writing the gRPC request");
            }
            if (failed || peerGone) {
                throw new IOException("gRPC request not completed");
            }
            byte[] data = outbound.pollFirst();
            if (data != null) {
                queued -= data.length;
            }
            return data;
        }
    }

    private static Metadata metadata(Series<Header> headers) {
        var values = new ArrayList<byte[]>();
        for (Header header : headers) {
            values.add(
                    header.getName()
                            .toLowerCase(java.util.Locale.ROOT)
                            .getBytes(StandardCharsets.US_ASCII));
            values.add(header.getValue().getBytes(StandardCharsets.US_ASCII));
        }
        return InternalMetadata.newMetadata(
                TransportFrameUtil.toRawSerializedHeaders(values.toArray(byte[][]::new)));
    }

    private final class State extends Http2ClientStreamTransportState {
        private boolean allocatedOnce;
        private Status pendingFailure;

        private State(
                int limit, StatsTraceContext stats, TransportTracer tracer, CallOptions options) {
            super(limit, stats, tracer, options);
        }

        private void allocated() {
            allocatedOnce = true;
            if (!done) {
                if (pendingFailure != null) {
                    transportReportStatus(pendingFailure, true, new Metadata());
                } else {
                    onStreamAllocated();
                }
            }
        }

        private void fail(Status status) {
            if (allocatedOnce) {
                transportReportStatus(status, true, new Metadata());
            } else if (pendingFailure == null) {
                // Shutdown may arrive after stream creation but before SDK listener installation.
                pendingFailure = status;
            }
        }

        private void headers(Metadata metadata) {
            if (!done) {
                transportHeadersReceived(metadata);
            }
        }

        private void data(byte[] bytes) {
            if (!done) {
                transportDataReceived(ReadableBuffers.wrap(bytes), false);
            }
        }

        private void trailers(Metadata metadata) {
            if (!done) {
                transportTrailersReceived(metadata);
            }
        }

        private void sent(int count) {
            if (!done) {
                onSentBytes(count);
            }
        }

        @Override
        public void runOnTransportThread(Runnable runnable) {
            serial.execute(runnable);
        }

        @Override
        public void bytesRead(int count) {
            // The deframer consumed response bytes: free that much of the inbound budget.
            synchronized (inbound) {
                unread -= count;
                inbound.notifyAll();
            }
        }

        @Override
        public void deframeFailed(Throwable cause) {
            // Also abort the HTTP exchange, whose worker may be blocked reading the body.
            RestletClientStream.this.fail(Status.fromThrowable(cause));
        }

        @Override
        protected void http2ProcessingFailed(
                Status status, boolean stopDelivery, Metadata trailers) {
            transportReportStatus(status, stopDelivery, trailers);
        }

        @Override
        public void deframerClosed(boolean partial) {
            // Release the call slot first: the SDK notifies the caller from super.deframerClosed(),
            // and a caller that starts its next call right away must not find the slot still taken.
            if (!done) {
                done = true;
                wake();
                endRequest();
                finished.accept(RestletClientStream.this);
            }
            super.deframerClosed(partial);
        }

        /**
         * Ends the request once the call ended, as when a server answers before the half-close: its
         * queued frames are dropped and the exchange is aborted, which resets an HTTP/2 stream
         * whose request is unfinished, even once the entity writer returned, and releases a writer
         * blocked by flow control. The connector ignores the abort of a completed exchange, and the
         * call's own status is already reported.
         */
        private void endRequest() {
            boolean begun;
            synchronized (outbound) {
                begun = started;
                outbound.clear();
                queued = 0;
                outbound.notifyAll();
            }
            Request active = request;
            if (begun && active != null) {
                active.abort();
            }
        }
    }

    private static final class Buffer implements WritableBuffer {
        private final byte[] data;
        private int size;

        private Buffer(int capacity) {
            data = new byte[capacity];
        }

        @Override
        public void write(byte[] source, int offset, int length) {
            System.arraycopy(source, offset, data, size, length);
            size += length;
        }

        @Override
        public void write(byte value) {
            data[size++] = value;
        }

        @Override
        public int writableBytes() {
            return data.length - size;
        }

        @Override
        public int readableBytes() {
            return size;
        }

        @Override
        public void release() {
            Arrays.fill(data, (byte) 0);
        }
    }
}
