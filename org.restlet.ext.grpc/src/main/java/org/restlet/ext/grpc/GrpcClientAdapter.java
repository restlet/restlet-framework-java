/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.grpc;

import com.google.common.net.HostAndPort;
import com.google.common.net.InetAddresses;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ManagedChannel;
import io.grpc.MethodDescriptor;
import io.grpc.SecurityLevel;
import io.grpc.internal.ManagedChannelImplBuilder;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.restlet.Client;
import org.restlet.Context;
import org.restlet.data.Protocol;
import org.restlet.engine.netty.NettyClientHelper;
import org.restlet.ext.grpc.internal.RestletTransportFactory;

/**
 * Single-use native gRPC channel on a borrowed Restlet HTTP/2 client.
 *
 * <p>Supports unary, server-streaming, client-streaming and bidirectional calls: each call is one
 * HTTP/2 exchange whose request body is written while its response is read, so messages flow both
 * ways at once. Request messages are queued within {@link #setMaxQueuedBytes}, and the SDK's
 * readiness follows their writing; response messages are read as the application requests them,
 * within the same budget. No SDK network transport is selected. The host starts and stops the
 * borrowed connector.
 *
 * <p>Calls use TLS by default, through a borrowed HTTPS client: HTTP/2 is negotiated with ALPN, and
 * the TLS settings (trust store, "hostnameVerification", "sslContextFactory", ...) are the
 * client's. The client connector resolves the target and checks the server certificate against its
 * host name, which is also sent with SNI, so the SDK's name resolution is not used. The calls'
 * transport reports {@link SecurityLevel#PRIVACY_AND_INTEGRITY}, as call credentials require, or
 * {@link SecurityLevel#NONE} when the client's "hostnameVerification" is off, since the peer is
 * then not authenticated. A trust manager accepting any certificate is not detected: the client's
 * trust settings are the application's responsibility, and must not change while the adapter is
 * started. TLS calls follow the client's proxy settings: they are tunneled with CONNECT through its
 * HTTPS proxy, if any. Plaintext calls to the resolved addresses of the target must be explicitly
 * enabled with {@link #setPlaintext(boolean)}, with a borrowed HTTP client; they must not go
 * through an HTTP forward proxy, to which the connector speaks HTTP/1.1. With {@link
 * #setResolving(boolean)} off, plaintext calls are sent to the target's host name instead, which
 * the client connector resolves or routes, for example over an overlay network. The borrowed client
 * must be the core Netty connector, which sends the metadata as is. Retry, keepalive and
 * physical-connection controls are not implemented.
 */
public final class GrpcClientAdapter implements AutoCloseable {
    /** An ASCII host name label: letters, digits, underscores and hyphens. */
    private static final Pattern LABEL = Pattern.compile("[\\w-]+");

    private final Context context;
    private final List<ClientInterceptor> interceptors = new CopyOnWriteArrayList<>();
    private Client client;
    private String target;
    private boolean plaintext;
    private boolean resolving = true;
    private int maxMessageBytes = 1024 * 1024;
    private int maxQueuedBytes = 256 * 1024;
    private int maxConcurrentCalls = 128;
    private Duration maxCallDuration = Duration.ofSeconds(30);
    private Duration shutdownTimeout = Duration.ofSeconds(5);
    private Executor executor;
    private boolean configured;
    private ManagedChannel channel;
    private RestletTransportFactory transportFactory;

    public GrpcClientAdapter() {
        this(new Context());
    }

    public GrpcClientAdapter(Context context) {
        this.context = Objects.requireNonNull(context, "context");
    }

    public Context getContext() {
        return context;
    }

    public synchronized void setClient(Client value) {
        requireConfigurable();
        client = Objects.requireNonNull(value, "client");
    }

    public synchronized Client getClient() {
        return client;
    }

