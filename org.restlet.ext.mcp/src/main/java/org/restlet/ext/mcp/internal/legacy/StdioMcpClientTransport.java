/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp.internal.legacy;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;
import java.io.IOException;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.restlet.ext.mcp.McpProtocol;
import org.restlet.ext.mcp.internal.McpLegacyEdge;
import org.restlet.ext.mcp.internal.McpMessages;
import org.restlet.ext.mcp.internal.McpStdioChannel;
import org.restlet.ext.mcp.internal.McpWorkers;
import reactor.core.publisher.Mono;

/**
 * Reads its frames from a stdio channel, whose reader it shares with the client that probed the
 * server before; finite outstanding IDs for admission only; the SDK owns correlation. An ID left
 * unanswered past the call timeout frees its slot, and its late reply is dropped. A request the
 * server sends is answered without reaching the SDK client: by the handler of the capability the
 * client declared, with an empty Reactor context since a request over stdio belongs to no call, or
 * else as not found.
 */
public final class StdioMcpClientTransport implements McpClientTransport, McpStdioChannel.Sink {
    private final McpJsonMapper mapper = McpJsonDefaults.getMapper();
    private final McpStdioChannel channel;
    private final boolean owned;
    private final List<String> versions;
    private final int maxMessageBytes;
    private final int maxPendingCalls;
    private final Duration timeout;
    private final McpLegacyAnswers answers;
    private volatile McpWorkers writers;
    private final Map<Object, Long> outstanding = new HashMap<>();
    private final Set<Object> expired = new HashSet<>();
    private volatile Function<Mono<McpSchema.JSONRPCMessage>, Mono<McpSchema.JSONRPCMessage>>
            incoming;
    private volatile Consumer<Throwable> exceptionHandler =
            error ->
                    Logger.getLogger(StdioMcpClientTransport.class.getName())
                            .log(Level.WARNING, "MCP STDIO failure", error);
    private volatile Throwable failure;
    private volatile boolean closed;

    /**
     * Over a stream it owns, offering {@link McpProtocol#VERSION} and accepting any of {@link
     * McpProtocol#LEGACY_VERSIONS}.
     */
    public StdioMcpClientTransport(
            org.restlet.util.StreamTransport stream,
            int maxMessageBytes,
            int maxPendingCalls,
            Duration timeout) {
        this(
                new McpStdioChannel(stream),
                true,
                McpProtocol.LEGACY_VERSIONS,
                maxMessageBytes,
                maxPendingCalls,
                timeout);
    }

    /**
     * @param channel The channel.
     * @param owned Whether closing the transport closes the channel, rather than detaching from it.
     * @param versions The revisions offered, newest first.
     * @param maxMessageBytes The largest message.
     * @param maxPendingCalls The most requests awaiting a response.
     * @param timeout The request timeout.
     */
    public StdioMcpClientTransport(
            McpStdioChannel channel,
            boolean owned,
            List<String> versions,
            int maxMessageBytes,
            int maxPendingCalls,
            Duration timeout) {
        this(
                channel,
                owned,
                versions,
                maxMessageBytes,
                maxPendingCalls,
                timeout,
                McpLegacyEdge.Answers.NONE);
    }

    /**
     * @param channel The channel.
     * @param owned Whether closing the transport closes the channel, rather than detaching from it.
     * @param versions The revisions offered, newest first.
     * @param maxMessageBytes The largest message.
     * @param maxPendingCalls The most requests awaiting a response.
     * @param timeout The request timeout.
     * @param answers What the client declared, and answers the server's requests with.
     */
    public StdioMcpClientTransport(
            McpStdioChannel channel,
            boolean owned,
            List<String> versions,
            int maxMessageBytes,
            int maxPendingCalls,
            Duration timeout,
            McpLegacyEdge.Answers answers) {
        this.channel = Objects.requireNonNull(channel, "channel");
        this.owned = owned;
        this.versions = List.copyOf(versions);
        if (maxMessageBytes <= 0
                || maxMessageBytes == Integer.MAX_VALUE
                || maxPendingCalls <= 0
                || timeout.isZero()
                || timeout.isNegative()) {
            throw new IllegalArgumentException(
                    "Positive finite MCP byte/call/time limits required");
        }
        this.maxMessageBytes = maxMessageBytes;
        this.maxPendingCalls = maxPendingCalls;
        this.timeout = timeout;
        this.answers = new McpLegacyAnswers(answers, timeout);
    }

    @Override
    public synchronized Mono<Void> connect(
            Function<Mono<McpSchema.JSONRPCMessage>, Mono<McpSchema.JSONRPCMessage>> handler) {
        if (closed || incoming != null) {
            return Mono.error(new IllegalStateException("MCP STDIO is single-use"));
        }
        try {
            channel.open(maxMessageBytes);
            writers = new McpWorkers(maxPendingCalls, timeout);
            incoming = Objects.requireNonNull(handler, "handler");
            channel.attach(this);
            return Mono.empty();
        } catch (IOException | RuntimeException e) {
            return Mono.error(e);
        }
    }

