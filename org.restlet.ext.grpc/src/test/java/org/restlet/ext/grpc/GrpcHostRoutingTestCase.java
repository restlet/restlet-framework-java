/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.grpc;

import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.protobuf.StringValue;
import io.grpc.CallOptions;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContextBuilder;
import io.grpc.protobuf.ProtoUtils;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.ServerCalls;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.resolver.AbstractAddressResolver;
import io.netty.resolver.AddressResolver;
import io.netty.resolver.AddressResolverGroup;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.Promise;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.ExtendedSSLSession;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SNIServerName;
import javax.net.ssl.SSLSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.restlet.Client;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.Header;
import org.restlet.data.Protocol;
import org.restlet.engine.header.HeaderConstants;
import org.restlet.engine.netty.NettyClientTransport;
import org.restlet.util.Series;

/**
 * Tests gRPC calls whose target is a host name known only to the client connector, which routes
 * them with a {@link NettyClientTransport}, as an overlay network such as OpenZiti does.
 */
class GrpcHostRoutingTestCase {
    /** The routed host name: not in the DNS, as the ".invalid" top-level domain never is. */
    private static final String ROUTED_HOST = "grpc.tunnel.invalid";

    /** A routed host name with an underscore, which the SDK's DNS name resolver refuses. */
    private static final String UNDERSCORE_HOST = "my_service";

    private static final String PASSWORD = "testtest";

    private static final MethodDescriptor<StringValue, StringValue> ECHO =
            MethodDescriptor.<StringValue, StringValue>newBuilder()
                    .setType(MethodDescriptor.MethodType.UNARY)
                    .setFullMethodName("review.Routing/Echo")
                    .setRequestMarshaller(ProtoUtils.marshaller(StringValue.getDefaultInstance()))
                    .setResponseMarshaller(ProtoUtils.marshaller(StringValue.getDefaultInstance()))
                    .build();

    @TempDir Path tempDir;

    private final GrpcClientAdapter adapter = new GrpcClientAdapter();

    /** The host names and ports the connector was asked to route. */
    private final List<String> routed = new CopyOnWriteArrayList<>();

    /** The resource references of the requests the client connector handled. */
    private final List<String> references = new CopyOnWriteArrayList<>();

    /** The raw "host" headers of the requests the client connector handled. */
    private final List<String> hosts = new CopyOnWriteArrayList<>();

    /** The authority of the last call the peer received. */
    private final AtomicReference<String> authority = new AtomicReference<>();

    /** The TLS session of the last call the peer received. */
    private final AtomicReference<SSLSession> session = new AtomicReference<>();

    private Client client;
    private io.grpc.Server peer;

    @AfterEach
    void cleanup() throws Exception {
        try {
            adapter.stop();
        } finally {
            try {
                if (client != null) {
                    client.stop();
                }
            } finally {
                if (peer != null) {
                    peer.shutdownNow();
                    assertTrue(peer.awaitTermination(30, TimeUnit.SECONDS));
                }
            }
        }
    }

    private static ServerServiceDefinition echo() {
        return ServerServiceDefinition.builder("review.Routing")
                .addMethod(
                        ECHO,
                        ServerCalls.asyncUnaryCall(
                                (StringValue request,
                                        io.grpc.stub.StreamObserver<StringValue> out) -> {
                                    out.onNext(request);
                                    out.onCompleted();
                                }))
                .build();
    }

    /** Records the authority and the TLS session of the calls. */
    private ServerInterceptor recorder() {
        return new ServerInterceptor() {
            @Override
            public <Q, S> ServerCall.Listener<Q> interceptCall(
                    ServerCall<Q, S> call, Metadata headers, ServerCallHandler<Q, S> next) {
                authority.set(call.getAuthority());
                session.set(call.getAttributes().get(Grpc.TRANSPORT_ATTR_SSL_SESSION));
                return next.startCall(call, headers);
            }
        };
    }

    /** Starts a native SDK server, over TLS or plaintext. */
    private void startPeer(boolean tls) throws Exception {
        var builder = NettyServerBuilder.forPort(0).addService(echo()).intercept(recorder());
        if (tls) {
            KeyStore keys = KeyStore.getInstance("PKCS12");
            try (InputStream in = getClass().getResourceAsStream("dummy.p12")) {
                keys.load(in, PASSWORD.toCharArray());
            }
            KeyManagerFactory kmf =
                    KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(keys, PASSWORD.toCharArray());
            builder.sslContext(GrpcSslContexts.configure(SslContextBuilder.forServer(kmf)).build());
        }
        peer = builder.build().start();
    }

