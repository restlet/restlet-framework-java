/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.grpc;

import static org.junit.jupiter.api.Assertions.assertTrue;

import io.grpc.ManagedChannel;
import io.grpc.ServerServiceDefinition;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.restlet.Client;
import org.restlet.Context;
import org.restlet.Server;
import org.restlet.data.Protocol;
import org.restlet.routing.Router;

/**
 * A gRPC client and server over plaintext HTTP/2, each either a Restlet adapter on a Restlet
 * connector or grpc-java's own Netty transport. Configure {@link #serverAdapter} and {@link
 * #clientAdapter} before {@link #start}; they are only used by the pairings that select them.
 */
final class GrpcPeers {

    /** Which ends of the call are Restlet. */
    enum Pairing {
        /** A {@link GrpcClientAdapter} calling grpc-java's Netty server. */
        RESTLET_CLIENT(true, false),
        /** grpc-java's Netty channel calling a {@link GrpcServerAdapter}. */
        RESTLET_SERVER(false, true),
        /** A {@link GrpcClientAdapter} calling a {@link GrpcServerAdapter}. */
        RESTLET_BOTH(true, true);

        final boolean restletClient;
        final boolean restletServer;

        Pairing(boolean restletClient, boolean restletServer) {
            this.restletClient = restletClient;
            this.restletServer = restletServer;
        }
    }

    final GrpcServerAdapter serverAdapter = new GrpcServerAdapter();
    final GrpcClientAdapter clientAdapter = new GrpcClientAdapter();
    Server http;
    io.grpc.Server nettyServer;
    Client client;
    ManagedChannel nettyChannel;

    /** The channel of the client, whichever it is. */
    ManagedChannel channel;

    GrpcPeers() {
        // Above the 5 s default, so that only the tests end their open calls.
        serverAdapter.setMaxCallDuration(Duration.ofSeconds(30));
    }

    /**
     * Starts the server, then the client calling it directly.
     *
     * @return The port of the server.
     */
    int start(Pairing pairing, ServerServiceDefinition service) throws Exception {
        int port = startServer(pairing, service);
        connect(pairing, port);
        return port;
    }

    /**
     * Starts the server of a pairing.
     *
     * @return Its port.
     */
    int startServer(Pairing pairing, ServerServiceDefinition service) throws Exception {
        if (pairing.restletServer) {
            serverAdapter.getServices().add(service);
            serverAdapter.start();
            Router router = new Router();
            serverAdapter.attachTo(router);
            Context context = new Context();
            context.getParameters().set("http.transport.protocol", "HTTP2");
            http = new Server(context, Protocol.HTTP, 0, router);
            http.start();
            return http.getActualPort();
        }
        nettyServer = NettyServerBuilder.forPort(0).addService(service).build().start();
        return nettyServer.getPort();
    }

    /** Starts the client of a pairing, calling the given local port. */
    void connect(Pairing pairing, int port) throws Exception {
        if (pairing.restletClient) {
            Context context = new Context();
            context.getParameters().set("httpClientTransportMode", "HTTP2");
            context.getParameters().set("followRedirects", "false");
            client = new Client(context, Protocol.HTTP);
            client.start();
            clientAdapter.setClient(client);
            clientAdapter.setTarget("dns:///127.0.0.1:" + port);
            clientAdapter.setPlaintext(true);
            clientAdapter.start();
            channel = clientAdapter.getChannel();
        } else {
            nettyChannel = NettyChannelBuilder.forAddress("127.0.0.1", port).usePlaintext().build();
            channel = nettyChannel;
        }
    }

    /** Stops whatever was started, the client first; may be called again. */
    void close() throws Exception {
        try {
            if (nettyChannel != null) {
                nettyChannel.shutdownNow();
                assertTrue(nettyChannel.awaitTermination(30, TimeUnit.SECONDS));
            }
            clientAdapter.stop();
        } finally {
            try {
                if (client != null) {
                    client.stop();
                }
            } finally {
                try {
                    serverAdapter.stop();
                } finally {
                    if (http != null) {
                        http.stop();
                    }
                    if (nettyServer != null) {
                        nettyServer.shutdownNow();
                        assertTrue(nettyServer.awaitTermination(30, TimeUnit.SECONDS));
                    }
                }
            }
        }
    }
}
