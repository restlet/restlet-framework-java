/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.grpc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.protobuf.StringValue;
import io.grpc.CallOptions;
import io.grpc.ClientCall;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCall;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.protobuf.ProtoUtils;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.ServerCalls;
import io.grpc.stub.StreamObserver;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.restlet.ext.grpc.GrpcPeers.Pairing;

/**
 * Interoperability of the Restlet adapters with grpc-java's own Netty transport, and with each
 * other: metadata and terminal statuses, cancellation and shutdown of open bidirectional calls,
 * full-duplex exchanges and receive demand. Supersedes the R0 spike's handwritten transports.
 */
class GrpcInteropTestCase {
    private static final MethodDescriptor<StringValue, StringValue> ECHO =
            MethodDescriptor.<StringValue, StringValue>newBuilder()
                    .setType(MethodDescriptor.MethodType.UNARY)
                    .setFullMethodName("review.Interop/Echo")
                    .setRequestMarshaller(ProtoUtils.marshaller(StringValue.getDefaultInstance()))
                    .setResponseMarshaller(ProtoUtils.marshaller(StringValue.getDefaultInstance()))
                    .build();
    private static final MethodDescriptor<StringValue, StringValue> CONTROL =
            ECHO.toBuilder()
                    .setType(MethodDescriptor.MethodType.SERVER_STREAMING)
                    .setFullMethodName("review.Interop/Control")
                    .build();
    private static final MethodDescriptor<StringValue, StringValue> CHAT =
            ECHO.toBuilder()
                    .setType(MethodDescriptor.MethodType.BIDI_STREAMING)
                    .setFullMethodName("review.Interop/Chat")
                    .build();
    private static final MethodDescriptor<StringValue, StringValue> HOLD =
            ECHO.toBuilder()
                    .setType(MethodDescriptor.MethodType.BIDI_STREAMING)
                    .setFullMethodName("review.Interop/Hold")
                    .build();
    private static final Metadata.Key<String> TEXT =
            Metadata.Key.of("x-interop-text", Metadata.ASCII_STRING_MARSHALLER);
    private static final Metadata.Key<byte[]> BINARY =
            Metadata.Key.of("x-interop-bin", Metadata.BINARY_BYTE_MARSHALLER);
    private static final Metadata.Key<byte[]> DETAILS =
            Metadata.Key.of("grpc-status-details-bin", Metadata.BINARY_BYTE_MARSHALLER);
    private static final Metadata.Key<String> AUTHORITY =
            Metadata.Key.of("x-interop-authority", Metadata.ASCII_STRING_MARSHALLER);
    private static final byte[] BYTES = {0, 1, (byte) 255};

    private final GrpcPeers peers = new GrpcPeers();

    /** Request messages received by the services. */
    private final Semaphore received = new Semaphore(0);

    /** Cancellations seen by the services. */
    private final Semaphore cancelled = new Semaphore(0);

    private final AtomicInteger cancellations = new AtomicInteger();
    private final AtomicReference<Throwable> unexpected = new AtomicReference<>();

    @AfterEach
    void cleanup() throws Exception {
        peers.close();
    }

    private ManagedChannel start(Pairing pairing) throws Exception {
        peers.start(pairing, service());
        return peers.channel;
    }

    private static CallOptions deadline() {
        return CallOptions.DEFAULT.withDeadlineAfter(30, TimeUnit.SECONDS);
    }

    /**
     * Echo, an echoing Chat, Hold, which receives messages and never answers, and Control, which
     * answers with the metadata it received in the way its request message names.
     */
    private ServerServiceDefinition service() {
        return ServerServiceDefinition.builder("review.Interop")
                .addMethod(
                        ECHO,
                        ServerCalls.asyncUnaryCall(
                                (StringValue request, StreamObserver<StringValue> out) -> {
                                    out.onNext(request);
                                    out.onCompleted();
                                }))
                .addMethod(CHAT, ServerCalls.asyncBidiStreamingCall(out -> observe(out, true)))
                .addMethod(HOLD, ServerCalls.asyncBidiStreamingCall(out -> observe(out, false)))
                .addMethod(CONTROL, GrpcInteropTestCase::control)
                .build();
    }