    /**
     * Routes {@link #ROUTED_HOST} and {@link #UNDERSCORE_HOST} to the peer over TCP, with a
     * resolver that never asks the DNS, and leaves the other hosts to TCP.
     */
    private NettyClientTransport transport() {
        int peerPort = peer.getPort();
        AddressResolverGroup<InetSocketAddress> resolver =
                new AddressResolverGroup<>() {
                    @Override
                    protected AddressResolver<InetSocketAddress> newResolver(
                            EventExecutor executor) {
                        return new AbstractAddressResolver<>(executor) {
                            @Override
                            protected boolean doIsResolved(InetSocketAddress address) {
                                return !address.isUnresolved();
                            }

                            @Override
                            protected void doResolve(
                                    InetSocketAddress address, Promise<InetSocketAddress> promise) {
                                promise.setSuccess(new InetSocketAddress("127.0.0.1", peerPort));
                            }

                            @Override
                            protected void doResolveAll(
                                    InetSocketAddress address,
                                    Promise<List<InetSocketAddress>> promise) {
                                promise.setSuccess(
                                        List.of(new InetSocketAddress("127.0.0.1", peerPort)));
                            }
                        };
                    }
                };
        var route = new NettyClientTransport.Route(NioSocketChannel::new, resolver);
        return (host, port) -> {
            routed.add(host + ":" + port);
            return ROUTED_HOST.equals(host) || UNDERSCORE_HOST.equals(host) ? route : null;
        };
    }

    /**
     * Starts a client of the core Netty connector routing {@link #transport()}, which records the
     * resource reference and the "host" header of each request it handles.
     *
     * @param verified Over TLS, whether the certificate is checked against the host name.
     */
    private void startClient(boolean tls, boolean verified) throws Exception {
        Context context = new Context();
        context.getParameters().set("httpClientTransportMode", "HTTP2");
        context.getParameters().set("followRedirects", "false");
        if (tls) {
            Path keystore = tempDir.resolve("dummy.p12");
            try (InputStream in = getClass().getResourceAsStream("dummy.p12")) {
                Files.copy(in, keystore, REPLACE_EXISTING);
            }
            context.getParameters().set("truststorePath", keystore.toString());
            context.getParameters().set("truststorePassword", PASSWORD);
            context.getParameters().set("trustStoreType", "PKCS12");
            context.getParameters().set("hostnameVerification", Boolean.toString(verified));
        }
        context.getAttributes().put(NettyClientTransport.ATTRIBUTE, transport());
        client =
                new Client(context, tls ? Protocol.HTTPS : Protocol.HTTP) {
                    @Override
                    public void handle(Request request, Response response) {
                        references.add(request.getResourceRef().toString());
                        @SuppressWarnings("unchecked")
                        Series<Header> raw =
                                (Series<Header>)
                                        request.getAttributes()
                                                .get(HeaderConstants.ATTRIBUTE_RAW_REQUEST_HEADERS);
                        hosts.add(raw == null ? null : raw.getFirstValue("host"));
                        super.handle(request, response);
                    }
                };
        client.start();
    }

    private void startAdapter(String host, boolean plaintext, boolean resolving) {
        adapter.setClient(client);
        adapter.setTarget(host + ":" + peer.getPort());
        adapter.setPlaintext(plaintext);
        adapter.setResolving(resolving);
        adapter.start();
    }

    private String call(String value) {
        return call(CallOptions.DEFAULT, value);
    }

    private String call(CallOptions options, String value) {
        return ClientCalls.blockingUnaryCall(
                        adapter.getChannel(), ECHO, options, StringValue.of(value))
                .getValue();
    }

    @Test
    void plaintextCallKeepsTheHostNameForTheConnector() throws Exception {
        startPeer(false);
        startClient(false, false);
        startAdapter(ROUTED_HOST, true, false);
        String origin = ROUTED_HOST + ":" + peer.getPort();

        assertEquals("routed", call("routed"));
        assertFalse(adapter.isResolving());
        assertEquals(origin, adapter.getChannel().authority());
        assertEquals(List.of("http://" + origin + "/review.Routing/Echo"), references);
        assertEquals(List.of(origin), hosts);
        assertEquals(List.of(origin), routed);
        assertEquals(origin, authority.get());
    }

    @Test
    void plaintextCallsLetTheConnectorResolveAnUnroutedHostName() throws Exception {
        startPeer(false);
        startClient(false, false);
        startAdapter("localhost", true, false);
        String origin = "localhost:" + peer.getPort();

        assertEquals("unrouted", call("unrouted"));
        // Not routed by the transport, so the connector resolves the host name itself, over TCP.
        assertEquals(List.of("http://" + origin + "/review.Routing/Echo"), references);
        assertEquals(List.of(origin), hosts);
        assertEquals(List.of(origin), routed);
        assertEquals(origin, authority.get());
    }

