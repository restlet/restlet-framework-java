/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.server.McpAsyncServer;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpStreamableServerSession;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Client;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.Server;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import org.restlet.ext.mcp.internal.McpClientRefusedException;
import org.restlet.ext.mcp.internal.McpEras;
import org.restlet.ext.mcp.internal.McpHttpStatusException;
import org.restlet.representation.StringRepresentation;
import org.restlet.routing.Filter;
import reactor.core.publisher.Hooks;
import reactor.core.publisher.Mono;

/**
 * {@link McpClientAdapter} in {@link McpProtocol#AUTO} mode, the dual-era client of the 2026-07-28
 * revision: era detection with {@code server/discover}, fallback to an {@code initialize}
 * handshake, opt-in legacy sessions, the limits of the legacy edge, and the era cache.
 */
class McpDualEraClientTestCase {
    private static final Duration WAIT = Duration.ofSeconds(10);
    private static final McpJsonMapper MAPPER = McpJsonDefaults.getMapper();

    private final List<AutoCloseable> closing = new ArrayList<>();
    private Client connector;

    @BeforeEach
    void setUp() throws Exception {
        McpEras.clear();
        Context context = new Context();
        context.getParameters().set("followRedirects", "false");
        connector = new Client(context, Protocol.HTTP);
        connector.start();
    }

    @AfterEach
    void cleanup() throws Exception {
        Exception failure = null;
        // Clients and their connector first: a server stopping gracefully would otherwise wait
        // on the connector's idle connections.
        List<AutoCloseable> order = new ArrayList<>();
        closing.reversed().stream().filter(McpClientAdapter.class::isInstance).forEach(order::add);
        order.add(connector::stop);
        closing.reversed().stream()
                .filter(resource -> !(resource instanceof McpClientAdapter))
                .forEach(order::add);
        for (AutoCloseable resource : order) {
            try {
                resource.close();
            } catch (Exception e) {
                failure = failure == null ? e : failure;
            }
        }
        McpEras.clear();
        if (failure != null) {
            throw failure;
        }
    }

    /** A server answering {@code server/discover} gets the modern client. */
    @Test
    void speaksModernToADualEraServer() throws Exception {
        McpServerAdapter served = new McpServerAdapter();
        McpServerAdapterTestCase.addEcho(served);
        String target = serve(served, served::stop);

        McpClientAdapter client = auto(target);

        assertEquals(McpProtocol.MODERN_VERSION, client.getNegotiatedVersion());
        assertTrue(client.listTools(null).tools().stream().anyMatch(t -> "echo".equals(t.name())));
        assertEquals("echo:café", text(client.callTool("echo", Map.of("text", "café"))));
        assertEquals(McpEras.MODERN, McpEras.get(target));
    }

    /**
     * A sessionful legacy server answers the probe with a bare 400: the client falls back to {@code
     * initialize}, and with legacy sessions on, keeps the session, sends the negotiated version,
     * and deletes the session on stop.
     */
    @Test
    void fallsBackToASessionfulLegacyServer() throws Exception {
        Legacy legacy = legacy();

        McpClientAdapter client = sessions(legacy.target);

        assertEquals(McpProtocol.VERSION, client.getNegotiatedVersion());
        assertEquals(List.of("server/discover", "initialize"), legacy.host.methods);
        assertEquals(1, legacy.host.sessions.size());
        assertEquals(legacy.host.sessions.keySet().iterator().next(), client.getLegacySessionId());
        assertEquals(List.of(Map.of()), legacy.host.capabilities);
        assertEquals("echo:hi", text(client.callTool("echo", Map.of("text", "hi"))));
        assertEquals(
                McpProtocol.VERSION, legacy.host.versions.get(legacy.host.versions.size() - 1));
        assertEquals(McpEras.LEGACY, McpEras.get(legacy.target));

        client.stop();
        assertEquals(1, legacy.host.deleted.get());
        assertTrue(legacy.host.sessions.isEmpty());
    }

    /** Legacy sessions are off by default: a server opening one fails the handshake. */
    @Test
    void refusesALegacySessionUnlessAskedTo() throws Exception {
        Legacy legacy = legacy();

        McpClientAdapter client = adapter(legacy.target);

        assertThrows(RuntimeException.class, client::start);
        assertFalse(client.isStarted());
        assertNull(client.getLegacySessionId());
        assertEquals(List.of("server/discover", "initialize"), legacy.host.methods);
    }

    /**
     * A session id the caller owns is sent with every legacy request, the handshake included, and
     * never deleted.
     */
    @Test
    void sendsTheCallersSessionIdAndNeverDeletesIt() throws Exception {
        McpServerAdapter served = new McpServerAdapter();
        McpServerAdapterTestCase.addEcho(served);
        List<String> seen = new CopyOnWriteArrayList<>();
        Filter relay =
                new Filter() {
                    @Override
                    protected int beforeHandle(Request request, Response response) {
                        seen.add(
                                request.getMethod()
                                        + " "
                                        + request.getHeaders()
                                                .getFirstValue(McpProtocol.SESSION_HEADER, true));
                        // The stateless adapter refuses sessions: the relay keeps it upstream.
                        request.getHeaders().removeAll(McpProtocol.SESSION_HEADER, true);
                        return CONTINUE;
                    }
                };
        relay.setNext(served);
        String target = serve(relay, served::stop, served);
        McpClientAdapter client = new McpClientAdapter(connector, target);
        client.setRequestTimeout(WAIT);
        client.setLegacySessionId("relayed-1");
        closing.add(client);

        client.start();
        assertEquals("echo:x", text(client.callTool("echo", Map.of("text", "x"))));
        assertEquals("relayed-1", client.getLegacySessionId());
        client.stop();

        assertFalse(seen.isEmpty());
        assertTrue(seen.stream().allMatch("POST relayed-1"::equals), seen.toString());
    }

    /**
     * After a handshake, the client tells what it negotiated, for the caller to keep with the
     * session id; nothing before it starts.
     */
    @Test
    void reportsTheLegacyHandshake() throws Exception {
        Legacy legacy = legacy();
        McpClientAdapter client = adapter(legacy.target);
        client.setLegacySessions(true);
        assertNull(client.getLegacyHandshake());

        client.start();

        McpLegacyHandshake handshake = client.getLegacyHandshake();
        assertEquals(McpProtocol.VERSION, handshake.protocolVersion());
        assertTrue(handshake.capabilities().tools() != null);
        assertEquals("legacy", handshake.serverInfo().name());
        assertEquals("1", handshake.serverInfo().version());
        assertEquals(List.of("notifications/initialized"), legacy.host.notified);
    }

    /**
     * A session resumed with what its handshake negotiated gets neither {@code initialize} nor
     * {@code notifications/initialized} again, and is not deleted when the client stops.
     */
    @Test
    void resumesALegacySessionWithoutInitializingAgain() throws Exception {
        Legacy legacy = legacy();
        McpClientAdapter first = sessions(legacy.target);
        String session = first.getLegacySessionId();
        McpLegacyHandshake handshake = first.getLegacyHandshake();
        legacy.host.methods.clear();
        legacy.host.notified.clear();

        McpClientAdapter client = adapter(legacy.target);
        client.setLegacySessionId(session);
        client.setLegacyResumedHandshake(handshake);
        assertEquals(handshake, client.getLegacyResumedHandshake());
        client.start();

        assertEquals(McpProtocol.VERSION, client.getNegotiatedVersion());
        assertEquals(handshake, client.getLegacyHandshake());
        assertEquals("echo:x", text(client.callTool("echo", Map.of("text", "x"))));
        assertEquals(session, client.getLegacySessionId());
        assertEquals(List.of("tools/call"), legacy.host.methods);
        assertEquals(List.of(), legacy.host.notified);
        assertEquals(McpProtocol.VERSION, legacy.host.versions.getLast());

        client.stop();
        assertEquals(0, legacy.host.deleted.get());
        assertTrue(legacy.host.sessions.containsKey(session));
    }

    /**
     * A resumed session found expired fails the request that found it, if not sent once more, and
     * the client initializes again without it, keeping the session the server opens, which it
     * reports and doesn't delete.
     */
    @Test
    void initializesAgainWhenTheResumedSessionExpired() throws Exception {
        Legacy legacy = legacy();
        McpClientAdapter first = sessions(legacy.target);
        String session = first.getLegacySessionId();
        McpLegacyHandshake handshake = first.getLegacyHandshake();
        legacy.host.expire(session);
        legacy.host.methods.clear();
        legacy.host.notified.clear();

        McpClientAdapter client = adapter(legacy.target);
        client.setLegacySessionId(session);
        client.setLegacyResumedHandshake(
                new McpLegacyHandshake(
                        handshake.protocolVersion(), handshake.capabilities(), null));
        client.setLegacyRetryOnExpiry(false);
        client.start();
        assertNull(client.getLegacyHandshake().serverInfo());
        assertThrows(RuntimeException.class, () -> client.callTool("echo", Map.of("text", "a")));

        assertEquals("echo:b", text(client.callTool("echo", Map.of("text", "b"))));
        assertEquals(List.of("tools/call", "initialize", "tools/call"), legacy.host.methods);
        assertEquals(List.of("notifications/initialized"), legacy.host.notified);
        String renewed = client.getLegacySessionId();
        assertFalse(session.equals(renewed));
        assertTrue(legacy.host.sessions.containsKey(renewed));
        assertEquals("legacy", client.getLegacyHandshake().serverInfo().name());

        client.stop();
        assertEquals(0, legacy.host.deleted.get());
        assertTrue(legacy.host.sessions.containsKey(renewed));
    }

    /**
     * The request that found the resumed session expired, which the server never processed, is sent
     * once more on the session the client opens next: the caller sees no failure.
     */
    @Test
    void resendsTheRequestThatFoundTheResumedSessionExpired() throws Exception {
        Legacy legacy = legacy();
        McpClientAdapter first = sessions(legacy.target);
        String session = first.getLegacySessionId();
        McpLegacyHandshake handshake = first.getLegacyHandshake();
        legacy.host.expire(session);
        legacy.host.methods.clear();

        McpClientAdapter client = adapter(legacy.target);
        assertTrue(client.isLegacyRetryOnExpiry());
        client.setLegacySessionId(session);
        client.setLegacyResumedHandshake(handshake);
        client.start();

        assertEquals("echo:a", text(client.callTool("echo", Map.of("text", "a"))));
        assertEquals(List.of("tools/call", "initialize", "tools/call"), legacy.host.methods);
        String renewed = client.getLegacySessionId();
        assertFalse(session.equals(renewed));
        assertTrue(legacy.host.sessions.containsKey(renewed));
    }

    /**
     * So is a listing that found a kept session expired, without dropping an error: the failure of
     * its first exchange comes after the SDK client has failed the first attempt.
     */
    @Test
    void resendsTheRequestThatFoundTheSessionExpired() throws Exception {
        List<Throwable> dropped = recordDropped();
        try {
            Legacy legacy = legacy();
            McpClientAdapter client = sessions(legacy.target);
            String session = client.getLegacySessionId();
            legacy.host.expire(session);
            legacy.host.methods.clear();

            assertEquals(4, client.listTools(null).tools().size());
            assertEquals(List.of("tools/list", "initialize", "tools/list"), legacy.host.methods);
            assertFalse(session.equals(client.getLegacySessionId()));
        } finally {
            Hooks.resetOnErrorDropped();
        }
        assertEquals(List.of(), dropped);
    }