    /**
     * Sets the target, {@code host:port} or {@code dns:///host:port}, with a bracketed IPv6 host,
     * for example {@code dns:///localhost:8080}. The SDK's DNS name resolver only resolves it for
     * plaintext calls, unless {@link #setResolving(boolean)} is off.
     */
    public synchronized void setTarget(String value) {
        requireConfigurable();
        target = Objects.requireNonNull(value, "target");
    }

    public synchronized String getTarget() {
        return target;
    }

    /**
     * Sets whether calls are sent over plaintext HTTP/2 instead of TLS.
     *
     * @param value True for plaintext, false (the default) for TLS.
     */
    public synchronized void setPlaintext(boolean value) {
        requireConfigurable();
        plaintext = value;
    }

    public synchronized boolean isPlaintext() {
        return plaintext;
    }

    /**
     * Sets whether plaintext calls are sent to the addresses that the SDK's DNS name resolver finds
     * for the target's host name, or to the host name itself.
     *
     * <p>When off, the SDK resolves no name: each call is sent to the target's host and port, in
     * the request's resource reference as in its "host" header, and the borrowed client connector
     * resolves the host name, or routes the call by it, as a {@code NettyClientTransport} route to
     * an overlay network such as OpenZiti does. A host name known only to the connector, not in the
     * DNS, can so be a target, and so can a host name with underscores, which the SDK's resolver
     * refuses.
     *
     * <p>TLS calls are always sent to the target's host name, which the connector resolves or
     * routes, sends with SNI, and, with hostname verification on, checks the server certificate
     * against, so this setting only changes plaintext calls.
     *
     * @param value True (the default) for the SDK to resolve the target of plaintext calls, false
     *     for the client connector to resolve or route it.
     */
    public synchronized void setResolving(boolean value) {
        requireConfigurable();
        resolving = value;
    }

    /**
     * Returns whether plaintext calls are sent to the addresses that the SDK's DNS name resolver
     * finds for the target's host name.
     *
     * @return True (the default) if the SDK resolves the target of plaintext calls.
     * @see #setResolving(boolean)
     */
    public synchronized boolean isResolving() {
        return resolving;
    }

    public synchronized void setMaxMessageBytes(int value) {
        requireConfigurable();
        if (value <= 0 || value > Integer.MAX_VALUE - 6) {
            throw new IllegalArgumentException("A positive finite message limit is required");
        }
        maxMessageBytes = value;
    }

    public synchronized int getMaxMessageBytes() {
        return maxMessageBytes;
    }

    /**
     * Sets the per-call queue budget, for each direction: request bytes waiting for the network,
     * and response bytes read but not yet consumed by the messages the application requested. A
     * single message may exceed it.
     *
     * @param value At least 16384 bytes.
     */
    public synchronized void setMaxQueuedBytes(int value) {
        requireConfigurable();
        if (value < 16384) {
            throw new IllegalArgumentException("Queue budget must be at least 16384 bytes");
        }
        maxQueuedBytes = value;
    }

    public synchronized int getMaxQueuedBytes() {
        return maxQueuedBytes;
    }

    public synchronized void setMaxConcurrentCalls(int value) {
        requireConfigurable();
        if (value <= 0) {
            throw new IllegalArgumentException("A positive call limit is required");
        }
        maxConcurrentCalls = value;
    }

    public synchronized int getMaxConcurrentCalls() {
        return maxConcurrentCalls;
    }

    public synchronized void setMaxCallDuration(Duration value) {
        requireConfigurable();
        maxCallDuration = positive(value);
    }

    public synchronized Duration getMaxCallDuration() {
        return maxCallDuration;
    }

    public synchronized void setShutdownTimeout(Duration value) {
        requireConfigurable();
        shutdownTimeout = positive(value);
    }

    public synchronized Duration getShutdownTimeout() {
        return shutdownTimeout;
    }

