/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp.internal.legacy;

import io.modelcontextprotocol.client.McpAsyncClient;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpError;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.restlet.ext.mcp.McpLegacyHandshake;
import org.restlet.ext.mcp.internal.McpHttpStatusException;
import org.restlet.ext.mcp.internal.McpLegacyEdge;
import reactor.core.publisher.Mono;

/**
 * The SDK's client of a legacy MCP server, on the modern types: requests are converted to the
 * legacy ones and results back, a missing {@code resultType} meaning complete. The handshake
 * declares the roots, sampling and elicitation capabilities its caller gives, none by default, and
 * the client never sets a logging level. The transport answers the requests those capabilities
 * allow, before they reach the SDK client: its own handlers, which the SDK requires for a declared
 * capability, are never called. Over HTTP, a call whose request found the session the server opened
 * expired, which the server then never processed, may be sent once more, on the session the SDK
 * client opens next.
 */
public final class McpLegacyClient implements McpLegacyEdge.Client {
    private static final Logger LOGGER = Logger.getLogger(McpLegacyClient.class.getName());

    private static final TypeRef<Map<String, Object>> MAP = new TypeRef<>() {};

    private static final Function<io.modelcontextprotocol.spec.McpSchema.ServerCapabilities, Object>
            TOOLS = io.modelcontextprotocol.spec.McpSchema.ServerCapabilities::tools;

    private static final Function<io.modelcontextprotocol.spec.McpSchema.ServerCapabilities, Object>
            RESOURCES = io.modelcontextprotocol.spec.McpSchema.ServerCapabilities::resources;

    private static final String UNREACHED = "The MCP transport answers the server's requests";

    private final McpJsonMapper mapper = McpJsonDefaults.getMapper();
    private final McpAsyncClient sdk;
    private final RestletMcpClientTransport http;
    private final Duration timeout;
    private final boolean retry;
    private volatile String negotiated;
    private final McpLegacyHandshake handshake;

    private McpLegacyClient(
            McpAsyncClient sdk,
            RestletMcpClientTransport http,
            Duration timeout,
            McpLegacyHandshake handshake,
            boolean retry) {
        this.sdk = sdk;
        this.http = http;
        this.timeout = timeout;
        this.retry = retry;
        this.negotiated = handshake.protocolVersion();
        this.handshake = handshake;
    }

    /**
     * Starts a client over HTTP.
     *
     * @param options The options.
     * @return The started client.
     */
    public static McpLegacyClient http(McpLegacyEdge.HttpOptions options) {
        var transport =
                new RestletMcpClientTransport(
                        options.client(),
                        options.target(),
                        options.maxMessageBytes(),
                        options.maxConcurrentCalls(),
                        options.timeout(),
                        options.customizer(),
                        options.versions(),
                        options.sessions(),
                        options.sessionId(),
                        options.resumed(),
                        options.answers(),
                        options.expiry());
        return start(
                transport,
                transport,
                options.versions(),
                options.answers(),
                options.timeout(),
                options.retry());
    }

    /**
     * Starts a client over stdio.
     *
     * @param transport The transport, offering the revisions accepted, and answering the requests
     *     the capabilities declared allow.
     * @param answers What the client declares, and the handlers.
     * @param timeout The request timeout.
     * @return The started client.
     */
    public static McpLegacyClient stdio(
            StdioMcpClientTransport transport, McpLegacyEdge.Answers answers, Duration timeout) {
        return start(transport, null, transport.protocolVersions(), answers, timeout, false);
    }

    /** Initializes the SDK client, closing the transport if that fails. */
    private static McpLegacyClient start(
            McpClientTransport transport,
            RestletMcpClientTransport http,
            List<String> versions,
            McpLegacyEdge.Answers answers,
            Duration timeout,
            boolean retry) {
        McpAsyncClient sdk = null;
        try {
            sdk =
                    declare(
                                    McpClient.async(transport)
                                            .requestTimeout(timeout)
                                            .initializationTimeout(timeout),
                                    answers)
                            .build();
            var initialized = sdk.initialize().block(timeout);
            if (initialized == null || !versions.contains(initialized.protocolVersion())) {
                throw new IllegalStateException("Peer did not negotiate the supported MCP version");
            }
            McpLegacyHandshake handshake = http == null ? null : http.getHandshake();
            return new McpLegacyClient(
                    sdk,
                    http,
                    timeout,
                    handshake != null ? handshake : handshake(initialized),
                    retry && http != null);
        } catch (RuntimeException e) {
            try {
                if (sdk != null) {
                    sdk.closeGracefully().block(timeout);
                } else {
                    transport.closeGracefully().block(timeout);
                }
            } catch (RuntimeException cleanup) {
                e.addSuppressed(cleanup);
            }
            throw e;
        }
    }

