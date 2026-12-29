/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp.internal;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.JsonRpc;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.client.McpAsyncElicitationHandler;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.restlet.Request;
import org.restlet.data.Status;
import org.restlet.ext.mcp.McpLegacyHandshake;
import org.restlet.ext.mcp.McpLegacyRejection;
import org.restlet.ext.mcp.McpRequestContext;
import org.restlet.ext.mcp.internal.legacy.McpLegacyClient;
import org.restlet.ext.mcp.internal.legacy.McpLegacyServer;
import org.restlet.ext.mcp.internal.legacy.StdioMcpClientTransport;
import reactor.core.publisher.Mono;

/**
 * The one seam between the modern core of the MCP extension and the legacy edge in {@code
 * internal.legacy}, which translates the legacy revisions into the {@code 2026-07-28} model and
 * back: the server answers {@code 2025-11-25} only, the client accepts any of {@link
 * org.restlet.ext.mcp.McpProtocol#LEGACY_VERSIONS}. Nothing else references the legacy package, so
 * dropping legacy support means deleting that package and this interface.
 *
 * <p>The edge exposes little that 2026-07-28 deprecates or removes: no logging, no HTTP+SSE
 * transport, no listening {@code GET} stream or resumption, and no server-issued session. A client
 * may only send a legacy server's session id when its caller opts in, and only declares the roots,
 * sampling or elicitation capability its caller gives {@link Answers} for.
 */
public interface McpLegacyEdge {

    /** The modern core a legacy server edge translates requests into. */
    @FunctionalInterface
    interface Core {

        /**
         * Runs a {@code 2026-07-28} request through the interceptors and the modern server, keeping
         * only its final response.
         *
         * @param request The request, with the {@code _meta} the revision requires.
         * @param context The request context, naming the legacy revision.
         * @return The final response.
         */
        Mono<JsonRpc.JSONRPCResponse> call(
                JsonRpc.JSONRPCRequest request, McpRequestContext context);
    }

    /**
     * The reply to a legacy HTTP exchange.
     *
     * @param status The HTTP status.
     * @param body The JSON-RPC message to write, or null for none.
     */
    record Reply(Status status, Object body) {}

    /** The server edge, answering legacy clients from the modern core. */
    @FunctionalInterface
    interface Server {

        /**
         * Reads, decodes and answers one legacy exchange, in an admitted worker.
         *
         * @param request The request, whose headers the adapter already checked.
         * @param version The {@code MCP-Protocol-Version} header, or null.
         * @param context The request context.
         * @param decoded Given the id of the request once decoded, so that a failure the adapter
         *     answers past the edge, such as a timeout, still names it.
         * @return The reply.
         */
        Reply exchange(
                Request request,
                String version,
                McpRequestContext context,
                Consumer<Object> decoded);
    }

    /**
     * A started client of a legacy server, on the SDK's modern types: legacy results are converted
     * at the edge, a missing {@code resultType} meaning complete.
     */
    interface Client {

        /**
         * The revision the last {@code initialize} handshake negotiated, which may change when a
         * session expires and the client initializes again.
         *
         * @return The revision.
         */
        String negotiatedVersion();

        /**
         * The session id sent with each request, if any.
         *
         * @return The session id, or null.
         */
        String sessionId();

        /**
         * What the last {@code initialize} handshake negotiated, or the one resumed without it,
         * which may change when a session expires and the client initializes again.
         *
         * @return The handshake, or null while the client initializes again over HTTP.
         */
        McpLegacyHandshake handshake();

        Mono<McpSchema.ListToolsResult> listTools(String cursor);

        Mono<McpSchema.CallToolResult> callTool(McpSchema.CallToolRequest request);

        Mono<McpSchema.ListResourcesResult> listResources(String cursor);

        Mono<McpSchema.ListResourceTemplatesResult> listResourceTemplates(String cursor);

        Mono<McpSchema.ReadResourceResult> readResource(McpSchema.ReadResourceRequest request);

        Mono<McpSchema.ListPromptsResult> listPrompts(String cursor);

        Mono<McpSchema.GetPromptResult> getPrompt(McpSchema.GetPromptRequest request);

        /** Ends the client, and the session it opened, if any. */
        void close();
    }