    /** Counts the received messages and the cancellation, echoing the messages if asked. */
    private StreamObserver<StringValue> observe(StreamObserver<StringValue> out, boolean echo) {
        var server = (ServerCallStreamObserver<StringValue>) out;
        server.setOnCancelHandler(
                () -> {
                    cancellations.incrementAndGet();
                    cancelled.release();
                });
        return new StreamObserver<>() {
            @Override
            public void onNext(StringValue value) {
                received.release();
                if (echo) {
                    out.onNext(StringValue.of("echo:" + value.getValue()));
                }
            }

            @Override
            public void onError(Throwable cause) {
                if (Status.fromThrowable(cause).getCode() != Status.Code.CANCELLED) {
                    unexpected.set(cause);
                }
            }

            @Override
            public void onCompleted() {
                out.onCompleted();
            }
        };
    }

    private static ServerCall.Listener<StringValue> control(
            ServerCall<StringValue, StringValue> call, Metadata headers) {
        call.request(1);
        return new ServerCall.Listener<>() {
            private String mode;

            @Override
            public void onMessage(StringValue request) {
                mode = request.getValue();
            }

            @Override
            public void onHalfClose() {
                Metadata trailers = new Metadata();
                trailers.put(AUTHORITY, call.getAuthority());
                texts(headers).forEach(value -> trailers.put(TEXT, value));
                trailers.put(DETAILS, headers.get(BINARY));
                if (!"trailers-only".equals(mode)) {
                    Metadata initial = new Metadata();
                    texts(headers).forEach(value -> initial.put(TEXT, value));
                    initial.put(BINARY, headers.get(BINARY));
                    call.sendHeaders(initial);
                }
                if ("success".equals(mode) || "late-error".equals(mode)) {
                    call.sendMessage(StringValue.of("delivered"));
                }
                call.close(
                        "trailers-only".equals(mode) || "late-error".equals(mode)
                                ? Status.PERMISSION_DENIED.withDescription("native-error")
                                : Status.OK,
                        trailers);
            }
        };
    }

    private static List<String> texts(Metadata metadata) {
        Iterable<String> values = metadata.getAll(TEXT);
        return values == null
                ? List.of()
                : StreamSupport.stream(values.spliterator(), false).toList();
    }

    private String echo(ManagedChannel channel, String value) {
        return ClientCalls.blockingUnaryCall(channel, ECHO, deadline(), StringValue.of(value))
                .getValue();
    }

    /** The observations of one call. */
    private record Observation(
            List<String> messages, Metadata headers, Metadata trailers, Status status, int ends) {}

    @ParameterizedTest
    @EnumSource(Pairing.class)
    void metadataAndTerminalStatusesCrossEitherWay(Pairing pairing) throws Exception {
        ManagedChannel channel = start(pairing);
        for (String mode : List.of("success", "trailers-only", "late-error", "empty")) {
            Observation observed = observe(channel, mode);
            assertEquals(1, observed.ends(), mode);
            boolean error = mode.equals("trailers-only") || mode.equals("late-error");
            assertEquals(
                    error ? Status.Code.PERMISSION_DENIED : Status.Code.OK,
                    observed.status().getCode(),
                    mode + ": " + observed.status());
            if (error) {
                assertEquals("native-error", observed.status().getDescription(), mode);
            }
            assertEquals(List.of("first", "second"), texts(observed.trailers()), mode);
            assertEquals(channel.authority(), observed.trailers().get(AUTHORITY), mode);
            assertArrayEquals(BYTES, observed.trailers().get(DETAILS), mode);
            assertEquals(
                    mode.equals("success") || mode.equals("late-error")
                            ? List.of("delivered")
                            : List.of(),
                    observed.messages(),
                    mode);
            if (!mode.equals("trailers-only")) {
                assertEquals(List.of("first", "second"), texts(observed.headers()), mode);
                assertArrayEquals(BYTES, observed.headers().get(BINARY), mode);
            }
        }
    }