    /**
     * Declares the roots, sampling and elicitation capabilities given, on the legacy types. The SDK
     * client requires a handler for sampling and elicitation: the transport answers their requests
     * first, so the one given only fails. With URL elicitation declared, the {@code elicitationId}
     * of each {@code notifications/elicitation/complete} goes to the caller's consumer, if any.
     */
    private static McpClient.AsyncSpec declare(
            McpClient.AsyncSpec spec, McpLegacyEdge.Answers answers) {
        var declared = answers.capabilities();
        var elicitation = declared.elicitation();
        if (!declared.supportsRoots() && !declared.supportsSampling() && elicitation == null) {
            return spec;
        }
        spec.capabilities(
                new io.modelcontextprotocol.spec.McpSchema.ClientCapabilities(
                        null,
                        declared.supportsRoots()
                                ? new io.modelcontextprotocol.spec.McpSchema.ClientCapabilities
                                        .RootCapabilities(null)
                                : null,
                        declared.supportsSampling()
                                ? new io.modelcontextprotocol.spec.McpSchema.ClientCapabilities
                                        .Sampling()
                                : null,
                        elicitation == null
                                ? null
                                : new io.modelcontextprotocol.spec.McpSchema.ClientCapabilities
                                        .Elicitation(
                                        elicitation.form() == null
                                                ? null
                                                : new io.modelcontextprotocol.spec.McpSchema
                                                        .ClientCapabilities.Elicitation.Form(),
                                        elicitation.url() == null
                                                ? null
                                                : new io.modelcontextprotocol.spec.McpSchema
                                                        .ClientCapabilities.Elicitation.Url())));
        if (declared.supportsSampling()) {
            spec.sampling(request -> Mono.error(new IllegalStateException(UNREACHED)));
        }
        if (elicitation != null) {
            spec.elicitation(request -> Mono.error(new IllegalStateException(UNREACHED)));
            spec.urlElicitation(request -> Mono.error(new IllegalStateException(UNREACHED)));
        }
        Consumer<String> completed = answers.completed();
        if (declared.supportsElicitationUrl() && completed != null) {
            // On the thread reading the server's messages: the consumer returns at once
            spec.elicitationCompleteConsumer(
                    notification -> Mono.fromRunnable(() -> completed(completed, notification)));
        }
        return spec;
    }

    /**
     * Hands an {@code elicitationId} over, a failing consumer ending neither call nor stream. A
     * missing or blank one, which the SDK reads as blank and no URL elicitation was answered with,
     * is ignored.
     */
    private static void completed(
            Consumer<String> completed,
            io.modelcontextprotocol.spec.McpSchema.ElicitationCompleteNotification notification) {
        String id = notification == null ? null : notification.elicitationId();
        if (id == null || id.isBlank()) {
            return;
        }
        try {
            completed.accept(id);
        } catch (RuntimeException e) {
            LOGGER.log(Level.FINE, "MCP elicitation completion not handled", e);
        }
    }

    /** What the SDK client's handshake negotiated, on the modern types. */
    private static McpLegacyHandshake handshake(
            io.modelcontextprotocol.spec.McpSchema.InitializeResult initialized) {
        return RestletMcpClientTransport.handshake(
                McpJsonDefaults.getMapper(),
                initialized.protocolVersion(),
                initialized.capabilities(),
                initialized.serverInfo());
    }

    /**
     * What was negotiated last: a handshake after an expired session may change it. Over HTTP, none
     * while the client initializes again, as there is no session id then either.
     */
    @Override
    public McpLegacyHandshake handshake() {
        return http == null ? handshake : http.getHandshake();
    }

    /** The revision negotiated last: a handshake after an expired session may change it. */
    @Override
    public String negotiatedVersion() {
        String current = http == null ? null : http.getNegotiatedVersion();
        if (current != null) {
            negotiated = current;
        }
        return negotiated;
    }

