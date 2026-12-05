/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.grpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.protobuf.StringValue;
import io.grpc.CallOptions;
import io.grpc.ClientCall;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.protobuf.ProtoUtils;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.ServerCalls;
import io.grpc.stub.StreamObserver;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.restlet.ext.grpc.GrpcPeers.Pairing;

/**
 * Open client-streaming and bidirectional calls, idle after their first request message, ended by
 * stopping the server adapter, by stopping the client adapter, or by a lost connection: both peers
 * see the end with the right status, call slots are released, and no buffer or adapter thread
 * outlives the test.
 */
class GrpcStreamingShutdownTestCase {
    private static final MethodDescriptor<StringValue, StringValue> ECHO =
            MethodDescriptor.<StringValue, StringValue>newBuilder()
                    .setType(MethodDescriptor.MethodType.UNARY)
                    .setFullMethodName("review.Open/Echo")
                    .setRequestMarshaller(ProtoUtils.marshaller(StringValue.getDefaultInstance()))
                    .setResponseMarshaller(ProtoUtils.marshaller(StringValue.getDefaultInstance()))
                    .build();
    private static final MethodDescriptor<StringValue, StringValue> UPLOAD =
            ECHO.toBuilder()
                    .setType(MethodDescriptor.MethodType.CLIENT_STREAMING)
                    .setFullMethodName("review.Open/Upload")
                    .build();
    private static final MethodDescriptor<StringValue, StringValue> CHAT =
            ECHO.toBuilder()
                    .setType(MethodDescriptor.MethodType.BIDI_STREAMING)
                    .setFullMethodName("review.Open/Chat")
                    .build();

    /** The streaming method types under test. */
    enum Kind {
        /** No response before the half-close, so no response headers either. */
        CLIENT_STREAMING(UPLOAD),
        /** Each request message is echoed, so the response headers are sent. */
        BIDIRECTIONAL(CHAT);

        final MethodDescriptor<StringValue, StringValue> method;

        Kind(MethodDescriptor<StringValue, StringValue> method) {
            this.method = method;
        }
    }

    private final GrpcPeers peers = new GrpcPeers();
    private final Semaphore received = new Semaphore(0);
    private final Semaphore cancelled = new Semaphore(0);
    private final AtomicInteger cancellations = new AtomicInteger();
    private final AtomicReference<Throwable> unexpected = new AtomicReference<>();
    private LeakWatch leaks;
    private TcpRelay relay;

    @BeforeEach
    void watch() {
        leaks = new LeakWatch("restlet-grpc");
    }

    @AfterEach
    void cleanup() throws Exception {
        try {
            if (relay != null) {
                relay.close();
            }
            peers.close();
        } finally {
            leaks.close();
        }
    }

    static Stream<Arguments> restletServers() {
        return combine(Pairing.RESTLET_SERVER, Pairing.RESTLET_BOTH);
    }

    static Stream<Arguments> restletClients() {
        return combine(Pairing.RESTLET_CLIENT, Pairing.RESTLET_BOTH);
    }

    static Stream<Arguments> pairings() {
        return combine(Pairing.values());
    }

    private static Stream<Arguments> combine(Pairing... pairings) {
        return Stream.of(pairings)
                .flatMap(pairing -> Stream.of(Kind.values()).map(k -> Arguments.of(pairing, k)));
    }

    /** Echo, and Upload and Chat, which count their messages and cancellation. */
    private ServerServiceDefinition service() {
        return ServerServiceDefinition.builder("review.Open")
                .addMethod(
                        ECHO,
                        ServerCalls.asyncUnaryCall(
                                (StringValue request, StreamObserver<StringValue> out) -> {
                                    out.onNext(request);
                                    out.onCompleted();
                                }))
                .addMethod(UPLOAD, ServerCalls.asyncClientStreamingCall(out -> observe(out, false)))
                .addMethod(CHAT, ServerCalls.asyncBidiStreamingCall(out -> observe(out, true)))
                .build();
    }