    /** Sets a borrowed SDK callback executor. The adapter never shuts it down. */
    public synchronized void setExecutor(Executor value) {
        requireConfigurable();
        executor = Objects.requireNonNull(value, "executor");
    }

    /** Returns the borrowed SDK callback executor, or null when the SDK default is used. */
    public synchronized Executor getExecutor() {
        return executor;
    }

    public List<ClientInterceptor> getInterceptors() {
        return interceptors;
    }

    private static Duration positive(Duration value) {
        Objects.requireNonNull(value, "duration");
        if (value.isNegative() || value.isZero()) {
            throw new IllegalArgumentException("A positive finite duration is required");
        }
        return Duration.ofNanos(value.toNanos());
    }

    private void requireConfigurable() {
        if (configured) {
            throw new IllegalStateException("gRPC adapter is single-use; configuration is fixed");
        }
    }

    public synchronized void start() {
        if (isStarted()) {
            return;
        }
        requireConfigurable();
        Objects.requireNonNull(target, "target");
        NettyClientHelper netty = borrowedHelper();
        HostAndPort hostPort = parse(target);
        boolean resolved = plaintext && resolving;
        if (resolved && URI.create("//" + hostPort).getHost() == null) {
            // Refused by the SDK's DNS name resolver, which plaintext calls use.
            throw new IllegalArgumentException(
                    "Plaintext targets need a server-based host name, without underscore and with"
                            + " a last label starting with a letter, or setResolving(false) for"
                            + " the client connector to resolve or route it");
        }
        configured = true;
        var factory =
                new RestletTransportFactory(
                        client,
                        maxMessageBytes,
                        maxQueuedBytes,
                        maxConcurrentCalls,
                        shutdownTimeout,
                        !plaintext,
                        resolved,
                        // Without hostname verification, the peer is not authenticated.
                        !plaintext && netty.isHostnameVerification()
                                ? SecurityLevel.PRIVACY_AND_INTEGRITY
                                : SecurityLevel.NONE);
        try {
            var builder =
                    newBuilder(hostPort, resolved, factory)
                            .disableRetry()
                            .disableServiceConfigLookUp()
                            .proxyDetector(address -> null)
                            .maxInboundMessageSize(maxMessageBytes)
                            // Registered first so that it clamps the final call options.
                            .intercept(
                                    new ClientInterceptor() {
                                        @Override
                                        public <Q, S> ClientCall<Q, S> interceptCall(
                                                MethodDescriptor<Q, S> method,
                                                CallOptions options,
                                                Channel next) {
                                            var cap =
                                                    io.grpc.Deadline.after(
                                                            maxCallDuration.toNanos(),
                                                            TimeUnit.NANOSECONDS);
                                            var deadline = options.getDeadline();
                                            return next.newCall(
                                                    method,
                                                    options.withDeadline(
                                                            deadline == null
                                                                    ? cap
                                                                    : deadline.minimum(cap)));
                                        }
                                    })
                            // Registered last so they run first, before the duration cap.
                            .intercept(List.copyOf(interceptors));
            if (executor != null) {
                builder.executor(executor);
            }
            channel = builder.build();
            transportFactory = factory;
        } catch (RuntimeException e) {
            try {
                factory.close();
                factory.awaitTermination();
            } catch (RuntimeException cleanup) {
                e.addSuppressed(cleanup);
            }
            throw e;
        }
    }

    /**
     * Returns the helper of the borrowed client, which must be a started client of the core Netty
     * connector, as it sends the metadata as raw headers.
     */
    private NettyClientHelper borrowedHelper() {
        NettyClientHelper netty =
                (client != null && client.getHelper() instanceof NettyClientHelper helper)
                        ? helper
                        : null;
        if (netty == null
                || !client.isStarted()
                || !client.getProtocols().contains(plaintext ? Protocol.HTTP : Protocol.HTTPS)
                || !"HTTP2".equals(netty.getHttpClientTransportMode())
                || netty.isFollowRedirects()) {
            throw new IllegalStateException(
                    "Borrow a started "
                            + (plaintext ? "HTTP" : "HTTPS")
                            + " client of the core Netty connector in HTTP2 mode with"
                            + " followRedirects=false");
        }
        return netty;
    }

