/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.grpc.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.grpc.Attributes;
import io.grpc.CallOptions;
import io.grpc.ClientStreamTracer;
import io.grpc.Deadline;
import io.grpc.InsecureChannelCredentials;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Status;
import io.grpc.internal.ClientStreamListener;
import io.grpc.internal.ClientTransport;
import io.grpc.internal.ClientTransportFactory;
import io.grpc.internal.DisconnectError;
import io.grpc.internal.ManagedClientTransport;
import io.grpc.internal.StreamListener.MessageProducer;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.restlet.Client;
import org.restlet.data.Protocol;

class RestletClientStreamTestCase {
    @Test
    void cancelledTimersDoNotStayQueued() {
        var factory =
                new RestletTransportFactory(
                        null,
                        1024,
                        16384,
                        1,
                        java.time.Duration.ofSeconds(1),
                        false,
                        true,
                        io.grpc.SecurityLevel.NONE);
        try {
            var timer = (ScheduledThreadPoolExecutor) factory.getScheduledExecutorService();
            for (int i = 0; i < 100; i++) {
                timer.schedule(() -> {}, 1, TimeUnit.HOURS).cancel(false);
            }
            assertEquals(0, timer.getQueue().size());
        } finally {
            factory.close();
        }
    }

    @Test
    void unsupportedTransportControlsFailExplicitly() {
        var factory =
                new RestletTransportFactory(
                        null,
                        1024,
                        16384,
                        1,
                        java.time.Duration.ofSeconds(1),
                        false,
                        true,
                        io.grpc.SecurityLevel.NONE);
        AtomicReference<Status> shutdown = new AtomicReference<>();
        try {
            var options = new ClientTransportFactory.ClientTransportOptions();
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            factory.newClientTransport(
                                    new SocketAddress() {
                                        private static final long serialVersionUID = 1L;
                                    },
                                    options,
                                    null));
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            factory.newClientTransport(
                                    InetSocketAddress.createUnresolved("localhost", 1),
                                    options,
                                    null));
            assertThrows(
                    UnsupportedOperationException.class,
                    () -> factory.swapChannelCredentials(InsecureChannelCredentials.create()));
            var transport =
                    factory.newClientTransport(
                            new InetSocketAddress(InetAddress.getLoopbackAddress(), 1),
                            options.setAuthority("localhost:1"),
                            null);
            transport
                    .start(
                            new ManagedClientTransport.Listener() {
                                @Override
                                public void transportShutdown(Status status, DisconnectError e) {
                                    shutdown.set(status);
                                }

                                @Override
                                public void transportTerminated() {}

                                @Override
                                public void transportReady() {}

                                @Override
                                public void transportInUse(boolean inUse) {}
                            })
                    .run();
            AtomicReference<Status> ping = new AtomicReference<>();
            transport.ping(
                    new ClientTransport.PingCallback() {
                        @Override
                        public void onSuccess(long roundTripTimeNanos) {
                            throw new AssertionError("PING must not pretend to be supported");
                        }

                        @Override
                        public void onFailure(Status cause) {
                            ping.set(cause);
                        }
                    },
                    Runnable::run);
            assertEquals(Status.Code.UNIMPLEMENTED, ping.get().getCode());
        } finally {
            factory.close();
        }
        assertEquals(Status.Code.UNAVAILABLE, shutdown.get().getCode());
        assertThrows(
                IllegalStateException.class,
                () ->
                        factory.newClientTransport(
                                new InetSocketAddress(InetAddress.getLoopbackAddress(), 1),
                                new ClientTransportFactory.ClientTransportOptions(),
                                null));
    }

    @Test
    void plaintextTransportsHaveNoSecurity() {
        var timeout = java.time.Duration.ofSeconds(1);
        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class,
                () ->
                        new RestletTransportFactory(
                                null,
                                1024,
                                16384,
                                1,
                                timeout,
                                false,
                                true,
                                io.grpc.SecurityLevel.PRIVACY_AND_INTEGRITY));
    }

    @Test
    void tlsTransportsKeepTheUnresolvedTarget() {
        var timeout = java.time.Duration.ofSeconds(1);
        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class,
                () ->
                        new RestletTransportFactory(
                                null,
                                1024,
                                16384,
                                1,
                                timeout,
                                true,
                                true,
                                io.grpc.SecurityLevel.PRIVACY_AND_INTEGRITY));
    }

    @Test
    void unresolvedTransportsRefuseResolvedAddresses() {
        var factory =
                new RestletTransportFactory(
                        null,
                        1024,
                        16384,
                        1,
                        java.time.Duration.ofSeconds(1),
                        false,
                        false,
                        io.grpc.SecurityLevel.NONE);
        try {
            var options = new ClientTransportFactory.ClientTransportOptions();
            options.setAuthority("localhost:1");
            var resolved = new InetSocketAddress(InetAddress.getLoopbackAddress(), 1);
            assertThrows(
                    IllegalArgumentException.class,
                    () -> factory.newClientTransport(resolved, options, null));
        } finally {
            factory.close();
            factory.awaitTermination();
        }
    }

    private static MethodDescriptor<byte[], byte[]> method() {
        var marshaller =
                new MethodDescriptor.Marshaller<byte[]>() {
                    @Override
                    public InputStream stream(byte[] value) {
                        return new ByteArrayInputStream(value);
                    }

                    @Override
                    public byte[] parse(InputStream input) {
                        throw new UnsupportedOperationException("No response is expected");
                    }
                };
        return MethodDescriptor.<byte[], byte[]>newBuilder()
                .setType(MethodDescriptor.MethodType.UNARY)
                .setFullMethodName("review.Unary/Echo")
                .setRequestMarshaller(marshaller)
                .setResponseMarshaller(marshaller)
                .build();
    }

    private static RestletClientStream stream(ExecutorService io, AtomicInteger released) {
        return new RestletClientStream(
                new Client(Protocol.HTTP),
                "http://127.0.0.1:8080",
                "localhost:8080",
                Attributes.EMPTY,
                method(),
                new Metadata(),
                CallOptions.DEFAULT,
                new ClientStreamTracer[0],
                128,
                16384,
                io,
                ignored -> released.incrementAndGet());
    }

    /** Starts the stream with a listener recording its terminal status. */
    private static void start(
            RestletClientStream stream, AtomicReference<Status> status, Runnable onClose) {
        new GuardedClientStream(stream, 128)
                .start(
                        new ClientStreamListener() {
                            @Override
                            public void headersRead(Metadata headers) {}

                            @Override
                            public void closed(
                                    Status value, RpcProgress progress, Metadata trailers) {
                                status.set(value);
                                onClose.run();
                            }

                            @Override
                            public void messagesAvailable(MessageProducer producer) {}

                            @Override
                            public void onReady() {}
                        });
    }

    @Test
    void shutdownBeforeListenerInstallationIsReplayedOnceAndReleasesAdmission() {
        AtomicInteger released = new AtomicInteger();
        AtomicInteger terminals = new AtomicInteger();
        AtomicReference<Status> status = new AtomicReference<>();
        try (var io = Executors.newVirtualThreadPerTaskExecutor()) {
            var stream = stream(io, released);
            Status shutdown = Status.UNAVAILABLE.withDescription("shutdown before start");
            stream.cancel(shutdown);
            stream.cancel(Status.CANCELLED);
            assertEquals(0, terminals.get());
            assertEquals(0, released.get());
            start(stream, status, terminals::incrementAndGet);
            stream.cancel(Status.CANCELLED);
            assertSame(shutdown, status.get());
            assertEquals(1, terminals.get());
            assertEquals(1, released.get());
        }
    }

    @Test
    void transportFailureAfterTheDeadlineIsReportedAsCancelled() {
        AtomicReference<Status> status = new AtomicReference<>();
        try (var io = Executors.newVirtualThreadPerTaskExecutor()) {
            var stream = stream(io, new AtomicInteger());
            stream.setDeadline(Deadline.after(-1, TimeUnit.SECONDS));
            start(stream, status, () -> {});
            var cause = new java.io.IOException("Connection closed by peer");
            stream.cancel(Status.UNAVAILABLE.withCause(cause));
            assertEquals(Status.Code.CANCELLED, status.get().getCode());
            assertSame(cause, status.get().getCause());
        }
    }

    @Test
    void transportFailureBeforeTheDeadlineStaysUnavailable() {
        AtomicReference<Status> status = new AtomicReference<>();
        try (var io = Executors.newVirtualThreadPerTaskExecutor()) {
            var stream = stream(io, new AtomicInteger());
            stream.setDeadline(Deadline.after(1, TimeUnit.MINUTES));
            start(stream, status, () -> {});
            stream.cancel(Status.UNAVAILABLE);
            assertEquals(Status.Code.UNAVAILABLE, status.get().getCode());
        }
    }
}
