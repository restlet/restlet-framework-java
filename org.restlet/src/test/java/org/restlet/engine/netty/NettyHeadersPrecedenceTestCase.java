/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.engine.netty;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Client;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.Server;
import org.restlet.data.ChallengeResponse;
import org.restlet.data.ChallengeScheme;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.data.Protocol;
import org.restlet.engine.Engine;
import org.restlet.engine.connector.HttpClientHelper;
import org.restlet.engine.connector.HttpServerHelper;

/** Tests that the headers set through {@code getHeaders()} win over the Restlet API (#1198). */
class NettyHeadersPrecedenceTestCase {
    private final AtomicReference<com.sun.net.httpserver.Headers> received =
            new AtomicReference<>();
    private HttpServer peer;

    @BeforeEach
    void start() throws Exception {
        Engine.clearThreadLocalVariables();
        Engine.register(false);
        Engine.getInstance().getRegisteredClients().add(new HttpClientHelper(null));
        Engine.getInstance().getRegisteredServers().add(new HttpServerHelper(null));
        peer = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        peer.createContext(
                "/",
                exchange -> {
                    exchange.getRequestBody().readAllBytes();
                    received.set(exchange.getRequestHeaders());
                    exchange.sendResponseHeaders(204, -1);
                    exchange.close();
                });
        peer.start();
    }

    @AfterEach
    void stop() {
        peer.stop(0);
    }

    @Test
    void clientHeaders_replaceTheRestletOnes_exceptWhatTheConnectorFrames() throws Exception {
        Client client = new Client(new Context(), Protocol.HTTP);
        client.start();
        try {
            Request request =
                    new Request(
                            Method.POST, "http://localhost:" + peer.getAddress().getPort() + "/");
            request.setEntity("{}", MediaType.APPLICATION_JSON);
            request.getClientInfo().setAgent("Restlet-Agent");
            request.setChallengeResponse(
                    new ChallengeResponse(ChallengeScheme.HTTP_BASIC, "scott", "tiger"));
            request.getHeaders().add("Authorization", "Bearer abc");
            request.getHeaders().add("If-Match", "\"v1\"");
            request.getHeaders().add("Accept", "application/json;q=0.9");
            request.getHeaders().add("Accept", "*/*;q=0.1");
            request.getHeaders().add("Content-Type", "application/x-custom");
            request.getHeaders().add("Content-Length", "999");
            request.getHeaders().add("Host", "elsewhere.example:80");

            Response response = client.handle(request);

            assertEquals(204, response.getStatus().getCode());
            var headers = received.get();
            assertEquals(List.of("Bearer abc"), headers.get("Authorization"));
            assertEquals(List.of("\"v1\""), headers.get("If-Match"));
            assertEquals(List.of("application/json;q=0.9", "*/*;q=0.1"), headers.get("Accept"));
            assertEquals(List.of("application/x-custom"), headers.get("Content-Type"));
            // The connector derives the length of the body itself.
            assertEquals(List.of("2"), headers.get("Content-Length"));
            assertEquals(List.of("elsewhere.example:80"), headers.get("Host"));
        } finally {
            client.stop();
        }
    }

    @Test
    void clientUserAgent_replacesTheOneOfTheUserAgentFieldParameter() throws Exception {
        Context context = new Context();
        context.getParameters().set("userAgentField", "configured/1.0");
        Client client = new Client(context, Protocol.HTTP);
        client.start();
        try {
            Request request =
                    new Request(
                            Method.GET, "http://localhost:" + peer.getAddress().getPort() + "/");
            request.getHeaders().add("User-Agent", "sdk/1.0");

            client.handle(request);

            assertEquals(List.of("sdk/1.0"), received.get().get("User-Agent"));
        } finally {
            client.stop();
        }
    }

    @Test
    void clientUserAgent_withoutHeader_staysTheOneOfTheUserAgentFieldParameter() throws Exception {
        Context context = new Context();
        context.getParameters().set("userAgentField", "configured/1.0");
        Client client = new Client(context, Protocol.HTTP);
        client.start();
        try {
            client.handle(
                    new Request(
                            Method.GET, "http://localhost:" + peer.getAddress().getPort() + "/"));

            assertEquals(List.of("configured/1.0"), received.get().get("User-Agent"));
        } finally {
            client.stop();
        }
    }

    @Test
    void serverHeaders_replaceTheRestletOnes() throws Exception {
        Server server =
                new Server(
                        new Context(),
                        Protocol.HTTP,
                        0,
                        new Restlet() {
                            @Override
                            public void handle(Request request, Response response) {
                                response.setEntity("hello", MediaType.TEXT_PLAIN);
                                response.getHeaders().add("Content-Type", "application/x-custom");
                                response.getHeaders().add("Cache-Control", "max-age=60");
                                response.getHeaders().add("Access-Control-Max-Age", "600");
                            }
                        });
        server.start();
        try {
            HttpResponse<String> response =
                    HttpClient.newHttpClient()
                            .send(
                                    HttpRequest.newBuilder(
                                                    URI.create(
                                                            "http://localhost:"
                                                                    + server.getActualPort()
                                                                    + "/"))
                                            .build(),
                                    HttpResponse.BodyHandlers.ofString());

            assertEquals(200, response.statusCode());
            assertEquals(
                    List.of("application/x-custom"), response.headers().allValues("Content-Type"));
            assertEquals(List.of("max-age=60"), response.headers().allValues("Cache-Control"));
            assertEquals(List.of("600"), response.headers().allValues("Access-Control-Max-Age"));
            assertEquals("hello", response.body());
        } finally {
            server.stop();
        }
    }
}