    /**
     * Whether a failed start proves the server isn't a legacy one: a JSON-RPC error answering
     * {@code initialize}, or a {@code 4xx} refusing the request itself, as {@link
     * McpHttpStatusException#isUnsupportedRequest()} tells. Another {@code 4xx}, such as a {@code
     * 401}, {@code 403}, {@code 407} or {@code 429}, a timeout or a {@code 5xx} proves nothing.
     *
     * @param failure The failure.
     * @return True if it does.
     */
    public static boolean wrongEra(Throwable failure) {
        int depth = 0;
        for (Throwable cause = failure; cause != null && depth < 16; cause = cause.getCause()) {
            if (cause instanceof McpError
                    || (cause instanceof McpHttpStatusException status
                            && status.isUnsupportedRequest())) {
                return true;
            }
            depth++;
        }
        return false;
    }

    @Override
    public String sessionId() {
        return http == null ? null : http.getSessionId();
    }

    @Override
    public Mono<McpSchema.ListToolsResult> listTools(String cursor) {
        return retried(() -> sdk.listTools(cursor))
                .map(result -> modern(result, McpSchema.ListToolsResult.class))
                .onErrorMap(error -> modernError(error, "tools/list", TOOLS));
    }

    @Override
    public Mono<McpSchema.CallToolResult> callTool(McpSchema.CallToolRequest request) {
        return retried(
                        () ->
                                sdk.callTool(
                                        new io.modelcontextprotocol.spec.McpSchema.CallToolRequest(
                                                request.name(),
                                                request.arguments(),
                                                request.meta())))
                .map(result -> modern(result, McpSchema.CallToolResult.class))
                .onErrorMap(error -> modernError(error, "tools/call", TOOLS));
    }

    @Override
    public Mono<McpSchema.ListResourcesResult> listResources(String cursor) {
        return retried(() -> sdk.listResources(cursor))
                .map(result -> modern(result, McpSchema.ListResourcesResult.class))
                .onErrorMap(error -> modernError(error, "resources/list", RESOURCES));
    }

    @Override
    public Mono<McpSchema.ListResourceTemplatesResult> listResourceTemplates(String cursor) {
        return retried(() -> sdk.listResourceTemplates(cursor))
                .map(result -> modern(result, McpSchema.ListResourceTemplatesResult.class))
                .onErrorMap(error -> modernError(error, "resources/templates/list", RESOURCES));
    }

    @Override
    public Mono<McpSchema.ReadResourceResult> readResource(McpSchema.ReadResourceRequest request) {
        return retried(
                        () ->
                                sdk.readResource(
                                        new io.modelcontextprotocol.spec.McpSchema
                                                .ReadResourceRequest(
                                                request.uri(), request.meta())))
                .map(result -> modern(result, McpSchema.ReadResourceResult.class))
                .onErrorMap(error -> modernError(error, "resources/read", RESOURCES));
    }

    @Override
    public Mono<McpSchema.ListPromptsResult> listPrompts(String cursor) {
        return retried(() -> sdk.listPrompts(cursor))
                .map(result -> modern(result, McpSchema.ListPromptsResult.class))
                .onErrorMap(error -> modernError(error, "prompts/list", null));
    }

    @Override
    public Mono<McpSchema.GetPromptResult> getPrompt(McpSchema.GetPromptRequest request) {
        return retried(
                        () ->
                                sdk.getPrompt(
                                        new io.modelcontextprotocol.spec.McpSchema.GetPromptRequest(
                                                request.name(),
                                                request.arguments() == null
                                                        ? null
                                                        : Map.<String, Object>copyOf(
                                                                request.arguments()),
                                                request.meta())))
                .map(result -> modern(result, McpSchema.GetPromptResult.class))
                .onErrorMap(error -> modernError(error, "prompts/get", null));
    }