    @Test
    void plaintextCallsResolveTheTargetByDefault() throws Exception {
        startPeer(false);
        startClient(false, false);
        startAdapter("localhost", true, true);
        String origin = "localhost:" + peer.getPort();

        assertTrue(adapter.isResolving());
        assertEquals("resolved", call("resolved"));
        // The connector gets the resolved address, and the authority in the host header only.
        assertEquals(1, references.size());
        assertTrue(
                references.get(0).matches("http://(127\\.0\\.0\\.1|\\[::1\\]):\\d+/.*"),
                references.get(0));
        assertEquals(List.of(origin), hosts);
        assertEquals(origin, authority.get());
        // The connector is asked to route the resolved address, never the host name.
        assertEquals(1, routed.size());
        assertFalse(routed.get(0).startsWith("localhost:"), routed.get(0));
    }

    @Test
    void plaintextCallsToAnUnknownNameFailWhenResolving() throws Exception {
        try {
            InetAddress.getAllByName(ROUTED_HOST);
            // A resolver that answers unknown names with an address would reach the peer.
            Assumptions.abort("The system resolver answers " + ROUTED_HOST);
        } catch (UnknownHostException _) {
            // Expected: the name is not in the DNS.
        }
        startPeer(false);
        startClient(false, false);
        startAdapter(ROUTED_HOST, true, true);

        // The SDK's DNS name resolver fails before the call reaches the connector. The status
        // depends on the system resolver, which may also time out.
        CallOptions shortly = CallOptions.DEFAULT.withDeadlineAfter(5, TimeUnit.SECONDS);
        assertThrows(StatusRuntimeException.class, () -> call(shortly, "unknown"));
        assertEquals(List.of(), references);
        assertEquals(List.of(), routed);
    }

    @Test
    void plaintextCallsAcceptHostNamesWithUnderscoresWithoutResolving() throws Exception {
        startPeer(false);
        startClient(false, false);
        // Refused by the SDK's DNS name resolver, but not by the connector.
        startAdapter(UNDERSCORE_HOST, true, false);
        String origin = UNDERSCORE_HOST + ":" + peer.getPort();

        assertEquals("underscore", call("underscore"));
        assertEquals(origin, adapter.getChannel().authority());
        assertEquals(List.of("http://" + origin + "/review.Routing/Echo"), references);
        assertEquals(List.of(origin), hosts);
        assertEquals(List.of(origin), routed);
        assertEquals(origin, authority.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void tlsCallKeepsTheHostNameForTheConnectorAndSni(boolean resolving) throws Exception {
        startPeer(true);
        // The test certificate is issued to localhost, not to the routed host name.
        startClient(true, false);
        startAdapter(ROUTED_HOST, false, resolving);
        String origin = ROUTED_HOST + ":" + peer.getPort();

        assertEquals("tls", call("tls"));
        assertEquals(List.of("https://" + origin + "/review.Routing/Echo"), references);
        assertEquals(List.of(origin), hosts);
        assertEquals(List.of(origin), routed);
        assertEquals(origin, authority.get());
        List<SNIServerName> names = ((ExtendedSSLSession) session.get()).getRequestedServerNames();
        assertEquals(List.of(new SNIHostName(ROUTED_HOST)), names);
    }

    @Test
    void tlsCallChecksTheCertificateAgainstTheHostName() throws Exception {
        startPeer(true);
        startClient(true, true);
        startAdapter(ROUTED_HOST, false, false);

        StatusRuntimeException error =
                assertThrows(StatusRuntimeException.class, () -> call("mismatch"));
        // Routed to a peer whose certificate is issued to localhost, not to the host name.
        assertEquals(Status.Code.UNAVAILABLE, error.getStatus().getCode());
        assertEquals(List.of(ROUTED_HOST + ":" + peer.getPort()), routed);
        // The same client reaches the same peer by the name of its certificate, so the failure is
        // the host name check, not the trust store or the connection.
        try (GrpcClientAdapter direct = new GrpcClientAdapter()) {
            direct.setClient(client);
            direct.setTarget("localhost:" + peer.getPort());
            direct.start();
            assertEquals(
                    "localhost",
                    ClientCalls.blockingUnaryCall(
                                    direct.getChannel(),
                                    ECHO,
                                    CallOptions.DEFAULT,
                                    StringValue.of("localhost"))
                            .getValue());
        }
    }

    @Test
    void resolvingIsFixedOnceStarted() throws Exception {
        startPeer(false);
        startClient(false, false);
        startAdapter("localhost", true, true);
        assertThrows(IllegalStateException.class, () -> adapter.setResolving(false));
    }
}