    /**
     * Returns the channel builder: on the SDK's DNS name resolver when it resolves the target, or
     * else on the unresolved target address, with no name resolution.
     */
    private ManagedChannelImplBuilder newBuilder(
            HostAndPort hostPort, boolean resolved, RestletTransportFactory factory) {
        // The target has a port, so the default one is never used.
        int defaultPort = plaintext ? 80 : 443;
        if (resolved) {
            return new ManagedChannelImplBuilder(
                    "dns:///" + hostPort, () -> factory, () -> defaultPort);
        }
        // Resolved or routed by the connector, which checks the certificate against the target's
        // host over TLS.
        return new ManagedChannelImplBuilder(
                InetSocketAddress.createUnresolved(hostPort.getHost(), hostPort.getPort()),
                hostPort.toString(),
                () -> factory,
                () -> defaultPort);
    }

    /**
     * Returns whether a host is made of ASCII host name labels (RFC 1123, with underscores),
     * without root dot, which also covers an IPv4 address.
     */
    private static boolean isHostName(String host) {
        for (String label : host.split("\\.", -1)) {
            if (!LABEL.matcher(label).matches()
                    || label.charAt(0) == '-'
                    || label.charAt(label.length() - 1) == '-') {
                return false;
            }
        }
        return true;
    }

    /**
     * Parses a {@code host:port} or {@code dns:///host:port} target, with a bracketed IPv6 host.
     *
     * @return The host and port of the target, which are also its authority.
     */
    private static HostAndPort parse(String target) {
        String authority = target.startsWith("dns:///") ? target.substring(7) : target;
        HostAndPort result;
        try {
            result = HostAndPort.fromString(authority);
        } catch (IllegalArgumentException _) {
            result = null;
        }
        if (result == null
                || !result.hasPort()
                || result.getPort() == 0
                || !(authority.startsWith("[")
                        // An IPv6 address, without zone.
                        ? result.getHost().indexOf(':') >= 0
                                && result.getHost().indexOf('%') < 0
                                && InetAddresses.isInetAddress(result.getHost())
                        : isHostName(result.getHost()))) {
            throw new IllegalArgumentException(
                    "Expected a host:port or dns:///host:port target, with a bracketed IPv6 host");
        }
        return result;
    }

    public synchronized boolean isStarted() {
        return channel != null && !channel.isShutdown();
    }

    public synchronized ManagedChannel getChannel() {
        if (!isStarted()) {
            throw new IllegalStateException("gRPC adapter is not started");
        }
        return channel;
    }

    public void stop() {
        ManagedChannel current;
        Duration timeout;
        synchronized (this) {
            current = channel;
            timeout = shutdownTimeout;
        }
        if (current == null) {
            return;
        }
        current.shutdown();
        RuntimeException failure = null;
        try {
            if (!current.awaitTermination(timeout.toNanos(), TimeUnit.NANOSECONDS)) {
                current.shutdownNow();
                if (!current.awaitTermination(timeout.toNanos(), TimeUnit.NANOSECONDS)) {
                    throw new IllegalStateException("gRPC channel shutdown timed out");
                }
            }
        } catch (InterruptedException e) {
            current.shutdownNow();
            Thread.currentThread().interrupt();
            failure = new IllegalStateException("Interrupted awaiting gRPC channel shutdown", e);
        } catch (RuntimeException e) {
            failure = e;
        }
        try {
            transportFactory.close();
            transportFactory.awaitTermination();
        } catch (RuntimeException e) {
            if (failure == null) {
                failure = e;
            } else {
                failure.addSuppressed(e);
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    @Override
    public void close() {
        stop();
    }
}