    private static Observation observe(ManagedChannel channel, String mode) throws Exception {
        Metadata headers = new Metadata();
        headers.put(TEXT, "first");
        headers.put(TEXT, "second");
        headers.put(BINARY, BYTES);
        var call = channel.newCall(CONTROL, deadline());
        List<String> messages = new CopyOnWriteArrayList<>();
        AtomicReference<Metadata> initial = new AtomicReference<>(new Metadata());
        AtomicReference<Metadata> trailers = new AtomicReference<>();
        AtomicReference<Status> status = new AtomicReference<>();
        AtomicInteger ends = new AtomicInteger();
        CountDownLatch done = new CountDownLatch(1);
        call.start(
                new ClientCall.Listener<>() {
                    @Override
                    public void onHeaders(Metadata value) {
                        initial.set(value);
                    }

                    @Override
                    public void onMessage(StringValue message) {
                        messages.add(message.getValue());
                    }

                    @Override
                    public void onClose(Status value, Metadata metadata) {
                        ends.incrementAndGet();
                        status.set(value);
                        trailers.set(metadata);
                        done.countDown();
                    }
                },
                headers);
        call.request(2);
        call.sendMessage(StringValue.of(mode));
        call.halfClose();
        assertTrue(done.await(30, TimeUnit.SECONDS), mode);
        // A late callback would be counted here.
        call.cancel("observed", null);
        return new Observation(
                List.copyOf(messages), initial.get(), trailers.get(), status.get(), ends.get());
    }

    /** The client side of bidirectional calls held open before their response headers. */
    private static final class Held {
        private final List<ClientCall<StringValue, StringValue>> calls = new ArrayList<>();
        private final AtomicInteger headers = new AtomicInteger();
        private final List<Status.Code> statuses = new CopyOnWriteArrayList<>();
        private final CountDownLatch closed;

        private Held(int count) {
            closed = new CountDownLatch(count);
        }
    }

    /** Starts Hold calls that each send one message, which the service never answers. */
    private Held hold(ManagedChannel channel, int count) throws InterruptedException {
        Held held = new Held(count);
        for (int i = 0; i < count; i++) {
            var call = channel.newCall(HOLD, deadline());
            held.calls.add(call);
            call.start(
                    new ClientCall.Listener<>() {
                        @Override
                        public void onHeaders(Metadata headers) {
                            held.headers.incrementAndGet();
                        }

                        @Override
                        public void onClose(Status status, Metadata trailers) {
                            held.statuses.add(status.getCode());
                            held.closed.countDown();
                        }
                    },
                    new Metadata());
            call.request(1);
            call.sendMessage(StringValue.of("hold"));
        }
        assertTrue(received.tryAcquire(count, 30, TimeUnit.SECONDS));
        assertEquals(0, held.headers.get(), "No response headers were sent");
        return held;
    }

    @ParameterizedTest
    @EnumSource(Pairing.class)
    void aBidirectionalCallCancelledBeforeItsHeadersEndsOnBothSides(Pairing pairing)
            throws Exception {
        peers.serverAdapter.setMaxConcurrentCalls(1);
        peers.clientAdapter.setMaxConcurrentCalls(1);
        ManagedChannel channel = start(pairing);
        Held held = hold(channel, 1);
        held.calls.getFirst().cancel("cancelled before the headers", null);
        assertTrue(held.closed.await(30, TimeUnit.SECONDS));
        assertTrue(cancelled.tryAcquire(30, TimeUnit.SECONDS));
        assertEquals(List.of(Status.Code.CANCELLED), held.statuses);
        assertEquals(1, cancellations.get());
        assertNull(unexpected.get());
        // The only call slot of each Restlet side is free again.
        assertEquals("next", echo(channel, "next"));
    }

    @ParameterizedTest
    @EnumSource(Pairing.class)
    void shuttingTheChannelDownEndsEveryOpenCall(Pairing pairing) throws Exception {
        peers.serverAdapter.setMaxConcurrentCalls(2);
        ManagedChannel channel = start(pairing);
        Held held = hold(channel, 2);
        channel.shutdownNow();
        assertTrue(held.closed.await(30, TimeUnit.SECONDS));
        assertTrue(cancelled.tryAcquire(2, 30, TimeUnit.SECONDS));
        assertTrue(channel.awaitTermination(30, TimeUnit.SECONDS));
        assertEquals(2, held.statuses.size());
        assertTrue(
                held.statuses.stream()
                        .allMatch(
                                code ->
                                        code == Status.Code.CANCELLED
                                                || code == Status.Code.UNAVAILABLE),
                held.statuses.toString());
        assertEquals(2, cancellations.get());
        assertNull(unexpected.get());
        if (pairing.restletClient) {
            assertTrue(peers.client.isStarted(), "The borrowed connector keeps running");
        }
        if (pairing.restletServer) {
            assertTrue(peers.http.isStarted(), "The borrowed listener keeps running");
            // Both server slots are free again.
            peers.connect(GrpcPeers.Pairing.RESTLET_SERVER, peers.http.getActualPort());
            assertEquals("next", echo(peers.nettyChannel, "next"));
        }
    }