    /**
     * What a legacy client declares in {@code initialize}, and what answers the matching requests a
     * server sends: {@code roots/list}, {@code sampling/createMessage} and {@code
     * elicitation/create}, in form or URL mode. A request for a capability not declared, or without
     * its handler, is refused. Over HTTP, a handler's {@link Mono} is subscribed with the Reactor
     * context of the call whose response stream carried the request; over stdio, where a request
     * belongs to no call, with an empty one. A {@code ping} gets an empty result.
     *
     * @param capabilities The capabilities declared: roots, sampling and elicitation only.
     * @param roots Answers {@code roots/list}, or null.
     * @param sampling Answers {@code sampling/createMessage}, or null.
     * @param form Answers a form {@code elicitation/create}, or null.
     * @param url Answers a URL {@code elicitation/create}, or null.
     * @param completed Gets the {@code elicitationId} of each {@code
     *     notifications/elicitation/complete}, once URL elicitation is declared, or null.
     */
    record Answers(
            McpSchema.ClientCapabilities capabilities,
            Supplier<Mono<McpSchema.ListRootsResult>> roots,
            Function<McpSchema.CreateMessageRequest, Mono<McpSchema.CreateMessageResult>> sampling,
            McpAsyncElicitationHandler<McpSchema.ElicitFormRequest> form,
            McpAsyncElicitationHandler<McpSchema.ElicitUrlRequest> url,
            Consumer<String> completed) {

        /** Declares nothing, and refuses every request but {@code ping}. */
        public static final Answers NONE =
                new Answers(McpSchema.ClientCapabilities.NONE, null, null, null, null, null);
    }

    /**
     * The options of a legacy HTTP client.
     *
     * @param client The borrowed, started connector, not following redirects.
     * @param target The endpoint URI.
     * @param maxMessageBytes The largest message.
     * @param maxConcurrentCalls The most exchanges at once.
     * @param timeout The request timeout.
     * @param customizer Customizes each request.
     * @param versions The revisions offered, newest first.
     * @param sessions Whether the session id a server returns on {@code initialize} is kept, sent
     *     and finally deleted.
     * @param sessionId A session id the caller owns, sent but never deleted, or null.
     * @param resumed What {@code initialize} negotiated on that session, which the client then
     *     resumes without initializing again, or null. Once the session expires, the client
     *     initializes again without it, keeping the session the server opens; neither is deleted.
     * @param answers What the client declares, and answers the server's requests with.
     * @param expiry Whether a failure other than a {@code 404}, to a message sent with a session
     *     id, reports that session expired, or null for none.
     * @param retry Whether a call whose request found the session the server opened expired is sent
     *     once more, on the session opened next.
     */
    record HttpOptions(
            org.restlet.Client client,
            String target,
            int maxMessageBytes,
            int maxConcurrentCalls,
            Duration timeout,
            Consumer<Request> customizer,
            List<String> versions,
            boolean sessions,
            String sessionId,
            McpLegacyHandshake resumed,
            Answers answers,
            Predicate<McpLegacyRejection> expiry,
            boolean retry) {}

    /**
     * Creates the server edge of an adapter.
     *
     * @param mapper The JSON mapper.
     * @param core The modern core.
     * @param maxMessageBytes The largest request or response message.
     * @param timeout The request timeout.
     * @return The server edge.
     */
    static Server server(McpJsonMapper mapper, Core core, int maxMessageBytes, Duration timeout) {
        return new McpLegacyServer(mapper, core, maxMessageBytes, timeout);
    }

    /**
     * Whether a legacy client's failed start proves the server isn't a legacy one: a JSON-RPC error
     * answering {@code initialize}, or a {@code 4xx} refusing the request itself, unlike another
     * {@code 4xx}, such as a {@code 401}, {@code 403}, {@code 407} or {@code 429}, a timeout or a
     * {@code 5xx}.
     *
     * @param failure The failure.
     * @return True if it does.
     */
    static boolean wrongEra(Throwable failure) {
        return McpLegacyClient.wrongEra(failure);
    }

    /**
     * Starts a legacy client over HTTP: an {@code initialize} handshake offering the options'
     * revisions.
     *
     * @param options The options.
     * @return The started client.
     */
    static Client http(HttpOptions options) {
        return McpLegacyClient.http(options);
    }

    /**
     * Starts a legacy client over a stdio channel, opening it with the client's message limit if
     * not yet open. The channel stays open when the client closes: the client detaches from it.
     *
     * @param channel The channel.
     * @param versions The revisions offered, newest first.
     * @param maxMessageBytes The largest message.
     * @param maxConcurrentCalls The most exchanges at once.
     * @param timeout The request timeout.
     * @param answers What the client declares, and answers the server's requests with.
     * @return The started client.
     */
    static Client stdio(
            McpStdioChannel channel,
            List<String> versions,
            int maxMessageBytes,
            int maxConcurrentCalls,
            Duration timeout,
            Answers answers) {
        try {
            channel.open(maxMessageBytes);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return McpLegacyClient.stdio(
                new StdioMcpClientTransport(
                        channel,
                        false,
                        versions,
                        maxMessageBytes,
                        maxConcurrentCalls,
                        timeout,
                        answers),
                answers,
                timeout);
    }
}