    @Override
    public void setExceptionHandler(Consumer<Throwable> handler) {
        exceptionHandler = Objects.requireNonNull(handler);
    }

    @Override
    public List<String> protocolVersions() {
        return versions.reversed(); // The SDK takes the last one as the newest.
    }

    @Override
    public Mono<Void> sendMessage(McpSchema.JSONRPCMessage message) {
        McpWorkers current = writers;
        if (current == null) {
            return Mono.error(new IOException("MCP STDIO is not connected"));
        }
        return current.submit(
                () -> {
                    if (closed || failure != null || incoming == null) {
                        throw new IOException("MCP STDIO is not connected", failure);
                    }
                    Object id = message instanceof McpSchema.JSONRPCRequest rpc ? rpc.id() : null;
                    if (id != null) {
                        admit(id);
                    }
                    try {
                        channel.write(this, McpMessages.encode(mapper, message, maxMessageBytes));
                    } catch (IOException | RuntimeException e) {
                        if (id != null) {
                            synchronized (outstanding) {
                                outstanding.remove(id);
                            }
                        }
                        throw e;
                    }
                },
                () -> {});
    }

    /**
     * Takes a pending slot for a request ID, first freeing the slots of IDs whose call timed out.
     * At most maxPendingCalls expired IDs are remembered to drop their late replies; beyond that,
     * the peer is considered unresponsive and sending fails.
     */
    private void admit(Object id) throws IOException {
        synchronized (outstanding) {
            long now = System.nanoTime();
            outstanding
                    .entrySet()
                    .removeIf(entry -> now - entry.getValue() >= 0 && expired.add(entry.getKey()));
            if (expired.size() > maxPendingCalls) {
                throw new IOException("MCP STDIO peer left too many calls unanswered");
            }
            if (outstanding.size() >= maxPendingCalls
                    || outstanding.containsKey(id)
                    || expired.contains(id)) {
                throw new IOException("MCP STDIO pending call limit or duplicate id");
            }
            outstanding.put(id, now + timeout.toNanos());
        }
    }

    /** Returns false for the late reply of an expired call, which the SDK no longer awaits. */
    private boolean correlate(McpSchema.JSONRPCResponse response) throws IOException {
        synchronized (outstanding) {
            if (outstanding.remove(response.id()) != null) {
                return true;
            }
            if (expired.remove(response.id())) {
                return false;
            }
        }
        throw new IOException("Unsolicited MCP STDIO response id");
    }

    /** Handles a frame of the channel, until the transport fails or closes. */
    @Override
    public void receive(byte[] bytes) {
        if (closed || failure != null) {
            return;
        }
        try {
            McpSchema.JSONRPCMessage message =
                    McpSchema.deserializeJsonRpcMessage(mapper, McpMessages.utf8(bytes));
            if (message instanceof McpSchema.JSONRPCRequest request) {
                answer(request);
            } else if (!(message instanceof McpSchema.JSONRPCResponse response)
                    || correlate(response)) {
                incoming.apply(Mono.just(message)).block(timeout);
            }
        } catch (IOException | RuntimeException e) {
            fail(e);
        }
    }

    @Override
    public void end(IOException cause) {
        fail(cause);
    }

    private void fail(Exception cause) {
        if (!closed && failure == null) {
            failure = cause;
            exceptionHandler.accept(cause);
        }
    }

    /** Answers a request from the server, or refuses it, off the reader thread. */
    private void answer(McpSchema.JSONRPCRequest request) {
        answers.answer(request)
                .flatMap(this::sendMessage)
                .subscribe(
                        null,
                        error ->
                                Logger.getLogger(StdioMcpClientTransport.class.getName())
                                        .log(Level.FINE, "MCP server request not answered", error));
    }

    @Override
    public <T> T unmarshalFrom(Object data, TypeRef<T> type) {
        return mapper.convertValue(data, type);
    }

    @Override
    public Mono<Void> closeGracefully() {
        return Mono.fromCallable(
                        () -> {
                            closed = true;
                            IOException error = null;
                            try {
                                if (owned) {
                                    channel.close(timeout);
                                } else {
                                    channel.detach(this);
                                }
                            } catch (IOException e) {
                                error = e;
                            }
                            try {
                                if (writers != null) {
                                    writers.close();
                                }
                            } catch (IOException e) {
                                if (error == null) {
                                    error = e;
                                } else {
                                    error.addSuppressed(e);
                                }
                            }
                            synchronized (outstanding) {
                                outstanding.clear();
                                expired.clear();
                            }
                            if (error != null) {
                                throw error;
                            }
                            return Boolean.TRUE;
                        })
                .then();
    }
}