    private StreamObserver<StringValue> observe(StreamObserver<StringValue> out, boolean echo) {
        ((ServerCallStreamObserver<StringValue>) out)
                .setOnCancelHandler(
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
                out.onNext(StringValue.of("done"));
                out.onCompleted();
            }
        };
    }

    /** The client side of an open call. */
    private record Open(
            ClientCall<StringValue, StringValue> call,
            CompletableFuture<Status> closed,
            AtomicInteger ends) {}

    /** Opens a call, sends one message, and waits until the service has it, and its echo. */
    private Open open(ManagedChannel channel, Kind kind) throws InterruptedException {
        var call =
                channel.newCall(
                        kind.method, CallOptions.DEFAULT.withDeadlineAfter(30, TimeUnit.SECONDS));
        var closed = new CompletableFuture<Status>();
        var replies = new LinkedBlockingQueue<String>();
        var ends = new AtomicInteger();
        call.start(
                new ClientCall.Listener<>() {
                    @Override
                    public void onMessage(StringValue message) {
                        replies.add(message.getValue());
                    }

                    @Override
                    public void onClose(Status status, Metadata trailers) {
                        ends.incrementAndGet();
                        closed.complete(status);
                    }
                },
                new Metadata());
        call.request(1);
        call.sendMessage(StringValue.of("open"));
        assertTrue(received.tryAcquire(30, TimeUnit.SECONDS), "The service got the message");
        if (kind == Kind.BIDIRECTIONAL) {
            assertEquals("echo:open", replies.poll(30, TimeUnit.SECONDS));
        }
        assertFalse(closed.isDone(), "The call is open");
        return new Open(call, closed, ends);
    }

    /** Asserts that the client saw the call end once, with the code, and the service its end. */
    private void assertEnded(Open open, Status.Code code) throws Exception {
        Status status = open.closed().get(30, TimeUnit.SECONDS);
        assertEquals(code, status.getCode(), status.toString());
        assertTrue(cancelled.tryAcquire(30, TimeUnit.SECONDS), "The service saw the end");
        // Late or repeated ends would be counted by now.
        open.call().cancel("ended", null);
        assertEquals(1, open.ends().get());
        assertEquals(1, cancellations.get());
        assertNull(unexpected.get());
    }

    private static String echo(ManagedChannel channel, String value) {
        return ClientCalls.blockingUnaryCall(
                        channel,
                        ECHO,
                        CallOptions.DEFAULT
                                .withDeadlineAfter(30, TimeUnit.SECONDS)
                                .withWaitForReady(),
                        StringValue.of(value))
                .getValue();
    }

    @ParameterizedTest
    @MethodSource("restletServers")
    void stoppingTheServerAdapterEndsOpenStreams(Pairing pairing, Kind kind) throws Exception {
        peers.clientAdapter.setMaxConcurrentCalls(1);
        peers.start(pairing, service());
        Open open = open(peers.channel, kind);
        peers.serverAdapter.stop();
        assertEnded(open, Status.Code.UNAVAILABLE);
        assertFalse(peers.serverAdapter.isStarted());
        assertTrue(peers.http.isStarted(), "The borrowed listener keeps running");
        // The stopped adapter refuses the next call, which a held client slot would refuse first.
        var refused =
                assertThrows(
                        StatusRuntimeException.class,
                        () ->
                                ClientCalls.blockingUnaryCall(
                                        peers.channel,
                                        ECHO,
                                        CallOptions.DEFAULT.withDeadlineAfter(30, TimeUnit.SECONDS),
                                        StringValue.of("refused")));
        assertEquals(Status.Code.UNAVAILABLE, refused.getStatus().getCode());
        peers.close();
        leaks.assertNone();
    }

    @ParameterizedTest
    @MethodSource("restletClients")
    void stoppingTheClientAdapterEndsOpenStreams(Pairing pairing, Kind kind) throws Exception {
        peers.clientAdapter.setShutdownTimeout(Duration.ofMillis(200));
        peers.serverAdapter.setMaxConcurrentCalls(1);
        int port = peers.start(pairing, service());
        Open open = open(peers.channel, kind);
        peers.clientAdapter.stop();
        assertEnded(open, Status.Code.UNAVAILABLE);
        assertTrue(peers.channel.isTerminated());
        assertTrue(peers.client.isStarted(), "The borrowed connector keeps running");
        if (pairing.restletServer) {
            // The only server slot is free again.
            peers.connect(Pairing.RESTLET_SERVER, port);
            assertEquals("next", echo(peers.channel, "next"));
        }
        peers.close();
        leaks.assertNone();
    }

    @ParameterizedTest
    @MethodSource("pairings")
    void aLostConnectionEndsOpenStreams(Pairing pairing, Kind kind) throws Exception {
        peers.serverAdapter.setMaxConcurrentCalls(1);
        peers.clientAdapter.setMaxConcurrentCalls(1);
        relay = new TcpRelay(peers.startServer(pairing, service()));
        peers.connect(pairing, relay.getPort());
        Open open = open(peers.channel, kind);
        relay.sever();
        assertEnded(open, Status.Code.UNAVAILABLE);
        // The only slot of each Restlet side is free again, over a new connection.
        assertEquals("next", echo(peers.channel, "next"));
        peers.close();
        leaks.assertNone();
    }
}