    @ParameterizedTest
    @EnumSource(Pairing.class)
    void responsesFlowBeforeTheRequestEnds(Pairing pairing) throws Exception {
        ManagedChannel channel = start(pairing);
        var replies = new LinkedBlockingQueue<String>();
        var done = new java.util.concurrent.CompletableFuture<Void>();
        var requests =
                ClientCalls.asyncBidiStreamingCall(
                        channel.newCall(CHAT, deadline()),
                        new StreamObserver<StringValue>() {
                            @Override
                            public void onNext(StringValue value) {
                                replies.add(value.getValue());
                            }

                            @Override
                            public void onError(Throwable cause) {
                                done.completeExceptionally(cause);
                            }

                            @Override
                            public void onCompleted() {
                                done.complete(null);
                            }
                        });
        requests.onNext(StringValue.of("first"));
        assertEquals("echo:first", replies.poll(30, TimeUnit.SECONDS));
        requests.onNext(StringValue.of("second"));
        assertEquals("echo:second", replies.poll(30, TimeUnit.SECONDS));
        requests.onCompleted();
        done.get(30, TimeUnit.SECONDS);
        assertTrue(replies.isEmpty());
    }

    @ParameterizedTest
    @EnumSource(Pairing.class)
    void bidirectionalResponsesWaitForTheReceiveDemand(Pairing pairing) throws Exception {
        ManagedChannel channel = start(pairing);
        var call = channel.newCall(CHAT, deadline());
        var replies = new LinkedBlockingQueue<String>();
        var closed = new java.util.concurrent.CompletableFuture<Status>();
        call.start(
                new ClientCall.Listener<>() {
                    @Override
                    public void onMessage(StringValue message) {
                        replies.add(message.getValue());
                    }

                    @Override
                    public void onClose(Status status, Metadata trailers) {
                        closed.complete(status);
                    }
                },
                new Metadata());
        call.request(1);
        call.sendMessage(StringValue.of("first"));
        assertEquals("echo:first", replies.poll(30, TimeUnit.SECONDS));
        call.sendMessage(StringValue.of("second"));
        assertTrue(received.tryAcquire(2, 30, TimeUnit.SECONDS));
        assertNull(
                replies.poll(200, TimeUnit.MILLISECONDS),
                "A second response must wait for more receive demand");
        call.request(1);
        assertEquals("echo:second", replies.poll(30, TimeUnit.SECONDS));
        call.halfClose();
        assertEquals(Status.Code.OK, closed.get(30, TimeUnit.SECONDS).getCode());
    }

    @ParameterizedTest
    @EnumSource(Pairing.class)
    void cancellingAnActiveBidirectionalCallEndsItOnce(Pairing pairing) throws Exception {
        peers.serverAdapter.setMaxConcurrentCalls(1);
        peers.clientAdapter.setMaxConcurrentCalls(1);
        ManagedChannel channel = start(pairing);
        var call = channel.newCall(CHAT, deadline());
        CountDownLatch replied = new CountDownLatch(1);
        CountDownLatch closed = new CountDownLatch(1);
        AtomicInteger ends = new AtomicInteger();
        AtomicReference<Status> status = new AtomicReference<>();
        call.start(
                new ClientCall.Listener<>() {
                    @Override
                    public void onMessage(StringValue message) {
                        replied.countDown();
                    }

                    @Override
                    public void onClose(Status value, Metadata trailers) {
                        status.set(value);
                        ends.incrementAndGet();
                        closed.countDown();
                    }
                },
                new Metadata());
        call.request(1);
        call.sendMessage(StringValue.of("cancel-me"));
        assertTrue(replied.await(30, TimeUnit.SECONDS));
        call.cancel("active cancellation", null);
        assertTrue(closed.await(30, TimeUnit.SECONDS));
        assertEquals(Status.Code.CANCELLED, status.get().getCode());
        assertTrue(
                cancelled.tryAcquire(30, TimeUnit.SECONDS),
                "The cancellation reaches the service without a half-close");
        call.cancel("cancelled again", null);
        assertEquals("after-cancel", echo(channel, "after-cancel"));
        assertEquals(1, ends.get());
        assertEquals(1, cancellations.get());
        assertFalse(cancelled.tryAcquire(), "The service sees one cancellation");
        assertNull(unexpected.get());
    }
}