    /** A request is sent once more only: finding the next session expired too, it fails. */
    @Test
    void resendsTheRequestThatFoundTheSessionExpiredOnlyOnce() throws Exception {
        AtomicBoolean expiring = new AtomicBoolean();
        AtomicInteger expired = new AtomicInteger();
        Legacy legacy =
                legacy(
                        restlet -> {
                            // Answers each call on a session with a 404 once expiring
                            Filter expiringCalls =
                                    new Filter() {
                                        @Override
                                        protected int beforeHandle(
                                                Request request, Response response) {
                                            String text = text(request);
                                            if (expiring.get()
                                                    && text.contains("\"tools/call\"")
                                                    && request.getHeaders()
                                                                    .getFirstValue(
                                                                            McpProtocol
                                                                                    .SESSION_HEADER,
                                                                            true)
                                                            != null) {
                                                expired.incrementAndGet();
                                                response.setStatus(Status.CLIENT_ERROR_NOT_FOUND);
                                                return STOP;
                                            }
                                            return CONTINUE;
                                        }
                                    };
                            expiringCalls.setNext(restlet);
                            return expiringCalls;
                        });
        McpClientAdapter client = sessions(legacy.target);
        expiring.set(true);

        assertThrows(RuntimeException.class, () -> client.callTool("echo", Map.of("text", "a")));
        assertEquals(2, expired.get());
        // The second expiry starts a third handshake: the client stops once it is done, as the SDK
        // client fails to close while a handshake starts
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (legacy.host.notified.stream().filter("notifications/initialized"::equals).count() < 3
                && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(
                3,
                legacy.host.notified.stream().filter("notifications/initialized"::equals).count());
    }

    /**
     * A resent call that times out leaves the SDK client's new handshake to the SDK client, which
     * fails it and initializes again on the next call: the client stays usable.
     */
    @Test
    void staysUsableWhenTheResentCallTimesOut() throws Exception {
        AtomicInteger handshakes = new AtomicInteger();
        Legacy legacy =
                legacy(
                        restlet -> {
                            // Holds the second handshake past the request timeout
                            Filter slow =
                                    new Filter() {
                                        @Override
                                        protected int beforeHandle(
                                                Request request, Response response) {
                                            if (text(request).contains("\"initialize\"")
                                                    && handshakes.incrementAndGet() == 2) {
                                                try {
                                                    Thread.sleep(WAIT.toMillis() + 1000);
                                                } catch (InterruptedException e) {
                                                    Thread.currentThread().interrupt();
                                                }
                                            }
                                            return CONTINUE;
                                        }
                                    };
                            slow.setNext(restlet);
                            return slow;
                        });
        McpClientAdapter client = sessions(legacy.target);
        legacy.host.expire(client.getLegacySessionId());

        assertThrows(RuntimeException.class, () -> client.callTool("echo", Map.of("text", "a")));
        // A call made before the held handshake fails joins it, and fails with it: a later one
        // starts a new handshake, where an aborted one would have left every call failing
        String answer = null;
        long deadline = System.nanoTime() + 3 * WAIT.toNanos();
        while (answer == null && System.nanoTime() < deadline) {
            try {
                answer = text(client.callTool("echo", Map.of("text", "b")));
            } catch (RuntimeException e) {
                Thread.sleep(100);
            }
        }
        assertEquals("echo:b", answer);
        assertEquals(3, handshakes.get());
    }

    /**
     * An owned session is never replaced: its expiry, a {@code 404} or a failure the predicate
     * matches, fails the request, which is not sent again, and no handshake follows.
     */
    @Test
    void neverResendsOnAnOwnedSession() throws Exception {
        for (boolean matched : new boolean[] {false, true}) {
            Legacy legacy = matched ? rejecting() : legacy();
            String session = sessions(legacy.target).getLegacySessionId();
            McpClientAdapter client =
                    auto(
                            legacy.target,
                            adapter -> {
                                adapter.setLegacySessionId(session);
                                adapter.setLegacySessionExpiry(
                                        rejection ->
                                                Integer.valueOf(UNKNOWN_SESSION)
                                                        .equals(rejection.code()));
                            });
            assertEquals("echo:a", text(client.callTool("echo", Map.of("text", "a"))));
            legacy.host.expire(session);
            legacy.host.methods.clear();

            assertThrows(
                    RuntimeException.class, () -> client.callTool("echo", Map.of("text", "b")));
            assertEquals(session, client.getLegacySessionId());
            // The rejecting front answers before the host, which then sees nothing
            assertEquals(matched ? List.of() : List.of("tools/call"), legacy.host.methods);
        }
    }

    /**
     * Only a {@code 404} tells an expired session by default: a {@code 400} naming the session is a
     * plain failure, which keeps the session.
     */
    @Test
    void recognizesNoOtherExpiredSessionByDefault() throws Exception {
        Legacy legacy = rejecting();
        McpClientAdapter client = sessions(legacy.target);
        String session = client.getLegacySessionId();
        legacy.host.expire(session);

        assertThrows(RuntimeException.class, () -> client.callTool("echo", Map.of("text", "a")));
        assertThrows(RuntimeException.class, () -> client.callTool("echo", Map.of("text", "b")));
        assertEquals(session, client.getLegacySessionId());
        assertEquals(1, legacy.host.methods.stream().filter("initialize"::equals).count());
    }

    /**
     * A failure the caller's predicate matches, a {@code 400} naming the session, is an expired
     * session: the client initializes again and sends the request once more. Another {@code 400} of
     * the same server, for invalid params, keeps the session.
     */
    @Test
    void recognizesAnExpiredSessionTheCallersPredicateMatches() throws Exception {
        Legacy legacy = rejecting();
        List<McpLegacyRejection> seen = new CopyOnWriteArrayList<>();
        McpClientAdapter client =
                auto(
                        legacy.target,
                        adapter -> {
                            adapter.setLegacySessions(true);
                            adapter.setLegacySessionExpiry(
                                    rejection -> {
                                        seen.add(rejection);
                                        return rejection.status() == 400
                                                && Integer.valueOf(UNKNOWN_SESSION)
                                                        .equals(rejection.code());
                                    });
                        });
        assertNotNull(client.getLegacySessionExpiry());
        String session = client.getLegacySessionId();

        assertThrows(RuntimeException.class, () -> client.callTool("bad", Map.of()));
        assertEquals(
                new McpLegacyRejection(400, McpSchema.ErrorCodes.INVALID_PARAMS, "Invalid params"),
                seen.getLast());
        assertEquals(session, client.getLegacySessionId());

        legacy.host.expire(session);
        assertEquals("echo:a", text(client.callTool("echo", Map.of("text", "a"))));
        assertEquals(
                new McpLegacyRejection(400, UNKNOWN_SESSION, "Session not found"), seen.getLast());
        assertFalse(session.equals(client.getLegacySessionId()));
        assertEquals(2, legacy.host.methods.stream().filter("initialize"::equals).count());
    }

    /**
     * A connector error, such as a lost connection, is never offered to the predicate: the server
     * may have processed the request, which is neither resent nor taken for an expiry.
     */
    @Test
    void offersNoConnectorErrorToTheExpiryPredicate() throws Exception {
        Legacy legacy = legacy();
        AtomicBoolean failing = new AtomicBoolean();
        connector.stop();
        Context context = new Context();
        context.getParameters().set("followRedirects", "false");
        connector =
                new Client(context, Protocol.HTTP) {
                    @Override
                    public void handle(Request request, Response response) {
                        if (failing.get()
                                && request.getHeaders()
                                                .getFirstValue(McpProtocol.SESSION_HEADER, true)
                                        != null) {
                            response.setStatus(Status.CONNECTOR_ERROR_COMMUNICATION);
                            return;
                        }
                        super.handle(request, response);
                    }
                };
        connector.start();
        List<McpLegacyRejection> seen = new CopyOnWriteArrayList<>();
        McpClientAdapter client =
                auto(
                        legacy.target,
                        adapter -> {
                            adapter.setLegacySessions(true);
                            adapter.setLegacySessionExpiry(
                                    rejection -> {
                                        seen.add(rejection);
                                        return true;
                                    });
                        });
        String session = client.getLegacySessionId();
        legacy.host.methods.clear();
        failing.set(true);

        assertThrows(RuntimeException.class, () -> client.callTool("echo", Map.of("text", "a")));
        assertEquals(List.of(), seen);
        assertEquals(session, client.getLegacySessionId());
        assertEquals(List.of(), legacy.host.methods);
    }

    /** The JSON-RPC error code a {@link #rejecting()} server names an unknown session with. */
    private static final int UNKNOWN_SESSION = -32001;

    /**
     * A sessionful server answering a request with an unknown session with a {@code 400} and a
     * JSON-RPC error naming the session, as some servers do, and a call to the {@code bad} tool
     * with a {@code 400} for invalid params.
     */
    private Legacy rejecting() throws Exception {
        return legacy(
                restlet -> {
                    var host = (McpLegacySessionHost) restlet;
                    Filter rejecting =
                            new Filter() {
                                @Override
                                protected int beforeHandle(Request request, Response response) {
                                    String text = text(request);
                                    String id =
                                            request.getHeaders()
                                                    .getFirstValue(
                                                            McpProtocol.SESSION_HEADER, true);
                                    if (id != null && !host.sessions.containsKey(id)) {
                                        return reject(
                                                response, UNKNOWN_SESSION, "Session not found");
                                    }
                                    if (text.contains("\"bad\"")) {
                                        return reject(
                                                response,
                                                McpSchema.ErrorCodes.INVALID_PARAMS,
                                                "Invalid params");
                                    }
                                    return CONTINUE;
                                }
                            };
                    rejecting.setNext(host);
                    return rejecting;
                });
    }

    /**
     * Concurrent calls the server all refuses for their expired session are all sent once more, on
     * the one session opened next, even those refused after the first one's expiry failed them
     * (#1966), be it with a {@code 404} or a failure the predicate matches.
     */
    @Test
    void resendsEachConcurrentRequestRefusedForItsExpiredSession() throws Exception {
        for (int status : new int[] {404, 400}) {
            int calls = 4;
            var arrived = new CountDownLatch(calls);
            var first = new AtomicBoolean(true);
            var replaced = new CountDownLatch(1);
            Legacy legacy =
                    refusing(
                            text -> {
                                arrived.countDown();
                                await(arrived);
                                // The others are refused once the first one's expiry is handled
                                if (!first.compareAndSet(true, false)) {
                                    await(replaced);
                                }
                            },
                            status,
                            replaced);
            McpClientAdapter client = expiring(legacy.target);
            String session = client.getLegacySessionId();
            legacy.host.expire(session);
            legacy.host.methods.clear();

            List<CompletableFuture<String>> answers = new ArrayList<>();
            for (int i = 0; i < calls; i++) {
                answers.add(echo(client, "c" + i));
            }
            for (int i = 0; i < calls; i++) {
                assertEquals(
                        "echo:c" + i,
                        answers.get(i).get(WAIT.toMillis(), TimeUnit.MILLISECONDS),
                        "refused with a " + status);
            }
            assertEquals(1, legacy.host.methods.stream().filter("initialize"::equals).count());
            assertEquals(calls, legacy.host.methods.stream().filter("tools/call"::equals).count());
            assertFalse(session.equals(client.getLegacySessionId()));
        }
    }

    /**
     * So is a call not sent yet when another one finds the session expired, held by its request
     * customizer: it is sent on the new session only, never on the expired one.
     */
    @Test
    void sendsAConcurrentRequestNotSentBeforeTheExpiryOnTheNextSession() throws Exception {
        var customizing = new CountDownLatch(1);
        var replaced = new CountDownLatch(1);
        List<String> refused = new CopyOnWriteArrayList<>();
        Legacy legacy = refusing(refused::add, 404, replaced);
        McpClientAdapter client =
                expiring(
                        legacy.target,
                        request -> {
                            if (text(request).contains("late") && customizing.getCount() > 0) {
                                customizing.countDown();
                                await(replaced);
                            }
                        });
        legacy.host.expire(client.getLegacySessionId());
        legacy.host.methods.clear();

        var late = echo(client, "late");
        await(customizing);
        assertEquals("echo:a", echo(client, "a").get(WAIT.toMillis(), TimeUnit.MILLISECONDS));
        assertEquals("echo:late", late.get(WAIT.toMillis(), TimeUnit.MILLISECONDS));

        assertEquals(1, refused.size(), refused.toString());
        assertEquals(1, legacy.host.methods.stream().filter("initialize"::equals).count());
        assertEquals(2, legacy.host.methods.stream().filter("tools/call"::equals).count());
    }

    /**
     * A call the SDK client makes on the expired session once it is forgotten, but before it hears
     * of the expiry, fails without being sent, neither without a session nor on the next one.
     */
    @Test
    void neverSendsACallMadeWhileItsExpiredSessionIsReplaced() throws Exception {
        List<String> seen = new CopyOnWriteArrayList<>();
        Legacy legacy =
                legacy(
                        restlet -> {
                            Filter recording =
                                    new Filter() {
                                        @Override
                                        protected int beforeHandle(
                                                Request request, Response response) {
                                            seen.add(text(request));
                                            return CONTINUE;
                                        }
                                    };
                            recording.setNext(restlet);
                            return recording;
                        });
        var transport =
                new org.restlet.ext.mcp.internal.legacy.RestletMcpClientTransport(
                        connector,
                        legacy.target,
                        McpProtocol.DEFAULT_MAX_MESSAGE_BYTES,
                        4,
                        WAIT,
                        request -> {},
                        List.of(McpProtocol.VERSION),
                        true,
                        null);
        closing.add(() -> transport.closeGracefully().onErrorComplete().block(WAIT));
        transport.connect(incoming -> incoming).block(WAIT);
        var late = new AtomicReference<Throwable>();
        transport.setExceptionHandler(
                expiry ->
                        late.set(
                                transport
                                        .sendMessage(echoRequest("late"))
                                        .materialize()
                                        .map(signal -> String.valueOf(signal.getThrowable()))
                                        .map(IOException::new)
                                        .toFuture()
                                        .join()));
        var initialize =
                new McpSchema.JSONRPCRequest(
                        McpSchema.JSONRPC_VERSION,
                        McpSchema.METHOD_INITIALIZE,
                        "init",
                        Map.of(
                                "protocolVersion",
                                McpProtocol.VERSION,
                                "capabilities",
                                Map.of(),
                                "clientInfo",
                                Map.of("name", "test", "version", "1")));
        transport.sendMessage(initialize).block(WAIT);
        String first = transport.getSessionId();
        legacy.host.expire(first);

        assertThrows(
                RuntimeException.class,
                () -> transport.sendMessage(echoRequest("finding")).block(WAIT));
        assertTrue(late.get().getMessage().contains("MCP session " + first + " expired"));
        assertEquals(0, seen.stream().filter(text -> text.contains("late")).count());

        // Calls are sent again once the next handshake is answered
        transport.sendMessage(initialize).block(WAIT);
        assertFalse(first.equals(transport.getSessionId()));
        transport.sendMessage(echoRequest("next")).block(WAIT);
        assertEquals(1, seen.stream().filter(text -> text.contains("next")).count());
    }

    /**
     * A call the SDK client fails with the expired session before handing its request to the
     * transport is sent on the new session, once: the request handed over later is not sent.
     */
    @Test
    void resendsOnceACallFailedBeforeItReachesTheTransport() throws Exception {
        List<String> seen = new CopyOnWriteArrayList<>();
        Legacy legacy =
                legacy(
                        restlet -> {
                            Filter recording =
                                    new Filter() {
                                        @Override
                                        protected int beforeHandle(
                                                Request request, Response response) {
                                            seen.add(text(request));
                                            return CONTINUE;
                                        }
                                    };
                            recording.setNext(restlet);
                            return recording;
                        });
        McpClientAdapter client = expiring(legacy.target);
        legacy.host.expire(client.getLegacySessionId());
        var armed = new AtomicBoolean(true);
        var held = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        holdAwaited(armed, held, resume);
        try {
            var late = echo(client, "late");
            assertTrue(held.await(WAIT.toMillis(), TimeUnit.MILLISECONDS), "call held");
            assertEquals("echo:a", echo(client, "a").get(WAIT.toMillis(), TimeUnit.MILLISECONDS));
            resume.countDown();
            assertEquals("echo:late", late.get(WAIT.toMillis(), TimeUnit.MILLISECONDS));
            assertEquals("echo:b", text(client.callTool("echo", Map.of("text", "b"))));
            assertEquals(1, seen.stream().filter(text -> text.contains("late")).count());
        } finally {
            resume.countDown();
            Hooks.resetOnLastOperator("hold");
        }
    }

    /**
     * Holds the next call, once armed, where the SDK client awaits its answer, but has yet to send
     * it, until {@code resume}: to reset with {@code Hooks.resetOnLastOperator("hold")}.
     */
    private static void holdAwaited(
            AtomicBoolean armed, CountDownLatch held, CountDownLatch resume) {
        Hooks.onLastOperator(
                "hold",
                publisher -> {
                    if (armed.get()
                            && StackWalker.getInstance()
                                    .walk(
                                            frames ->
                                                    frames.anyMatch(
                                                            frame ->
                                                                    frame.getClassName()
                                                                                    .endsWith(
                                                                                            ".McpClientSession")
                                                                            && frame.getMethodName()
                                                                                    .startsWith(
                                                                                            "lambda$sendRequest")))
                            && armed.compareAndSet(true, false)) {
                        held.countDown();
                        await(resume);
                    }
                    return publisher;
                });
    }

    /**
     * So is a call that starts once the expiry is found, but before the SDK client hears of it: it
     * is failed with the expired session too.
     */
    @Test
    void resendsACallStartedBeforeTheSdkClientHearsOfTheExpiry() throws Exception {
        List<String> seen = new CopyOnWriteArrayList<>();
        Legacy legacy =
                legacy(
                        restlet -> {
                            Filter recording =
                                    new Filter() {
                                        @Override
                                        protected int beforeHandle(
                                                Request request, Response response) {
                                            seen.add(text(request));
                                            return CONTINUE;
                                        }
                                    };
                            recording.setNext(restlet);
                            return recording;
                        });
        McpClientAdapter client = expiring(legacy.target);
        var armed = new AtomicBoolean();
        var held = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var late = new AtomicReference<CompletableFuture<String>>();
        // The transport tells the SDK client of the expiry through its exception handler
        Object transport = field(field(client, "legacy"), "http");
        var handler = transport.getClass().getDeclaredField("exceptionHandler");
        handler.setAccessible(true);
        @SuppressWarnings("unchecked")
        var told = (java.util.function.Consumer<Throwable>) handler.get(transport);
        java.util.function.Consumer<Throwable> announcing =
                expiry -> {
                    if (late.get() == null) {
                        armed.set(true);
                        late.set(echo(client, "late"));
                        await(held);
                    }
                    told.accept(expiry);
                };
        handler.set(transport, announcing);
        holdAwaited(armed, held, resume);
        try {
            legacy.host.expire(client.getLegacySessionId());
            assertEquals("echo:a", echo(client, "a").get(WAIT.toMillis(), TimeUnit.MILLISECONDS));
            assertEquals(0, held.getCount(), "call held");
            resume.countDown();
            assertEquals("echo:late", late.get().get(WAIT.toMillis(), TimeUnit.MILLISECONDS));
            assertEquals("echo:b", text(client.callTool("echo", Map.of("text", "b"))));
            assertEquals(1, seen.stream().filter(text -> text.contains("late")).count());
        } finally {
            resume.countDown();
            Hooks.resetOnLastOperator("hold");
        }
    }

    private static Object field(Object target, String name) throws ReflectiveOperationException {
        var field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static McpSchema.JSONRPCRequest echoRequest(String text) {
        return new McpSchema.JSONRPCRequest(
                McpSchema.JSONRPC_VERSION,
                McpSchema.METHOD_TOOLS_CALL,
                text,
                Map.of("name", "echo", "arguments", Map.of("text", text)));
    }

    /**
     * A call the server doesn't refuse, as it may have processed it, fails once another one finds
     * the session expired, and is never sent again: neither one whose stream is open, nor one left
     * without an answer, which is not waited for until the request timeout.
     */
    @Test
    void neverResendsAConcurrentRequestTheServerDidNotRefuse() throws Exception {
        var silent = new CountDownLatch(1);
        var end = new CountDownLatch(1);
        List<String> seen = new CopyOnWriteArrayList<>();
        Legacy legacy =
                refusing(
                        text -> {
                            seen.add(text);
                            if (text.contains("silent")) {
                                silent.countDown();
                                await(end);
                            }
                        },
                        404,
                        new CountDownLatch(1));
        McpClientAdapter client = expiring(legacy.target);
        try {
            var held = call(client, "hold", "held");
            long deadline = System.nanoTime() + WAIT.toNanos();
            while (!legacy.host.replies.containsKey("hold") && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertTrue(legacy.host.replies.containsKey("hold"), "call reached the server");
            // Forgets the session without ending the held call's stream, which stays open
            McpStreamableServerSession forgotten =
                    legacy.host.sessions.remove(client.getLegacySessionId());
            closing.add(() -> forgotten.closeGracefully().onErrorComplete().block(WAIT));
            legacy.host.methods.clear();
            var unanswered = echo(client, "silent");
            await(silent);

            assertEquals("echo:a", echo(client, "a").get(WAIT.toMillis(), TimeUnit.MILLISECONDS));
            for (var call : List.of(held, unanswered)) {
                assertThrows(
                        java.util.concurrent.ExecutionException.class,
                        () -> call.get(WAIT.toMillis() / 2, TimeUnit.MILLISECONDS));
            }
            assertEquals("echo:b", text(client.callTool("echo", Map.of("text", "b"))));
            // Only the call refused was sent again, and the next one, on the new session
            assertEquals(
                    List.of("initialize", "tools/call", "tools/call"),
                    legacy.host.methods.stream().toList());
            assertEquals(1, seen.stream().filter(text -> text.contains("silent")).count());
        } finally {
            end.countDown();
        }
    }

    /** A client replacing the sessions a server refuses with a 404 or {@link #UNKNOWN_SESSION}. */
    private McpClientAdapter expiring(String target) {
        return expiring(target, request -> {});
    }

    private McpClientAdapter expiring(
            String target, java.util.function.Consumer<Request> customizer) {
        return auto(
                target,
                adapter -> {
                    adapter.setRequestCustomizer(customizer);
                    adapter.setLegacySessions(true);
                    adapter.setMaxConcurrentCalls(8);
                    adapter.setLegacySessionExpiry(
                            rejection -> Integer.valueOf(UNKNOWN_SESSION).equals(rejection.code()));
                });
    }

    /** Calls the {@code echo} tool on a thread of its own. */
    private static CompletableFuture<String> echo(McpClientAdapter client, String text) {
        return call(client, "echo", text);
    }

    /** Calls a tool on a thread of its own. */
    private static CompletableFuture<String> call(
            McpClientAdapter client, String tool, String text) {
        var answer = new CompletableFuture<String>();
        Thread.ofVirtual()
                .start(
                        () -> {
                            try {
                                answer.complete(text(client.callTool(tool, Map.of("text", text))));
                            } catch (RuntimeException e) {
                                answer.completeExceptionally(e);
                            }
                        });
        return answer;
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(WAIT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * A sessionful server refusing a request with an unknown session, once held.
     *
     * @param hold Holds such a request, given its text.
     * @param status The status, a {@code 404}, or a {@code 400} naming the session.
     * @param initialized Counted down by an {@code initialize} once a request was refused.
     */
    private Legacy refusing(
            java.util.function.Consumer<String> hold, int status, CountDownLatch initialized)
            throws Exception {
        var refused = new AtomicBoolean();
        return legacy(
                restlet -> {
                    var host = (McpLegacySessionHost) restlet;
                    Filter refusing =
                            new Filter() {
                                @Override
                                protected int beforeHandle(Request request, Response response) {
                                    String text = text(request);
                                    String id =
                                            request.getHeaders()
                                                    .getFirstValue(
                                                            McpProtocol.SESSION_HEADER, true);
                                    if (id != null && !host.sessions.containsKey(id)) {
                                        hold.accept(text);
                                        refused.set(true);
                                        if (status == 404) {
                                            response.setStatus(Status.CLIENT_ERROR_NOT_FOUND);
                                            return STOP;
                                        }
                                        return reject(
                                                response, UNKNOWN_SESSION, "Session not found");
                                    }
                                    if (refused.get() && text.contains("\"initialize\"")) {
                                        initialized.countDown();
                                    }
                                    return CONTINUE;
                                }
                            };
                    refusing.setNext(host);
                    return refusing;
                });
    }

    /** Answers a {@code 400} with a JSON-RPC error. */
    private static int reject(Response response, int code, String message) {
        response.setStatus(Status.CLIENT_ERROR_BAD_REQUEST);
        response.setEntity(
                new StringRepresentation(
                        "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":"
                                + code
                                + ",\"message\":\""
                                + message
                                + "\"}}",
                        MediaType.APPLICATION_JSON));
        return Filter.STOP;
    }

    /** The text of a POST, which stays readable, or empty for another request. */
    private static String text(Request request) {
        if (!Method.POST.equals(request.getMethod()) || request.getEntity() == null) {
            return "";
        }
        try {
            String text = request.getEntity().getText();
            request.setEntity(new StringRepresentation(text, MediaType.APPLICATION_JSON));
            return text;
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /** A modern server ignores a resumed legacy session: the client speaks 2026-07-28. */
    @Test
    void resumesNoLegacySessionWithAModernServer() throws Exception {
        McpServerAdapter served = new McpServerAdapter();
        McpServerAdapterTestCase.addEcho(served);
        String target = serve(served, served::stop);

        McpClientAdapter client =
                auto(
                        target,
                        adapter -> {
                            adapter.setLegacySessionId("resumed-1");
                            adapter.setLegacyResumedHandshake(
                                    new McpLegacyHandshake(McpProtocol.VERSION, null, null));
                        });

        assertEquals(McpProtocol.MODERN_VERSION, client.getNegotiatedVersion());
        assertNull(client.getLegacyHandshake());
        assertEquals("echo:y", text(client.callTool("echo", Map.of("text", "y"))));
    }

    /** A resumed handshake needs the session id, and a legacy revision. */
    @Test
    void refusesAResumedHandshakeWithoutASession() {
        McpClientAdapter client = adapter("http://localhost:1/mcp");
        client.setLegacyResumedHandshake(new McpLegacyHandshake(McpProtocol.VERSION, null, null));

        assertThrows(IllegalStateException.class, client::start);
        assertThrows(
                IllegalArgumentException.class,
                () -> new McpLegacyHandshake(McpProtocol.MODERN_VERSION, null, null));
    }

    /** The era found is remembered: the next client to the endpoint skips the probe. */
    @Test
    void remembersTheEraOfAnEndpoint() throws Exception {
        Legacy legacy = legacy();
        sessions(legacy.target).stop();
        legacy.host.methods.clear();

        McpClientAdapter again = sessions(legacy.target);

        assertEquals(McpProtocol.VERSION, again.getNegotiatedVersion());
        assertEquals(List.of("initialize"), legacy.host.methods.subList(0, 1));
        assertFalse(legacy.host.methods.contains("server/discover"));
    }

    /** A remembered era that proves wrong is forgotten, and the endpoint probed again. */
    @Test
    void probesAgainWhenTheRememberedEraIsWrong() throws Exception {
        McpServerAdapter served = new McpServerAdapter();
        McpServerAdapterTestCase.addEcho(served);
        String target = serve(served, served::stop);
        McpEras.put(target, McpEras.LEGACY);

        McpClientAdapter client = auto(target);

        // The 2025-11-25 stateless server takes the handshake: the cache only skipped the probe.
        assertEquals(McpProtocol.VERSION, client.getNegotiatedVersion());
        assertEquals("echo:x", text(client.callTool("echo", Map.of("text", "x"))));

        McpEras.put(target, McpEras.MODERN);
        Legacy legacy = legacy();
        McpEras.put(legacy.target, McpEras.MODERN);
        McpClientAdapter fallback = sessions(legacy.target);
        assertEquals(McpProtocol.VERSION, fallback.getNegotiatedVersion());
        assertEquals(McpEras.LEGACY, McpEras.get(legacy.target));
    }

    /**
     * The legacy edge declares no capability and refuses what a legacy server asks: an elicitation
     * is never sent, even with an elicitation handler set. A ping from the server is answered
     * (#1926).
     */
    @Test
    void refusesWhatALegacyServerAsks() throws Exception {
        Legacy legacy = legacy();
        McpClientAdapter client =
                auto(
                        legacy.target,
                        adapter -> {
                            adapter.setLegacySessions(true);
                            adapter.setFormElicitation(
                                    request ->
                                            Mono.just(
                                                    io.modelcontextprotocol.modern.McpSchema
                                                            .ElicitResult.decline()));
                        });

        assertEquals(List.of(Map.of()), legacy.host.capabilities);
        assertEquals("refused", text(client.callTool("ask", Map.of())));
        assertFalse(legacy.host.replies.get("ask").contains("request"));
        assertEquals("answered", text(client.callTool("ping", Map.of())));
        assertEquals(List.of("request", "response"), legacy.host.replies.get("ping"));
    }

    /**
     * A legacy server without sessions may still send a request on a response stream: it is
     * answered, and the call goes on.
     */
    @Test
    void answersWhatASessionlessLegacyServerAsks() throws Exception {
        Legacy legacy = legacy();
        legacy.host.sessionless = true;

        McpClientAdapter client = auto(legacy.target);

        assertNull(client.getLegacySessionId());
        assertEquals("answered", text(client.callTool("ping", Map.of())));
        assertEquals(List.of("request", "response"), legacy.host.replies.get("ping"));
    }

    /** The reply doesn't wait for a call slot: the stream it answers may hold the only one. */
    @Test
    void answersWhatALegacyServerAsksWithASingleCallSlot() throws Exception {
        Legacy legacy = legacy();

        McpClientAdapter client =
                auto(
                        legacy.target,
                        adapter -> {
                            adapter.setLegacySessions(true);
                            adapter.setMaxConcurrentCalls(1);
                        });

        assertEquals("answered", text(client.callTool("ping", Map.of())));
        assertEquals(List.of("request", "response"), legacy.host.replies.get("ping"));
    }

    /** A stalled session deletion is aborted at the request timeout: stopping doesn't hang. */
    @Test
    void stopsWhenTheSessionDeletionStalls() throws Exception {
        var release = new CountDownLatch(1);
        var deleting = new CountDownLatch(1);
        Legacy legacy =
                legacy(
                        host -> {
                            Filter stall =
                                    new Filter() {
                                        @Override
                                        protected int beforeHandle(
                                                Request request, Response response) {
                                            if (Method.DELETE.equals(request.getMethod())) {
                                                deleting.countDown();
                                                try {
                                                    release.await();
                                                } catch (InterruptedException e) {
                                                    Thread.currentThread().interrupt();
                                                }
                                            }
                                            return CONTINUE;
                                        }
                                    };
                            stall.setNext(host);
                            return stall;
                        });
        closing.add(release::countDown);
        McpClientAdapter client =
                auto(
                        legacy.target,
                        adapter -> {
                            adapter.setLegacySessions(true);
                            adapter.setRequestTimeout(Duration.ofMillis(500));
                        });
        assertEquals("echo:x", text(client.callTool("echo", Map.of("text", "x"))));

        assertTimeoutPreemptively(Duration.ofSeconds(5), client::stop);
        assertEquals(0, deleting.getCount(), "the deletion was sent");
    }

    /** The legacy fallback only sends what 2026-07-28 keeps, asserted on the wire. */
    @Test
    void theLegacyFallbackSendsNoDeprecatedMethod() throws Exception {
        Legacy legacy = legacy();
        McpClientAdapter client = sessions(legacy.target);

        client.listTools(null);
        client.callTool("echo", Map.of("text", "wire"));
        client.stop();

        assertTrue(
                Set.of("server/discover", "initialize", "tools/list", "tools/call")
                        .containsAll(legacy.host.methods),
                legacy.host.methods.toString());
        assertEquals(0, legacy.host.opened.get(), "no listening GET stream");
    }

    /** A JSON-RPC error other than an unsupported version, such as method not found, is legacy. */
    @Test
    void fallsBackOnANonModernJsonRpcError() throws Exception {
        McpServerAdapter served = new McpServerAdapter();
        McpServerAdapterTestCase.addEcho(served);
        // Every request reaches the 2025-11-25 server, which doesn't know server/discover.
        Filter legacyOnly =
                new Filter() {
                    @Override
                    protected int beforeHandle(Request request, Response response) {
                        request.getHeaders().set(McpProtocol.VERSION_HEADER, McpProtocol.VERSION);
                        return CONTINUE;
                    }
                };
        legacyOnly.setNext(served);
        String target = serve(legacyOnly, served::stop, served);

        McpClientAdapter client = auto(target);

        assertEquals(McpProtocol.VERSION, client.getNegotiatedVersion());
        assertEquals("echo:ok", text(client.callTool("echo", Map.of("text", "ok"))));
    }

    /**
     * An unsupported version error naming a legacy revision leads to the handshake, even with a
     * status refusing the client.
     */
    @Test
    void fallsBackWhenTheModernServerOffersALegacyRevision() throws Exception {
        for (int status : List.of(400, 403)) {
            McpServerAdapter served = new McpServerAdapter();
            McpServerAdapterTestCase.addEcho(served);
            String target =
                    serve(
                            new UnsupportedModern(List.of(McpProtocol.VERSION), served)
                                    .status(status),
                            served::stop,
                            served);

            McpClientAdapter client = auto(target);

            assertEquals(McpProtocol.VERSION, client.getNegotiatedVersion(), "status " + status);
        }
    }

    /** An unsupported version error naming no revision the client knows fails the start. */
    @Test
    void failsWhenNoRevisionIsShared() throws Exception {
        McpServerAdapter served = new McpServerAdapter();
        String target =
                serve(new UnsupportedModern(List.of("2099-01-01"), served), served::stop, served);

        McpClientAdapter client = adapter(target);
        IllegalStateException failure = assertThrows(IllegalStateException.class, client::start);

        assertTrue(failure.getMessage().contains("2099-01-01"), failure.getMessage());
        assertFalse(client.isStarted());
        assertNull(McpEras.get(target));
    }

    /**
     * A header mismatch or a missing client capability error comes from a modern server, whatever
     * its status: the start fails with it, as the SDK's client reports it, without an {@code
     * initialize} handshake.
     */
    @Test
    void doesNotFallBackOnAModernOnlyError() throws Exception {
        for (int status : List.of(400, 403)) {
            modernOnlyError(status);
        }
    }

    private void modernOnlyError(int status) throws Exception {
        for (int code :
                List.of(
                        io.modelcontextprotocol.modern.McpSchema.ErrorCodes.HEADER_MISMATCH,
                        io.modelcontextprotocol.modern.McpSchema.ErrorCodes
                                .MISSING_REQUIRED_CLIENT_CAPABILITY)) {
            var handshakes = new AtomicInteger();
            Restlet legacy =
                    new Restlet() {
                        @Override
                        public void handle(Request request, Response response) {
                            handshakes.incrementAndGet();
                            response.setStatus(Status.SERVER_ERROR_INTERNAL);
                        }
                    };
            String target =
                    serve(new UnsupportedModern(code, null, legacy).status(status), () -> {});

            McpClientAdapter client = adapter(target);

            RuntimeException failure = assertThrows(RuntimeException.class, client::start);
            assertTrue(
                    failure instanceof io.modelcontextprotocol.modern.McpException mcp
                            && !(failure instanceof McpClientRefusedException)
                            && mcp.error().code() == code,
                    "status " + status + ": " + failure);
            assertEquals(0, handshakes.get());
            assertFalse(client.isStarted());
            assertNull(McpEras.get(target));
        }
    }

    /**
     * A server error is not a sign of either era, bare or with a JSON-RPC error answering the
     * request: the start fails without a handshake or another probe, and an era remembered for the
     * endpoint stays.
     */
    @Test
    void doesNotFallBackOnAServerError() throws Exception {
        for (boolean correlated : List.of(false, true)) {
            var posts = new AtomicInteger();
            Restlet unavailable =
                    new Restlet() {
                        @Override
                        public void handle(Request request, Response response) {
                            posts.incrementAndGet();
                            response.setStatus(Status.SERVER_ERROR_SERVICE_UNAVAILABLE);
                            if (correlated) {
                                response.setEntity(internalError(request));
                            }
                        }
                    };
            String target = serve(unavailable, () -> {});

            McpClientAdapter client = adapter(target);

            assertThrows(RuntimeException.class, client::start);
            assertEquals(1, posts.get(), "correlated=" + correlated);
            assertNull(McpEras.get(target));

            for (String era : List.of(McpEras.MODERN, McpEras.LEGACY)) {
                posts.set(0);
                McpEras.put(target, era);

                McpClientAdapter cached = adapter(target);

                assertThrows(RuntimeException.class, cached::start, era);
                assertEquals(1, posts.get(), era + ", correlated=" + correlated);
                assertEquals(era, McpEras.get(target));
            }
        }
    }

    /**
     * A {@code 401}, {@code 403}, {@code 407} or {@code 429} answering the probe refuses the
     * client, not the request, bare or with a JSON-RPC error answering the request: the start fails
     * with it, without a handshake, and remembers no era, so the next start probes again and finds
     * the modern server. With an era remembered, the start fails after the era's first request, and
     * forgets it.
     */
    @Test
    void doesNotFallBackOnARefusedClient() throws Exception {
        for (boolean correlated : List.of(false, true)) {
            for (int code : List.of(401, 403, 407, 429)) {
                refuses(code, correlated);
            }
        }
    }

    /**
     * A probe answered with an event stream and an error status is judged as a JSON answer is: a
     * refusal keeps its status, a modern-only error or a server error fails the start, a stream
     * without the response goes by its status, and an unsupported version error naming a legacy
     * revision leads to the handshake.
     */
    @Test
    void judgesAProbeAnsweredWithAnEventStreamAsAJsonAnswer() throws Exception {
        var handshakes = new AtomicInteger();
        Restlet counted =
                new Restlet() {
                    @Override
                    public void handle(Request request, Response response) {
                        handshakes.incrementAndGet();
                        response.setStatus(Status.SERVER_ERROR_INTERNAL);
                    }
                };
        String limited =
                serve(new UnsupportedModern(-32001, null, counted).status(429).events(), () -> {});
        McpClientAdapter refused = adapter(limited);

        RuntimeException failure = assertThrows(RuntimeException.class, refused::start);
        assertEquals(429, statusOf(failure), failure.toString());
        assertEquals(0, handshakes.get());
        assertNull(McpEras.get(limited));

        int mismatch = io.modelcontextprotocol.modern.McpSchema.ErrorCodes.HEADER_MISMATCH;
        String modern =
                serve(
                        new UnsupportedModern(mismatch, null, counted).status(400).events(),
                        () -> {});
        McpClientAdapter modernOnly = adapter(modern);

        RuntimeException error = assertThrows(RuntimeException.class, modernOnly::start);
        assertTrue(
                error instanceof io.modelcontextprotocol.modern.McpException mcp
                        && !(error instanceof McpClientRefusedException)
                        && mcp.error().code() == mismatch,
                error.toString());
        assertEquals(0, handshakes.get());
        assertNull(McpEras.get(modern));

        String failing =
                serve(new UnsupportedModern(-32603, null, counted).status(503).events(), () -> {});
        McpClientAdapter unavailable = adapter(failing);

        assertThrows(RuntimeException.class, unavailable::start);
        assertEquals(0, handshakes.get());
        assertNull(McpEras.get(failing));

        List<String> silenced = new CopyOnWriteArrayList<>();
        Restlet silent =
                new Restlet() {
                    @Override
                    public void handle(Request request, Response response) {
                        silenced.add(method(request));
                        response.setStatus(Status.CLIENT_ERROR_FORBIDDEN);
                        response.setEntity(
                                new StringRepresentation(
                                        ": no response\n\n", MediaType.TEXT_EVENT_STREAM));
                    }
                };
        String forbidden = serve(silent, () -> {});
        McpClientAdapter refusedWithoutResponse = adapter(forbidden);

        RuntimeException bare = assertThrows(RuntimeException.class, refusedWithoutResponse::start);
        assertEquals(403, statusOf(bare), bare.toString());
        assertEquals(List.of("server/discover"), silenced);
        assertNull(McpEras.get(forbidden));

        McpServerAdapter behind = new McpServerAdapter();
        McpServerAdapterTestCase.addEcho(behind);
        Filter unknown =
                new Filter() {
                    @Override
                    protected int beforeHandle(Request request, Response response) {
                        if (McpProtocol.MODERN_VERSION.equals(
                                request.getHeaders()
                                        .getFirstValue(McpProtocol.VERSION_HEADER, true))) {
                            response.setStatus(Status.CLIENT_ERROR_NOT_FOUND);
                            response.setEntity(
                                    new StringRepresentation(
                                            ": no response\n\n", MediaType.TEXT_EVENT_STREAM));
                            return STOP;
                        }
                        return CONTINUE;
                    }
                };
        unknown.setNext(behind);
        String legacyOnly = serve(unknown, behind::stop, behind);

        assertEquals(McpProtocol.VERSION, auto(legacyOnly).getNegotiatedVersion());
        assertEquals(McpEras.LEGACY, McpEras.get(legacyOnly));

        McpServerAdapter served = new McpServerAdapter();
        McpServerAdapterTestCase.addEcho(served);
        String offering =
                serve(
                        new UnsupportedModern(List.of(McpProtocol.VERSION), served)
                                .status(403)
                                .events(),
                        served::stop,
                        served);

        assertEquals(McpProtocol.VERSION, auto(offering).getNegotiatedVersion());
    }

    /**
     * Past the probe, a refusal answered with an event stream reaches the caller as the server's
     * JSON-RPC error, as before.
     */
    @Test
    void passesARefusalPastTheProbeAnsweredWithAnEventStream() throws Exception {
        McpServerAdapter served = new McpServerAdapter();
        McpServerAdapterTestCase.addEcho(served);
        var refuse = new AtomicBoolean();
        Filter gate =
                new Filter() {
                    @Override
                    protected int beforeHandle(Request request, Response response) {
                        if (!refuse.get()) {
                            return CONTINUE;
                        }
                        response.setStatus(Status.CLIENT_ERROR_FORBIDDEN);
                        response.setEntity(
                                new StringRepresentation(
                                        "event: message\ndata: "
                                                + error(request, -32001, "Refused").getText()
                                                + "\n\n",
                                        MediaType.TEXT_EVENT_STREAM));
                        return STOP;
                    }
                };
        gate.setNext(served);
        McpClientAdapter client = auto(serve(gate, served::stop, served));
        assertEquals(McpProtocol.MODERN_VERSION, client.getNegotiatedVersion());

        refuse.set(true);
        RuntimeException call =
                assertThrows(RuntimeException.class, () -> client.callTool("echo", Map.of()));

        Throwable cause = reactor.core.Exceptions.unwrap(call);
        assertTrue(
                cause instanceof io.modelcontextprotocol.modern.McpException mcp
                        && !(cause instanceof McpClientRefusedException)
                        && mcp.error().code() == -32001
                        && "Refused".equals(mcp.error().message()),
                cause.toString());
    }

    /** Checks the starts against a server refusing the client with a status, then answering. */
    private void refuses(int code, boolean correlated) throws Exception {
        String label = "status " + code + ", correlated=" + correlated;
        McpServerAdapter served = new McpServerAdapter();
        McpServerAdapterTestCase.addEcho(served);
        var refuse = new AtomicBoolean(true);
        List<String> methods = new CopyOnWriteArrayList<>();
        Filter gate =
                new Filter() {
                    @Override
                    protected int beforeHandle(Request request, Response response) {
                        methods.add(method(request));
                        if (refuse.get()) {
                            response.setStatus(Status.valueOf(code));
                            if (correlated) {
                                response.setEntity(error(request, -32001, "Refused"));
                            }
                            return STOP;
                        }
                        return CONTINUE;
                    }
                };
        gate.setNext(served);
        String target = serve(gate, served::stop, served);

        McpClientAdapter refused = adapter(target);

        RuntimeException failure = assertThrows(RuntimeException.class, refused::start);
        assertEquals(code, statusOf(failure), label + ": " + failure);
        assertEquals(List.of("server/discover"), methods, label);
        assertFalse(refused.isStarted());
        assertNull(McpEras.get(target), label);

        for (String era : List.of(McpEras.MODERN, McpEras.LEGACY)) {
            methods.clear();
            McpEras.put(target, era);

            McpClientAdapter cached = adapter(target);

            RuntimeException again = assertThrows(RuntimeException.class, cached::start);
            assertEquals(code, statusOf(again), era + ", " + label + ": " + again);
            assertEquals(1, methods.size(), era + ", " + label + ": " + methods);
            assertNull(McpEras.get(target), era + ", " + label);
        }

        refuse.set(false);
        methods.clear();
        McpClientAdapter next = auto(target);

        assertEquals(McpProtocol.MODERN_VERSION, next.getNegotiatedVersion(), label);
        assertEquals("server/discover", methods.getFirst());
        assertEquals(McpEras.MODERN, McpEras.get(target));
        assertEquals("echo:" + code, text(next.callTool("echo", Map.of("text", "" + code))));

        // Past the probe, a refusal reaches the caller as before: a JSON-RPC error by its code,
        // not as a refused probe.
        refuse.set(true);
        RuntimeException call =
                assertThrows(RuntimeException.class, () -> next.callTool("echo", Map.of()));
        if (correlated) {
            Throwable cause = reactor.core.Exceptions.unwrap(call);
            assertTrue(
                    cause instanceof io.modelcontextprotocol.modern.McpException mcp
                            && !(cause instanceof McpClientRefusedException)
                            && mcp.error().code() == -32001
                            && "Refused".equals(mcp.error().message()),
                    label + ": " + cause);
        } else {
            assertEquals(code, statusOf(call), label + ": " + call);
        }
    }

    /**
     * A {@code 400}, {@code 404}, {@code 405}, {@code 406} or {@code 415} answering the probe, as a
     * server answers a method or a message shape it doesn't know, marks a legacy server, bare or
     * with a JSON-RPC error answering the request.
     */
    @Test
    void fallsBackOnAnUnsupportedRequestStatus() throws Exception {
        for (boolean correlated : List.of(false, true)) {
            for (int code : List.of(400, 404, 405, 406, 415)) {
                unsupportedRequest(code, correlated);
            }
        }
    }

    private void unsupportedRequest(int code, boolean correlated) throws Exception {
        McpServerAdapter served = new McpServerAdapter();
        McpServerAdapterTestCase.addEcho(served);
        Filter legacyOnly =
                new Filter() {
                    @Override
                    protected int beforeHandle(Request request, Response response) {
                        if (McpProtocol.MODERN_VERSION.equals(
                                request.getHeaders()
                                        .getFirstValue(McpProtocol.VERSION_HEADER, true))) {
                            response.setStatus(Status.valueOf(code));
                            if (correlated) {
                                response.setEntity(error(request, -32601, "Method not found"));
                            }
                            return STOP;
                        }
                        return CONTINUE;
                    }
                };
        legacyOnly.setNext(served);
        String target = serve(legacyOnly, served::stop, served);

        McpClientAdapter client = auto(target);

        assertEquals(McpProtocol.VERSION, client.getNegotiatedVersion(), "status " + code);
        assertEquals("echo:" + code, text(client.callTool("echo", Map.of("text", "" + code))));
        assertEquals(McpEras.LEGACY, McpEras.get(target));
    }

    /** The JSON-RPC method of a request, read without consuming its entity. */
    private static String method(Request request) {
        Map<String, Object> rpc = rpc(request);
        return rpc == null ? request.getMethod().getName() : String.valueOf(rpc.get("method"));
    }

    /** The JSON-RPC message of a request, or null without one, read without consuming it. */
    private static Map<String, Object> rpc(Request request) {
        try {
            if (!request.isEntityAvailable()) {
                return null;
            }
            String body = request.getEntity().getText();
            request.setEntity(new StringRepresentation(body, MediaType.APPLICATION_JSON));
            return MAPPER.readValue(body, new TypeRef<>() {});
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The HTTP status of the first status exception causing a failure, or -1. */
    private static int statusOf(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof McpHttpStatusException status) {
                return status.getStatusCode();
            }
            if (cause instanceof McpClientRefusedException refused) {
                return refused.getStatus();
            }
        }
        return -1;
    }

    /** A JSON-RPC internal error answering the request, whatever its era. */
    private static StringRepresentation internalError(Request request) {
        return error(request, -32603, "Service unavailable");
    }

    /** A JSON-RPC error answering the request, whatever its era. */
    private static StringRepresentation error(Request request, int code, String message) {
        try {
            Map<String, Object> rpc =
                    MAPPER.readValue(request.getEntity().getText(), new TypeRef<>() {});
            var error =
                    Map.of(
                            "jsonrpc",
                            "2.0",
                            "id",
                            rpc.get("id"),
                            "error",
                            Map.of("code", code, "message", message));
            return new StringRepresentation(
                    MAPPER.writeValueAsString(error), MediaType.APPLICATION_JSON);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * A remembered legacy era that a modern-only server refuses with a {@code 4xx} refusing the
     * request itself, such as a {@code 400}, is forgotten, and the endpoint probed again.
     */
    @Test
    void probesAgainWhenAModernServerRefusesTheHandshake() throws Exception {
        McpServerAdapter served = new McpServerAdapter();
        McpServerAdapterTestCase.addEcho(served);
        Filter modernOnly =
                new Filter() {
                    @Override
                    protected int beforeHandle(Request request, Response response) {
                        if (McpProtocol.MODERN_VERSION.equals(
                                request.getHeaders()
                                        .getFirstValue(McpProtocol.VERSION_HEADER, true))) {
                            return CONTINUE;
                        }
                        response.setStatus(Status.CLIENT_ERROR_BAD_REQUEST);
                        return STOP;
                    }
                };
        modernOnly.setNext(served);
        String target = serve(modernOnly, served::stop, served);
        McpEras.put(target, McpEras.LEGACY);

        McpClientAdapter client = auto(target);

        assertEquals(McpProtocol.MODERN_VERSION, client.getNegotiatedVersion());
        assertEquals(McpEras.MODERN, McpEras.get(target));
    }

    /**
     * Each earlier revision an auto client offers is accepted from a legacy server, and sent with
     * the requests that follow; a revision it doesn't offer fails the start.
     */
    @Test
    void negotiatesEachLegacyRevision() throws Exception {
        for (String revision : McpProtocol.LEGACY_VERSIONS) {
            Legacy legacy = legacy();
            legacy.host.negotiate = revision;

            McpClientAdapter client = sessions(legacy.target);

            assertEquals(revision, client.getNegotiatedVersion());
            assertEquals(
                    "echo:" + revision, text(client.callTool("echo", Map.of("text", revision))));
            assertEquals(revision, legacy.host.versions.getLast(), legacy.host.versions.toString());
        }

        Legacy unlisted = legacy();
        unlisted.host.negotiate = "2024-10-07";
        McpClientAdapter client = adapter(unlisted.target);
        client.setLegacySessions(true);

        assertThrows(RuntimeException.class, client::start);
        assertFalse(client.isStarted());
        assertNull(McpEras.get(unlisted.target));
    }

    /**
     * An explicit legacy client, {@link McpProtocol#VERSION}, sends no probe: its {@code
     * initialize} offers that revision, and it accepts each earlier one a legacy server answers
     * with, sent with the requests that follow, without remembering an era. A revision it doesn't
     * know fails the start.
     */
    @Test
    void anExplicitLegacyClientNegotiatesEachLegacyRevision() throws Exception {
        for (String revision : McpProtocol.LEGACY_VERSIONS) {
            Legacy legacy = legacy();
            legacy.host.negotiate = revision;

            McpClientAdapter client = explicit(legacy.target);
            client.start();

            assertEquals(revision, client.getNegotiatedVersion());
            assertEquals(List.of("initialize"), legacy.host.methods.subList(0, 1));
            assertFalse(legacy.host.methods.contains("server/discover"));
            assertEquals(List.of(McpProtocol.VERSION), legacy.host.offered);
            assertEquals(
                    "echo:" + revision, text(client.callTool("echo", Map.of("text", revision))));
            assertEquals(revision, legacy.host.versions.getLast(), legacy.host.versions.toString());
            assertNull(McpEras.get(legacy.target));
        }

        Legacy unlisted = legacy();
        unlisted.host.negotiate = "2024-10-07";
        McpClientAdapter client = explicit(unlisted.target);

        assertThrows(RuntimeException.class, client::start);
        assertFalse(client.isStarted());
    }

    /**
     * Resources, resource templates and prompts list in either era, on the modern types, and a
     * cursor reaches the server.
     */
    @Test
    void listsResourcesTemplatesAndPromptsInEitherEra() throws Exception {
        McpServerAdapter served = new McpServerAdapter();
        served.getResources().add(McpTestFeatures.resource("test://fixed", "text"));
        served.getResourceTemplates().add(McpTestFeatures.template("test://items/{id}", "text"));
        served.getPrompts().add(McpTestFeatures.prompt("greet", "greeting", "hello"));
        List<String> cursors = new CopyOnWriteArrayList<>();
        String target =
                serve(
                        new Filter(null, served) {
                            @Override
                            protected int beforeHandle(Request request, Response response) {
                                cursors.addAll(cursor(request));
                                return CONTINUE;
                            }
                        },
                        served::stop,
                        served);

        for (String revision : List.of(McpProtocol.VERSION, McpProtocol.MODERN_VERSION)) {
            McpClientAdapter client = new McpClientAdapter(connector, target);
            client.setRequestTimeout(WAIT);
            client.setProtocolVersion(revision);
            closing.add(client);
            cursors.clear();
            assertThrows(IllegalStateException.class, () -> client.listResources(null));
            assertThrows(IllegalStateException.class, () -> client.listResourceTemplates(null));
            assertThrows(IllegalStateException.class, () -> client.listPrompts(null));
            client.start();
            assertEquals(revision, client.getNegotiatedVersion());

            io.modelcontextprotocol.modern.McpSchema.ListResourcesResult resources =
                    client.listResources(null);
            assertEquals(
                    List.of("test://fixed"),
                    resources.resources().stream().map(r -> r.uri()).toList(),
                    revision);
            assertNull(resources.nextCursor(), revision);
            io.modelcontextprotocol.modern.McpSchema.ListResourceTemplatesResult templates =
                    client.listResourceTemplates(null);
            assertEquals(
                    List.of("test://items/{id}"),
                    templates.resourceTemplates().stream().map(t -> t.uriTemplate()).toList(),
                    revision);
            io.modelcontextprotocol.modern.McpSchema.ListPromptsResult prompts =
                    client.listPrompts(null);
            assertEquals(
                    List.of("greet"),
                    prompts.prompts().stream().map(p -> p.name()).toList(),
                    revision);

            assertEquals(List.of(), cursors, revision);

            // A server may refuse a cursor it never issued, with a JSON-RPC error: what matters
            // is that it gets it. Any other failure, such as a timeout, fails the test.
            cursors.clear();
            List<Runnable> pages =
                    List.of(
                            () -> client.listResources("next"),
                            () -> client.listResourceTemplates("next"),
                            () -> client.listPrompts("next"));
            for (Runnable page : pages) {
                try {
                    page.run();
                } catch (io.modelcontextprotocol.modern.McpException refused) {
                    // Refused, but sent.
                }
            }
            assertEquals(
                    List.of(
                            "resources/list:next",
                            "resources/templates/list:next",
                            "prompts/list:next"),
                    cursors,
                    revision);
        }
    }

    /**
     * Without the {@code resources} capability, the legacy client refuses to list resources and
     * resource templates without asking the server, with the error a {@code 2026-07-28} server
     * answers with. Prompts are asked for in both eras, and refused by a server without them, with
     * the same error (#1907).
     */
    @Test
    void listsNoResourcesFromAServerWithoutThem() throws Exception {
        McpServerAdapter served = new McpServerAdapter();
        McpServerAdapterTestCase.addEcho(served);
        List<String> methods = new CopyOnWriteArrayList<>();
        String target =
                serve(
                        new Filter(null, served) {
                            @Override
                            protected int beforeHandle(Request request, Response response) {
                                methods.add(method(request));
                                return CONTINUE;
                            }
                        },
                        served::stop,
                        served);

        McpClientAdapter legacy = explicit(target);
        legacy.start();
        methods.clear();
        assertEquals(
                notFound("resources/list"), refusal(() -> legacy.listResources(null)), "legacy");
        assertEquals(
                notFound("resources/templates/list"),
                refusal(() -> legacy.listResourceTemplates(null)),
                "legacy");
        assertEquals(
                notFound("resources/read"),
                refusal(() -> legacy.readResource("test://fixed")),
                "legacy");
        assertEquals(List.of(), methods);
        // Prompts have no such check: the server is asked, and refuses.
        assertEquals(
                McpSchema.ErrorCodes.METHOD_NOT_FOUND,
                refusal(() -> legacy.listPrompts(null)).code(),
                "legacy");
        assertEquals(List.of("prompts/list"), methods);

        McpClientAdapter modern = new McpClientAdapter(connector, target);
        modern.setRequestTimeout(WAIT);
        modern.setProtocolVersion(McpProtocol.MODERN_VERSION);
        closing.add(modern);
        modern.start();
        methods.clear();
        assertEquals(
                notFound("resources/list"), refusal(() -> modern.listResources(null)), "modern");
        assertEquals(
                notFound("resources/templates/list"),
                refusal(() -> modern.listResourceTemplates(null)),
                "modern");
        assertEquals(
                McpSchema.ErrorCodes.METHOD_NOT_FOUND,
                refusal(() -> modern.listPrompts(null)).code(),
                "modern");
        assertEquals(
                List.of("resources/list", "resources/templates/list", "prompts/list"), methods);
    }

    /**
     * The JSON-RPC error a legacy server answers with is thrown as an {@link
     * io.modelcontextprotocol.modern.McpException}, keeping its code, message and data, and the
     * legacy client's refusal of a tool request to a server without tools as the error a {@code
     * 2026-07-28} server answers with (#1907).
     */
    @Test
    void throwsTheErrorsOfALegacyServerAsModernOnes() throws Exception {
        var host = new McpLegacySessionHost(Duration.ofMillis(200), WAIT);
        McpAsyncServer sdk =
                McpServer.async(host)
                        .serverInfo("legacy", "1")
                        .capabilities(McpSchema.ServerCapabilities.builder().tools(true).build())
                        .requestTimeout(WAIT)
                        .tools(
                                McpServerFeatures.AsyncToolSpecification.builder()
                                        .tool(
                                                McpSchema.Tool.builder(
                                                                "fail", Map.of("type", "object"))
                                                        .build())
                                        .callHandler(
                                                (exchange, request) ->
                                                        Mono.error(
                                                                McpError.builder(-32050)
                                                                        .message("Refused")
                                                                        .data(
                                                                                Map.of(
                                                                                        "reason",
                                                                                        "test"))
                                                                        .build()))
                                        .build())
                        .build();
        String target = serve(host, () -> sdk.closeGracefully().onErrorComplete().block(WAIT));
        McpClientAdapter client = explicit(target);
        client.start();

        var failure =
                assertThrows(
                        io.modelcontextprotocol.modern.McpException.class,
                        () -> client.callTool("fail", Map.of()));
        assertEquals(-32050, failure.error().code());
        assertEquals("Refused", failure.error().message());
        assertEquals(Map.of("reason", "test"), failure.error().data());
        assertTrue(failure.getCause() instanceof McpError, String.valueOf(failure.getCause()));

        // The server has tools but no prompts: asked, it refuses.
        assertEquals(
                McpSchema.ErrorCodes.METHOD_NOT_FOUND,
                refusal(() -> client.getPrompt("greet", Map.of())).code());

        // A server without tools: the legacy client refuses without asking it.
        McpServerAdapter served = new McpServerAdapter();
        served.getPrompts().add(McpTestFeatures.prompt("greet", "greeting", "hello"));
        List<String> methods = new CopyOnWriteArrayList<>();
        McpClientAdapter toolless =
                explicit(
                        serve(
                                new Filter(null, served) {
                                    @Override
                                    protected int beforeHandle(Request request, Response response) {
                                        methods.add(method(request));
                                        return CONTINUE;
                                    }
                                },
                                served::stop,
                                served));
        toolless.start();
        methods.clear();
        assertEquals(notFound("tools/list"), refusal(() -> toolless.listTools(null)));
        var refused =
                assertThrows(
                        io.modelcontextprotocol.modern.McpException.class,
                        () -> toolless.callTool("echo", Map.of()));
        assertEquals(notFound("tools/call"), refused.error());
        assertTrue(
                refused.getCause() instanceof IllegalStateException,
                String.valueOf(refused.getCause()));
        assertEquals(List.of(), methods);
    }

    /** The error a {@code 2026-07-28} server answers a method it doesn't support with. */
    private static io.modelcontextprotocol.modern.JsonRpc.JSONRPCResponse.JSONRPCError notFound(
            String method) {
        return new io.modelcontextprotocol.modern.JsonRpc.JSONRPCResponse.JSONRPCError(
                McpSchema.ErrorCodes.METHOD_NOT_FOUND, "Method not found: " + method);
    }

    /** The JSON-RPC error a request fails with, thrown in either era as a modern exception. */
    private static io.modelcontextprotocol.modern.JsonRpc.JSONRPCResponse.JSONRPCError refusal(
            org.junit.jupiter.api.function.Executable request) {
        return assertThrows(io.modelcontextprotocol.modern.McpException.class, request).error();
    }

    /** The {@code method:cursor} of a list request carrying a cursor, read without consuming it. */
    private static List<String> cursor(Request request) {
        Map<String, Object> rpc = rpc(request);
        return rpc != null
                        && rpc.get("params") instanceof Map<?, ?> params
                        && params.get("cursor") != null
                ? List.of(rpc.get("method") + ":" + params.get("cursor"))
                : List.of();
    }

    /** A client set to {@link McpProtocol#VERSION}, keeping legacy sessions, not started. */
    private McpClientAdapter explicit(String target) {
        McpClientAdapter client = new McpClientAdapter(connector, target);
        client.setRequestTimeout(WAIT);
        client.setProtocolVersion(McpProtocol.VERSION);
        client.setLegacySessions(true);
        closing.add(client);
        return client;
    }

    /**
     * The revision reported follows the handshake made after an expired session, which may
     * negotiate another one.
     */
    @Test
    void reportsTheRevisionNegotiatedAfterTheSessionExpires() throws Exception {
        Legacy legacy = legacy();
        McpClientAdapter client =
                auto(
                        legacy.target,
                        adapter -> {
                            adapter.setLegacySessions(true);
                            adapter.setLegacyRetryOnExpiry(false);
                        });
        assertEquals(McpProtocol.VERSION, client.getNegotiatedVersion());

        legacy.host.negotiate = "2025-06-18";
        legacy.host.expire(legacy.host.sessions.keySet().iterator().next());
        assertThrows(RuntimeException.class, () -> client.callTool("echo", Map.of("text", "a")));
        assertEquals("echo:b", text(client.callTool("echo", Map.of("text", "b"))));

        assertEquals("2025-06-18", client.getNegotiatedVersion());
        assertEquals("2025-06-18", legacy.host.versions.getLast());
    }

    /**
     * An expired session is reported to the SDK client, which initializes again at once; the next
     * request uses the new session. Nothing reaches Reactor's dropped-error hook: the call's own
     * failure comes after the SDK client has failed it, and Reactor discards it without a log.
     */
    @Test
    void initializesAgainAfterTheSessionExpires() throws Exception {
        List<Throwable> dropped = recordDropped();
        try {
            Legacy legacy = legacy();
            McpClientAdapter client =
                    auto(
                            legacy.target,
                            adapter -> {
                                adapter.setLegacySessions(true);
                                adapter.setLegacyRetryOnExpiry(false);
                            });
            String first = legacy.host.sessions.keySet().iterator().next();

            legacy.host.expire(first);
            assertThrows(
                    RuntimeException.class, () -> client.callTool("echo", Map.of("text", "a")));

            assertEquals("echo:b", text(client.callTool("echo", Map.of("text", "b"))));
            assertEquals(2, legacy.host.methods.stream().filter("initialize"::equals).count());
            assertFalse(legacy.host.sessions.containsKey(first));
            assertEquals(1, legacy.host.sessions.size());
        } finally {
            Hooks.resetOnErrorDropped();
        }
        assertEquals(List.of(), dropped);
    }

    /**
     * Records what Reactor drops on a session expiry, until {@link Hooks#resetOnErrorDropped()}: a
     * failed handshake, or the failure of an exchange the SDK client has already failed (the call
     * that found the expiry, or the call aborted when its reply did).
     */
    private static List<Throwable> recordDropped() {
        List<Throwable> dropped = new CopyOnWriteArrayList<>();
        Hooks.onErrorDropped(
                error -> {
                    // Reactor's hook is global: only what an expiry may drop is recorded
                    for (Throwable cause = error; cause != null; cause = cause.getCause()) {
                        String message = String.valueOf(cause.getMessage());
                        if (message.contains("re-initializing")
                                || (message.startsWith("MCP session ")
                                        && message.endsWith(" expired"))
                                || message.equals("Request cancelled by client")) {
                            dropped.add(error);
                            return;
                        }
                    }
                });
        return dropped;
    }

    /**
     * The expired exchange frees its call slot before the SDK client hears of the expiry: with a
     * single slot, the handshake the client starts at once is admitted, not refused and dropped.
     */
    @Test
    void initializesAgainAfterTheSessionExpiresWithASingleCallSlot() throws Exception {
        List<Throwable> dropped = recordDropped();
        try {
            Legacy legacy = legacy();
            McpClientAdapter client =
                    auto(
                            legacy.target,
                            adapter -> {
                                adapter.setLegacySessions(true);
                                adapter.setLegacyRetryOnExpiry(false);
                                adapter.setMaxConcurrentCalls(1);
                            });
            String first = legacy.host.sessions.keySet().iterator().next();

            legacy.host.expire(first);
            assertThrows(
                    RuntimeException.class, () -> client.callTool("echo", Map.of("text", "a")));
            // The handshake starts with the expiry, before the next call
            long deadline = System.nanoTime() + WAIT.toNanos();
            while (legacy.host.sessions.isEmpty() && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertEquals(1, legacy.host.sessions.size(), "initialized again at once");

            assertEquals("echo:b", text(client.callTool("echo", Map.of("text", "b"))));
            assertEquals(2, legacy.host.methods.stream().filter("initialize"::equals).count());
        } finally {
            Hooks.resetOnErrorDropped();
        }
        assertEquals(List.of(), dropped);
    }

    /**
     * A reply to a server request that finds the session expired fails the call it answers and
     * frees that call's slot: with a single slot, the handshake the client starts at once is
     * admitted, not refused and dropped.
     */
    @Test
    void initializesAgainWhenAReplyFindsTheSessionExpiredWithASingleCallSlot() throws Exception {
        List<Throwable> dropped = recordDropped();
        try {
            AtomicBoolean forget = new AtomicBoolean(true);
            var forgotten = new AtomicReference<McpStreamableServerSession>();
            var abandoned = new CountDownLatch(1);
            Legacy legacy =
                    legacy(
                            restlet -> {
                                var host = (McpLegacySessionHost) restlet;
                                // Forgets the session, without ending its streams, before the
                                // first reply to a server request reaches it
                                Filter forgetting =
                                        new Filter() {
                                            @Override
                                            protected int beforeHandle(
                                                    Request request, Response response) {
                                                if (Method.POST.equals(request.getMethod())) {
                                                    try {
                                                        forget(request, host);
                                                    } catch (IOException e) {
                                                        response.setStatus(
                                                                Status.CLIENT_ERROR_BAD_REQUEST);
                                                        return STOP;
                                                    }
                                                }
                                                return CONTINUE;
                                            }

                                            private void forget(
                                                    Request request, McpLegacySessionHost host)
                                                    throws IOException {
                                                String text = request.getEntity().getText();
                                                request.setEntity(
                                                        new StringRepresentation(
                                                                text, MediaType.APPLICATION_JSON));
                                                if (text.contains("\"tools/call\"")) {
                                                    request.getDisconnectSignal()
                                                            .thenAccept(
                                                                    cause -> abandoned.countDown());
                                                }
                                                String id =
                                                        request.getHeaders()
                                                                .getFirstValue(
                                                                        McpProtocol.SESSION_HEADER,
                                                                        true);
                                                if (id != null
                                                        && !text.contains("\"method\"")
                                                        && forget.compareAndSet(true, false)) {
                                                    forgotten.set(host.sessions.remove(id));
                                                }
                                            }
                                        };
                                forgetting.setNext(host);
                                return forgetting;
                            });
            closing.add(
                    () -> {
                        McpStreamableServerSession session = forgotten.get();
                        if (session != null) {
                            session.closeGracefully().onErrorComplete().block(WAIT);
                        }
                    });
            McpClientAdapter client =
                    auto(
                            legacy.target,
                            adapter -> {
                                adapter.setLegacySessions(true);
                                adapter.setMaxConcurrentCalls(1);
                            });

            // The server asks for a ping during the call, and has forgotten the session when the
            // reply arrives: the call fails, its answer can no longer come
            assertThrows(RuntimeException.class, () -> client.callTool("ping", Map.of()));
            // Its exchange is aborted, rather than read until the server gives up on the reply
            assertTrue(abandoned.await(WAIT.toMillis() / 2, TimeUnit.MILLISECONDS), "aborted");
            // The handshake starts with the expiry, before the next call
            long deadline = System.nanoTime() + WAIT.toNanos();
            while (legacy.host.sessions.isEmpty() && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertEquals(1, legacy.host.sessions.size(), "initialized again at once");

            assertEquals("echo:b", text(client.callTool("echo", Map.of("text", "b"))));
            assertEquals(2, legacy.host.methods.stream().filter("initialize"::equals).count());
        } finally {
            Hooks.resetOnErrorDropped();
        }
        assertEquals(List.of(), dropped);
    }

    /**
     * A client notification that finds the session expired while a call holds the only slot fails
     * that call and frees its slot: the handshake the client starts at once is admitted, not
     * refused and dropped.
     */
    @Test
    @SuppressWarnings("deprecation")
    void initializesAgainWhenANotificationFindsTheSessionExpiredWithABusyCallSlot()
            throws Exception {
        List<Throwable> dropped = new CopyOnWriteArrayList<>();
        Hooks.onErrorDropped(
                error -> {
                    // Reactor's hook is global: only a failed handshake is recorded
                    if (String.valueOf(error.getCause()).contains("re-initializing")) {
                        dropped.add(error);
                    }
                });
        try {
            Legacy legacy = legacy();
            // Sees the exchange of the call that never answers, and its abort
            var abandoned = new CountDownLatch(1);
            // Well past the waits below: only the expiry, not the call's timeout, can meet them
            Duration limit = WAIT.multipliedBy(6);
            // The SDK client itself, since only it sends a roots change
            var transport =
                    new org.restlet.ext.mcp.internal.legacy.RestletMcpClientTransport(
                            connector,
                            legacy.target,
                            McpProtocol.DEFAULT_MAX_MESSAGE_BYTES,
                            1,
                            limit,
                            request -> {
                                if (request.getEntity() instanceof StringRepresentation entity
                                        && entity.getText().contains("\"hold\"")) {
                                    request.getDisconnectSignal()
                                            .thenAccept(cause -> abandoned.countDown());
                                }
                            },
                            List.of(McpProtocol.VERSION),
                            true,
                            null);
            var sdk =
                    io.modelcontextprotocol.client.McpClient.async(transport)
                            .requestTimeout(limit)
                            .initializationTimeout(limit)
                            .capabilities(
                                    McpSchema.ClientCapabilities.builder().roots(true).build())
                            .build();
            closing.add(() -> sdk.closeGracefully().onErrorComplete().block(WAIT));
            sdk.initialize().block(WAIT);
            String first = legacy.host.sessions.keySet().iterator().next();

            var call = new CompletableFuture<Throwable>();
            sdk.callTool(new McpSchema.CallToolRequest("hold", Map.of(), null))
                    .subscribe(result -> call.complete(null), call::complete);
            long deadline = System.nanoTime() + WAIT.toNanos();
            // Recorded once the server found the session the call was sent with
            while (!legacy.host.replies.containsKey("hold") && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertTrue(legacy.host.replies.containsKey("hold"), "call reached the server");
            // Forgets the session, without ending the call's stream, before the roots change
            McpStreamableServerSession forgotten = legacy.host.sessions.remove(first);
            closing.add(() -> forgotten.closeGracefully().onErrorComplete().block(WAIT));
            assertThrows(
                    RuntimeException.class, () -> sdk.rootsListChangedNotification().block(WAIT));

            // The handshake starts with the expiry, before the next call
            deadline = System.nanoTime() + WAIT.toNanos();
            while (legacy.host.sessions.isEmpty() && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertEquals(1, legacy.host.sessions.size(), "initialized again at once");
            // The call fails, its answer can no longer come, and the abort of its exchange is
            // requested, rather than its stream read until the server ends it
            assertNotNull(call.get(WAIT.toMillis(), TimeUnit.MILLISECONDS), "call failed");
            assertTrue(abandoned.await(WAIT.toMillis() / 2, TimeUnit.MILLISECONDS), "aborted");

            var echo =
                    sdk.callTool(new McpSchema.CallToolRequest("echo", Map.of("text", "b"), null))
                            .block(WAIT);
            assertEquals("echo:b", ((McpSchema.TextContent) echo.content().getFirst()).text());
            assertEquals(2, legacy.host.methods.stream().filter("initialize"::equals).count());
        } finally {
            Hooks.resetOnErrorDropped();
        }
        assertEquals(List.of(), dropped);
    }

    /**
     * A call that finds the session expired fails the other calls on that session, even one that
     * waits on its answer with no server request in flight, and frees their slots: they are aborted
     * at once, rather than read until the server ends their streams, and both slots serve the new
     * session.
     */
    @Test
    void initializesAgainWhenACallFindsTheSessionExpiredWithAnIdleCallBusy() throws Exception {
        List<Throwable> dropped = recordDropped();
        try {
            Legacy legacy = legacy();
            // The exchanges of the calls that never answer, in the order sent
            var holds = new CopyOnWriteArrayList<Request>();
            // Well past the waits below: only the expiry, not a call's timeout, can meet them
            Duration limit = WAIT.multipliedBy(6);
            var transport =
                    new org.restlet.ext.mcp.internal.legacy.RestletMcpClientTransport(
                            connector,
                            legacy.target,
                            McpProtocol.DEFAULT_MAX_MESSAGE_BYTES,
                            2,
                            limit,
                            request -> {
                                if (request.getEntity() instanceof StringRepresentation entity
                                        && entity.getText().contains("\"hold\"")) {
                                    holds.add(request);
                                }
                            },
                            List.of(McpProtocol.VERSION),
                            true,
                            null);
            var sdk =
                    io.modelcontextprotocol.client.McpClient.async(transport)
                            .requestTimeout(limit)
                            .initializationTimeout(limit)
                            .build();
            closing.add(() -> sdk.closeGracefully().onErrorComplete().block(WAIT));
            sdk.initialize().block(WAIT);
            String first = legacy.host.sessions.keySet().iterator().next();

            var idle = new CompletableFuture<Throwable>();
            sdk.callTool(new McpSchema.CallToolRequest("hold", Map.of(), null))
                    .subscribe(result -> idle.complete(null), idle::complete);
            long deadline = System.nanoTime() + WAIT.toNanos();
            // Recorded once the server found the session the call was sent with
            while (!legacy.host.replies.containsKey("hold") && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertTrue(legacy.host.replies.containsKey("hold"), "call reached the server");
            // Forgets the session without ending the idle call's stream, which stays open
            McpStreamableServerSession forgotten = legacy.host.sessions.remove(first);
            closing.add(() -> forgotten.closeGracefully().onErrorComplete().block(WAIT));
            assertThrows(
                    RuntimeException.class,
                    () ->
                            sdk.callTool(
                                            new McpSchema.CallToolRequest(
                                                    "echo", Map.of("text", "a"), null))
                                    .block(WAIT));

            // The idle call fails and its exchange is aborted at once, not at the request timeout
            assertNotNull(idle.get(WAIT.toMillis() / 2, TimeUnit.MILLISECONDS), "idle call failed");
            var aborted = new CompletableFuture<Object>();
            holds.getFirst().getDisconnectSignal().thenAccept(aborted::complete);
            aborted.get(WAIT.toMillis() / 2, TimeUnit.MILLISECONDS);
            // The handshake starts with the expiry, before the next call
            deadline = System.nanoTime() + WAIT.toNanos();
            while (legacy.host.sessions.isEmpty() && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertEquals(1, legacy.host.sessions.size(), "initialized again at once");

            // Both slots serve the new session while the idle call's stream would still be open: a
            // call that never answers takes one, and the next call the other
            sdk.callTool(new McpSchema.CallToolRequest("hold", Map.of(), null))
                    .subscribe(result -> {}, error -> {});
            deadline = System.nanoTime() + WAIT.toNanos();
            while (holds.size() < 2 && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertEquals(2, holds.size(), "second idle call sent");
            var echo =
                    sdk.callTool(new McpSchema.CallToolRequest("echo", Map.of("text", "b"), null))
                            .block(WAIT);
            assertEquals("echo:b", ((McpSchema.TextContent) echo.content().getFirst()).text());
            assertEquals(2, legacy.host.methods.stream().filter("initialize"::equals).count());
        } finally {
            Hooks.resetOnErrorDropped();
        }
        assertEquals(List.of(), dropped);
    }

    /** Auto is a known setting; an unknown revision is refused, and nothing is negotiated yet. */
    @Test
    void acceptsAutoAndOnlyKnownRevisions() {
        McpClientAdapter client = new McpClientAdapter(connector, "http://localhost:1/mcp");
        client.setProtocolVersion(McpProtocol.AUTO);
        assertEquals(McpProtocol.AUTO, client.getProtocolVersion());
        assertNull(client.getNegotiatedVersion());
        assertFalse(client.isLegacySessions());
        client.setLegacySessionId("before-start");
        assertEquals("before-start", client.getLegacySessionId());
        assertThrows(IllegalArgumentException.class, () -> client.setProtocolVersion("1999-01-01"));
    }

    private record Legacy(McpLegacySessionHost host, String target) {}

    /**
     * A sessionful 2025-11-25 server with an echo tool, an elicitation tool, a ping tool and a tool
     * that never answers.
     */
    private Legacy legacy() throws Exception {
        return legacy(UnaryOperator.identity());
    }

    /** A sessionful 2025-11-25 server, reached through what {@code front} puts before it. */
    private Legacy legacy(UnaryOperator<Restlet> front) throws Exception {
        var host = new McpLegacySessionHost(Duration.ofMillis(200), WAIT);
        McpAsyncServer sdk =
                McpServer.async(host)
                        .serverInfo("legacy", "1")
                        .capabilities(McpSchema.ServerCapabilities.builder().tools(true).build())
                        .requestTimeout(WAIT)
                        .tools(
                                McpServerFeatures.AsyncToolSpecification.builder()
                                        .tool(
                                                McpSchema.Tool.builder(
                                                                "echo", Map.of("type", "object"))
                                                        .build())
                                        .callHandler(
                                                (exchange, request) ->
                                                        Mono.just(
                                                                result(
                                                                        "echo:"
                                                                                + request.arguments()
                                                                                        .get(
                                                                                                "text"))))
                                        .build(),
                                McpServerFeatures.AsyncToolSpecification.builder()
                                        .tool(
                                                McpSchema.Tool.builder(
                                                                "ask", Map.of("type", "object"))
                                                        .build())
                                        .callHandler(McpDualEraClientTestCase::ask)
                                        .build(),
                                McpServerFeatures.AsyncToolSpecification.builder()
                                        .tool(
                                                McpSchema.Tool.builder(
                                                                "ping", Map.of("type", "object"))
                                                        .build())
                                        .callHandler(
                                                (exchange, request) ->
                                                        exchange.ping()
                                                                .map(pong -> result("answered"))
                                                                .onErrorResume(
                                                                        error ->
                                                                                Mono.just(
                                                                                        result(
                                                                                                refused(
                                                                                                                error)
                                                                                                        ? "refused"
                                                                                                        : "failed"))))
                                        .build(),
                                // Never answers: its call holds a slot until the stream ends
                                McpServerFeatures.AsyncToolSpecification.builder()
                                        .tool(
                                                McpSchema.Tool.builder(
                                                                "hold", Map.of("type", "object"))
                                                        .build())
                                        .callHandler((exchange, request) -> Mono.never())
                                        .build())
                        .build();
        String target =
                serve(front.apply(host), () -> sdk.closeGracefully().onErrorComplete().block(WAIT));
        return new Legacy(host, target);
    }

    /** Whether the client answered a server request as not found, rather than not at all. */
    private static boolean refused(Throwable error) {
        return error instanceof McpError mcp
                && mcp.getJsonRpcError() != null
                && mcp.getJsonRpcError().code() == McpSchema.ErrorCodes.METHOD_NOT_FOUND;
    }

    /** Asks the client for a region; any failure, such as no capability, is a refusal. */
    private static Mono<McpSchema.CallToolResult> ask(
            io.modelcontextprotocol.server.McpAsyncServerExchange exchange,
            McpSchema.CallToolRequest request) {
        return Mono.defer(
                        () ->
                                exchange.createElicitation(
                                        McpSchema.ElicitFormRequest.builder(
                                                        "Which region?", Map.of("type", "object"))
                                                .build()))
                .map(
                        answer ->
                                result(
                                        answer.action().name().toLowerCase(java.util.Locale.ROOT)
                                                + ":"
                                                + (answer.content() == null
                                                        ? "none"
                                                        : answer.content().get("region"))))
                .onErrorResume(error -> Mono.just(result("refused")));
    }

    /**
     * Starts an HTTP server for a Restlet, stopped after the test along with what else it needs.
     */
    private String serve(Restlet restlet, AutoCloseable stop, McpServerAdapter... adapters)
            throws Exception {
        for (McpServerAdapter adapter : adapters) {
            if (!adapter.isStarted()) {
                adapter.start();
            }
        }
        if (restlet instanceof McpServerAdapter adapter && !adapter.isStarted()) {
            adapter.start();
        }
        Server server = new Server(new Context(), Protocol.HTTP, 0, restlet);
        server.start();
        closing.add(stop);
        closing.add(server::stop);
        return "http://localhost:" + server.getActualPort() + "/mcp";
    }

    private McpClientAdapter adapter(String target) {
        McpClientAdapter client = new McpClientAdapter(connector, target);
        client.setRequestTimeout(WAIT);
        client.setProtocolVersion(McpProtocol.AUTO);
        closing.add(client);
        return client;
    }

    private McpClientAdapter auto(String target) {
        return auto(target, adapter -> {});
    }

    /** An auto client keeping legacy sessions. */
    private McpClientAdapter sessions(String target) {
        return auto(target, adapter -> adapter.setLegacySessions(true));
    }

    private McpClientAdapter auto(
            String target, java.util.function.Consumer<McpClientAdapter> set) {
        McpClientAdapter client = adapter(target);
        set.accept(client);
        client.start();
        return client;
    }

    private static McpSchema.CallToolResult result(String text) {
        return McpSchema.CallToolResult.builder().addTextContent(text).build();
    }

    private static String text(io.modelcontextprotocol.modern.McpSchema.CallToolResult result) {
        return ((io.modelcontextprotocol.modern.McpSchema.TextContent) result.content().getFirst())
                .text();
    }

    /**
     * A modern endpoint refusing 2026-07-28 with an unsupported version error naming other
     * revisions; other requests go to a 2025-11-25 server.
     */
    private static final class UnsupportedModern extends Restlet {
        private final int code;
        private final Object data;
        private final Restlet legacy;
        private int status = 400;
        private boolean events;

        private UnsupportedModern(List<String> supported, Restlet legacy) {
            this(
                    McpProtocol.UNSUPPORTED_PROTOCOL_VERSION,
                    Map.of("supported", supported, "requested", McpProtocol.MODERN_VERSION),
                    legacy);
        }

        /** Refuses modern requests with another error code, and its data, if any. */
        private UnsupportedModern(int code, Object data, Restlet legacy) {
            this.code = code;
            this.data = data;
            this.legacy = legacy;
        }

        /** Answers modern requests with an event stream, rather than JSON. */
        private UnsupportedModern events() {
            events = true;
            return this;
        }

        /** Refuses modern requests with this HTTP status, 400 by default. */
        private UnsupportedModern status(int value) {
            status = value;
            return this;
        }

        @Override
        public void handle(Request request, Response response) {
            if (!McpProtocol.MODERN_VERSION.equals(
                    request.getHeaders().getFirstValue(McpProtocol.VERSION_HEADER, true))) {
                legacy.handle(request, response);
                return;
            }
            try {
                Map<String, Object> rpc =
                        MAPPER.readValue(request.getEntity().getText(), new TypeRef<>() {});
                Map<String, Object> failure = new LinkedHashMap<>();
                failure.put("code", code);
                failure.put("message", "Refused MCP request");
                if (data != null) {
                    failure.put("data", data);
                }
                var error = Map.of("jsonrpc", "2.0", "id", rpc.get("id"), "error", failure);
                response.setStatus(Status.valueOf(status));
                String json = MAPPER.writeValueAsString(error);
                response.setEntity(
                        events
                                ? new StringRepresentation(
                                        "event: message\ndata: " + json + "\n\n",
                                        MediaType.TEXT_EVENT_STREAM)
                                : new StringRepresentation(json, MediaType.APPLICATION_JSON));
            } catch (IOException e) {
                response.setStatus(Status.SERVER_ERROR_INTERNAL, e);
            }
        }
    }
}