    /**
     * A failed request as a modern client sees it: the JSON-RPC error of a legacy server as an
     * {@link McpException} with its code, message and data, and the SDK client's refusal to send a
     * request the server declared no capability for as the error a {@code 2026-07-28} server
     * answers an unsupported method with. Other failures, such as a timeout, are kept.
     *
     * @param error The failure.
     * @param method The method of the request.
     * @param capability Reads the capability the SDK client requires from the server's, or null if
     *     it requires none.
     * @return The failure to throw.
     */
    private Throwable modernError(
            Throwable error,
            String method,
            Function<io.modelcontextprotocol.spec.McpSchema.ServerCapabilities, Object>
                    capability) {
        McpException modern;
        if (error instanceof McpError legacy) {
            // The legacy SDK requires the error, with its code and message, as the modern one does.
            var rpc = legacy.getJsonRpcError();
            modern = new McpException(rpc.code(), rpc.message(), json(rpc.data()));
        } else if (error instanceof IllegalStateException && undeclared(capability)) {
            modern =
                    new McpException(
                            McpSchema.ErrorCodes.METHOD_NOT_FOUND, "Method not found: " + method);
        } else {
            return error;
        }
        modern.initCause(error);
        return modern;
    }

    /** The data of an error as plain JSON values, free of legacy types if it can be. */
    private Object json(Object data) {
        try {
            return data == null ? null : mapper.convertValue(data, Object.class);
        } catch (RuntimeException notJson) {
            // Kept as is, as the SDK would send it.
            return data;
        }
    }

    /** Whether the server's last {@code initialize} declared no such capability. */
    private boolean undeclared(
            Function<io.modelcontextprotocol.spec.McpSchema.ServerCapabilities, Object>
                    capability) {
        var declared = capability == null ? null : sdk.getServerCapabilities();
        return declared != null && capability.apply(declared) == null;
    }

    /**
     * A call sent once more if its request found the session expired, which the server then never
     * processed: once the SDK client has started a new handshake, which the second attempt joins,
     * so that cancelling the call never aborts that handshake. At most once, and only when the
     * call's own request got the expiry answer, or was not sent yet when another one did: the other
     * calls on the expired session, which the server may have processed, fail. The SDK client fails
     * a call as soon as another one finds the session expired: if the server hasn't answered its
     * request yet, its answer is waited for, a short time, to tell.
     */
    private <T> Mono<T> retried(Supplier<Mono<T>> call) {
        if (!retry) {
            return untracked(call);
        }
        return Mono.defer(
                () -> {
                    var unprocessed = new RestletMcpClientTransport.Unprocessed();
                    var heard = http.heard();
                    // Found, but the SDK client is yet to hear of it: it may still fail this call
                    boolean expiring = !heard.isDone();
                    return call.get()
                            .contextWrite(
                                    context ->
                                            context.put(
                                                    RestletMcpClientTransport.UNPROCESSED,
                                                    unprocessed))
                            .onErrorResume(
                                    // Nothing to resend unless a session expired meanwhile
                                    failure ->
                                            unprocessed.found()
                                                    || expiring
                                                    || http.heard() != heard,
                                    failure -> resent(unprocessed, call, failure));
                });
    }

    /**
     * Sends again a call that failed around an expiry, once the SDK client has started its new
     * handshake, or fails it if the server may have processed it. The SDK client may have failed it
     * before the transport was given its request, which is then never sent.
     */
    private <T> Mono<T> resent(
            RestletMcpClientTransport.Unprocessed unprocessed,
            Supplier<Mono<T>> call,
            Throwable failure) {
        if (unprocessed.found()) {
            return Mono.fromFuture(unprocessed.ready(), true).then(untracked(call));
        }
        if (unprocessed.abandon()) {
            return Mono.fromFuture(http.heard(), true).then(untracked(call));
        }
        return Mono.fromFuture(unprocessed.ended(), true)
                .then(
                        Mono.defer(
                                () ->
                                        unprocessed.found()
                                                ? resent(unprocessed, call, failure)
                                                : Mono.error(failure)));
    }

    /** A call that is not sent again, nor taken for another one whose context it is made with. */
    private static <T> Mono<T> untracked(Supplier<Mono<T>> call) {
        return Mono.defer(call)
                .contextWrite(context -> context.delete(RestletMcpClientTransport.UNPROCESSED));
    }

    /** A legacy result on the modern types, complete since legacy results have no type. */
    private <T> T modern(Object result, Class<T> type) {
        Map<String, Object> fields = mapper.convertValue(result, MAP);
        fields.putIfAbsent("resultType", McpSchema.ResultType.COMPLETE);
        return mapper.convertValue(fields, type);
    }

    @Override
    public void close() {
        sdk.closeGracefully().block(timeout);
    }
}
