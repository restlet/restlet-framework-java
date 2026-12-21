/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp;

import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.modern.JsonRpc;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.HmacRequestStateCodec;
import io.modelcontextprotocol.modern.server.McpHeaders;
import io.modelcontextprotocol.modern.server.McpTransportResponse;
import io.modelcontextprotocol.modern.server.RequestStateCodec;
import io.modelcontextprotocol.modern.server.SubscriptionRestriction;
import io.modelcontextprotocol.modern.server.feature.McpAsyncPrompt;
import io.modelcontextprotocol.modern.server.feature.McpAsyncTool;
import io.modelcontextprotocol.modern.server.feature.McpChangeBroadcaster;
import io.modelcontextprotocol.modern.server.feature.ServerChange;
import java.io.IOException;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;
import java.util.logging.Level;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.ClientInfo;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.data.Status;
import org.restlet.engine.header.PreferenceReader;
import org.restlet.ext.mcp.internal.McpBindings;
import org.restlet.ext.mcp.internal.McpCallScopes;
import org.restlet.ext.mcp.internal.McpCapabilitySwitches;
import org.restlet.ext.mcp.internal.McpCoalescingFeed;
import org.restlet.ext.mcp.internal.McpExtensionFeatures;
import org.restlet.ext.mcp.internal.McpLegacyEdge;
import org.restlet.ext.mcp.internal.McpMessages;
import org.restlet.ext.mcp.internal.McpModernExchange;
import org.restlet.ext.mcp.internal.McpModernFeatures;
import org.restlet.ext.mcp.internal.McpRequestStates;
import org.restlet.ext.mcp.internal.McpTaskMethods;
import org.restlet.ext.mcp.internal.McpVersions;
import org.restlet.ext.mcp.internal.McpWorkers;
import org.restlet.representation.ByteArrayRepresentation;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/**
 * MCP server on an existing Restlet routing chain, over HTTP and STDIO, built on the MCP SDK's
 * {@code 2026-07-28} stateless server. Configure before start; feature collections are snapshotted
 * at start.
 *
 * <p>Registrations, tool filters and interceptors all use the SDK's modern types. Requests of
 * {@code 2025-11-25} clients are translated at a legacy edge into that model, so the same
 * registrations serve both eras and policy runs once. The edge exposes nothing 2026-07-28
 * deprecates or removes: it advertises only tools, resources and prompts, issues no session, opens
 * no {@code GET} stream and sends no request to the client; {@code ping} gets an empty result and
 * {@code logging/setLevel} is not found. A result requiring input fails for a legacy client.
 *
 * <p>The limits, {@link #setMaxMessageBytes(int) message size}, {@link #setMaxConcurrentCalls(int)
 * concurrent calls}, {@link #setRequestTimeout(Duration) request timeout} and {@link
 * #setMaxListenStreams(int) listen streams}, apply over HTTP and STDIO: a {@link StdioServerHelper}
 * serving the adapter reads them when it starts. Over HTTP, a request over the size limit is
 * refused with 413 (Request Entity Too Large); over STDIO, it is answered with an invalid request
 * error (-32600) and the session goes on. Over STDIO, the size limit also bounds every message
 * written: a response over it is replaced by an internal error (-32603), and a streamed message
 * over it ends its request with that error, so the limit must allow the largest result, such as one
 * embedding images or documents.
 */
public final class McpServerAdapter extends Restlet {
    /** How long stopping waits for listen streams to end with their result. */
    private static final Duration LISTEN_DRAIN = Duration.ofSeconds(2);

    private final List<McpAsyncTool> tools = new CopyOnWriteArrayList<>();
    private final List<McpResource> resources = new CopyOnWriteArrayList<>();
    private final List<McpResourceTemplate> resourceTemplates = new CopyOnWriteArrayList<>();
    private final List<McpAsyncPrompt> prompts = new CopyOnWriteArrayList<>();
    private final List<McpToolFilter> toolFilters = new CopyOnWriteArrayList<>();
    private final List<McpInterceptor> interceptors = new CopyOnWriteArrayList<>();
    private final List<McpMethod> methods = new CopyOnWriteArrayList<>();
    private final List<McpCallScope> callScopes = new CopyOnWriteArrayList<>();
    private final Map<String, Map<String, Object>> extensions = new ConcurrentHashMap<>();
    private McpTaskStore taskStore;
    private McpEvents events;

    /** The subscription fields honoured once started, with the extensions' own. */
    private volatile List<McpSubscription> honouredSubscriptions;

    private boolean resourceSubscriptions = true;
    private boolean listChanges = true;
    private volatile McpCapabilitySwitches runningSwitches = new McpCapabilitySwitches(true, true);
    private final McpCoalescingFeed changes = new McpCoalescingFeed(this::publishable);
    private final List<McpSubscription> subscriptions = new CopyOnWriteArrayList<>();
    private SubscriptionRestriction subscriptionRestriction;
    private McpJsonMapper jsonMapper = McpJsonDefaults.getMapper();
    private volatile McpJsonMapper runningMapper = jsonMapper;
    private byte[] requestStateKey;
    private RequestStateCodec requestStateCodec;
    private BiPredicate<io.modelcontextprotocol.modern.server.McpRequestContext, String>
            applicationRequestStates;
    private int maxListenStreams = McpProtocol.DEFAULT_MAX_LISTEN_STREAMS;
    private final Set<String> allowedOrigins = ConcurrentHashMap.newKeySet();
    private McpSchema.Implementation serverInfo =
            McpSchema.Implementation.builder("restlet", "3.0").build();
    private String instructions;
    private final Map<String, McpCacheHint> cacheHints = new HashMap<>();
    private int maxMessageBytes = McpProtocol.DEFAULT_MAX_MESSAGE_BYTES;
    private int maxConcurrentCalls = McpProtocol.DEFAULT_MAX_CONCURRENT_CALLS;
    private Duration requestTimeout = Duration.ofSeconds(30);
    private volatile io.modelcontextprotocol.modern.server.McpServer modernServer;
    private volatile McpModernExchange modernExchange;
    private volatile McpLegacyEdge.Server legacyEdge;
    private volatile McpWorkers listeners;
    private volatile McpWorkers eventStreams;
    private volatile McpWorkers workers;
    private volatile boolean accepting;
    private volatile Sinks.One<Boolean> stopping;
    private volatile List<McpInterceptor> runningInterceptors = List.of();
    private volatile Map<String, String> runningNameParams = Map.of();
    private volatile List<McpCallScope> runningScopes = List.of();
    private volatile Set<String> runningOrigins = Set.of();
    private boolean configured;

    public McpServerAdapter() {
        this(new Context());
    }

    public McpServerAdapter(Context context) {
        super(context);
    }

    /**
     * The tools, served to both eras. A tool's {@code input_required} results and streamed progress
     * reach {@code 2026-07-28} clients only: a legacy client gets an error instead of the former,
     * and only the final result. Experimental: the SDK's modern API is a preview.
     *
     * @return The tools, modifiable until the adapter starts.
     */
    public List<McpAsyncTool> getTools() {
        return tools;
    }

    /**
     * The resources, served to both eras; a URI may only be used once. Experimental.
     *
     * @return The resources, modifiable until the adapter starts.
     */
    public List<McpResource> getResources() {
        return resources;
    }

    /**
     * The resource templates, served to both eras; a URI template may only be used once.
     * Experimental.
     *
     * @return The resource templates, modifiable until the adapter starts.
     */
    public List<McpResourceTemplate> getResourceTemplates() {
        return resourceTemplates;
    }

    /**
     * The prompts, served to both eras; a name may only be used once. Experimental.
     *
     * @return The prompts, modifiable until the adapter starts.
     */
    public List<McpAsyncPrompt> getPrompts() {
        return prompts;
    }

    /**
     * The filters deciding which tools a request lists, in both eras.
     *
     * @return The filters, modifiable until the adapter starts.
     */
    public List<McpToolFilter> getToolFilters() {
        return toolFilters;
    }

    /**
     * The interceptors around every request, in both eras, on the SDK's modern types.
     *
     * @return The interceptors, modifiable until the adapter starts.
     */
    public List<McpInterceptor> getInterceptors() {
        return interceptors;
    }

    /**
     * The JSON-RPC methods MCP extensions add, such as {@code skills/list} or {@code tasks/get},
     * served to {@code 2026-07-28} clients only. A method MCP itself defines can't be registered,
     * nor can a method be registered twice. Experimental.
     *
     * @return The methods, modifiable until the adapter starts.
     */
    public List<McpMethod> getMethods() {
        return methods;
    }

    /**
     * The scopes binding application context around each blocking handler, the first outermost; see
     * {@link McpBlocking}. Experimental.
     *
     * @return The scopes, modifiable until the adapter starts.
     */
    public List<McpCallScope> getCallScopes() {
        return callScopes;
    }

    /**
     * The extensions advertised under {@code capabilities.extensions} in {@code server/discover},
     * with their settings, by id such as {@code io.modelcontextprotocol/skills}. Registering a
     * method doesn't advertise its extension, and an extension such as MCP Apps adds no method.
     * Experimental.
     *
     * @return The extensions, modifiable until the adapter starts.
     */
    public Map<String, Map<String, Object>> getExtensions() {
        return extensions;
    }

    /**
     * Serves the MCP Tasks extension on the application's tasks: {@code tasks/get}, {@code
     * tasks/update} and {@code tasks/cancel}, their {@code Mcp-Name} header being the {@code
     * taskId}, and {@link McpTask#EXTENSION_ID} advertised unless {@link #getExtensions()} already
     * gives its settings. Tools then may answer an {@link McpTaskResult} to the clients declaring
     * the extension. Experimental.
     *
     * @param value The tasks, or null to serve none.
     */
    public synchronized void setTaskStore(McpTaskStore value) {
        requireConfigurable();
        taskStore = value;
    }

    public synchronized McpTaskStore getTaskStore() {
        return taskStore;
    }

    /**
     * The MCP Events extension (SEP-3415) of this adapter, served once this method was called
     * before start: {@code events/list}, {@code events/poll}, {@code events/stream}, {@code
     * events/subscribe} and {@code events/unsubscribe}, and {@link McpEvents#EXTENSION_ID}
     * advertised in {@code server/discover} unless {@link #getExtensions()} already gives its
     * settings. Like the other extension methods, it is served to {@code 2026-07-28} clients only,
     * the revision SEP-3415 is defined for. Experimental.
     *
     * @return The events extension.
     */
    public synchronized McpEvents getEvents() {
        if (events == null) {
            requireConfigurable();
            events = new McpEvents();
        }
        return events;
    }

    /**
     * How many {@code events/stream} the transports must make room for: none without the events
     * extension.
     *
     * @return The number of slots.
     */
    synchronized int getEventStreamSlots() {
        return events == null ? 0 : events.streamSlots();
    }

    /**
     * Publishes changes to the MCP {@link McpProtocol#MODERN_VERSION} clients listening through
     * {@code subscriptions/listen}: tools, prompts and resources list changes, resource updates,
     * and the application's {@link McpNotification}s on the fields of {@link #getSubscriptions()}.
     * A change nobody listens to is dropped, as is a list change once {@link
     * #setListChanges(boolean) list changes} are off, or a resource update once {@link
     * #setResourceSubscriptions(boolean) resource subscriptions} are. A stream too slow to write
     * its changes keeps them pending, a later change replacing an equal one or a notification of
     * the same {@link McpNotification#key() key} in place; past {@value
     * org.restlet.ext.mcp.internal.McpCoalescingFeed#MAX_PENDING} pending, its oldest is dropped.
     * Broadcasting a notification whose field isn't one of {@link #getSubscriptions()}, whose scope
     * doesn't match the field's, or whose params the {@link #getJsonMapper() JSON mapper} can't
     * convert, throws an {@link IllegalArgumentException}. A notification larger than {@link
     * #getMaxMessageBytes()} is skipped on the streams, with a warning. Experimental.
     *
     * @return The change broadcaster, usable at any time.
     */
    public McpChangeBroadcaster getChanges() {
        return changes;
    }

    /**
     * Sets whether the adapter advertises resource subscriptions: {@code
     * capabilities.resources.subscribe} in {@code server/discover}, and {@code
     * notifications/resources/updated} on {@code subscriptions/listen} streams. It is {@code true}
     * by default, which suits an application broadcasting resource updates through {@link
     * #getChanges()}. An application never doing so should turn it off, so that no client waits for
     * updates that never come: {@code resources} is then advertised without {@code subscribe}, a
     * {@code subscriptions/listen} asking for resource updates is answered as for any field the
     * server doesn't honour, and a resource update broadcast through {@link #getChanges()} is
     * ignored, since no stream honours it. The legacy {@link McpProtocol#LEGACY_VERSIONS} edge
     * never serves {@code resources/subscribe}, and advertises none either way. Experimental.
     *
     * @param value True to serve resource subscriptions.
     */
    public synchronized void setResourceSubscriptions(boolean value) {
        requireConfigurable();
        resourceSubscriptions = value;
    }

    public synchronized boolean isResourceSubscriptions() {
        return resourceSubscriptions;
    }

    /**
     * Sets whether the adapter advertises tools, resources and prompts list changes: {@code
     * listChanged} on {@code capabilities.tools}, {@code capabilities.resources} and {@code
     * capabilities.prompts} in {@code server/discover}, and {@code toolsListChanged}, {@code
     * resourcesListChanged} and {@code promptsListChanged} on {@code subscriptions/listen} streams.
     * It is {@code true} by default, which suits an application broadcasting list changes through
     * {@link #getChanges()}. An application whose lists are fixed at start should turn it off, so
     * that no client keeps a stream open for list changes that never come: the capabilities are
     * then advertised without {@code listChanged}, a {@code subscriptions/listen} asking for list
     * changes is answered as for any field the server doesn't honour, its acknowledgment leaving
     * them out, and a list change broadcast through {@link #getChanges()} is ignored, as a resource
     * update is without {@link #setResourceSubscriptions(boolean) resource subscriptions}. The
     * legacy {@link McpProtocol#LEGACY_VERSIONS} edge advertises no list changes either way.
     * Experimental.
     *
     * @param value True to serve list changes.
     */
    public synchronized void setListChanges(boolean value) {
        requireConfigurable();
        listChanges = value;
    }

    public synchronized boolean isListChanges() {
        return listChanges;
    }

    /**
     * The change to broadcast: a notification with its params converted by the JSON mapper once, at
     * broadcast, so that the SDK converting them again per stream can't fail and silently drop it
     * after the feed counted it in flight, and the streams get the state as published. Refuses a
     * notification no subscription honours, with a scope its field doesn't have, or with params the
     * mapper can't convert.
     */
    private ServerChange publishable(ServerChange change) {
        if (!(change instanceof McpNotification notification)) {
            return change;
        }
        checkSubscription(notification);
        Map<String, Object> params;
        try {
            params =
                    runningMapper.convertValue(
                            notification.params(), new TypeRef<Map<String, Object>>() {});
        } catch (RuntimeException e) {
            throw new IllegalArgumentException(
                    "The params of the MCP notification "
                            + notification.method()
                            + " can't be converted to JSON",
                    e);
        }
        return new McpNotification(
                notification.method(),
                params,
                notification.field(),
                notification.scope(),
                notification.key(),
                notification.element());
    }

    /** Refuses a notification no subscription honours, or with a scope its field doesn't have. */
    private void checkSubscription(McpNotification notification) {
        List<McpSubscription> honoured = honouredSubscriptions;
        McpSubscription subscription =
                (honoured != null ? honoured : subscriptions)
                        .stream()
                                .filter(each -> each.field().equals(notification.field()))
                                .findFirst()
                                .orElseThrow(
                                        () ->
                                                new IllegalArgumentException(
                                                        "No MCP subscription has the field "
                                                                + notification.field()));
        if (subscription.scoped() != (notification.scope() != null)) {
            throw new IllegalArgumentException(
                    subscription.scoped()
                            ? "The MCP subscription field "
                                    + notification.field()
                                    + " is scoped: its notifications must be scoped"
                            : "The MCP subscription field "
                                    + notification.field()
                                    + " isn't scoped: its notifications must not be");
        }
    }

    /**
     * The subscription fields the application honours on {@code subscriptions/listen}, besides the
     * tools, prompts and resources changes, such as a Tasks extension's: the fields its {@link
     * McpNotification}s are sent on. A field MCP defines, or one honoured twice, is refused at
     * start. Experimental.
     *
     * @return The subscriptions, modifiable until the adapter starts.
     */
    public List<McpSubscription> getSubscriptions() {
        return subscriptions;
    }

    /**
     * Sets what each caller may receive on {@code subscriptions/listen}, of what the adapter
     * honours: the SDK narrows the honoured subscriptions to it. Experimental.
     *
     * @param value The restriction, or null for none.
     */
    public synchronized void setSubscriptionRestriction(SubscriptionRestriction value) {
        requireConfigurable();
        subscriptionRestriction = value;
    }

    public synchronized SubscriptionRestriction getSubscriptionRestriction() {
        return subscriptionRestriction;
    }

    public synchronized int getMaxListenStreams() {
        return maxListenStreams;
    }

    /**
     * Sets how many {@code subscriptions/listen} streams may be open at once, {@value
     * McpProtocol#DEFAULT_MAX_LISTEN_STREAMS} by default. Listen streams have no time limit and
     * don't count against {@link #getMaxConcurrentCalls()}; they end when the adapter stops, the
     * client goes away, or the credential that opened them expires or is revoked, as the
     * authorization step tells with {@link McpRequestContext#setStreamExpiry} and {@link
     * McpRequestContext#setStreamCheck}, and carry heartbeats.
     *
     * @param value The number of streams, positive.
     */
    public synchronized void setMaxListenStreams(int value) {
        requireConfigurable();
        if (value <= 0) {
            throw new IllegalArgumentException("maxListenStreams must be positive");
        }
        maxListenStreams = value;
    }

    /**
     * Sets the key of the default codec sealing the {@code requestState} of {@code input_required}
     * results, at least 32 bytes. Without it, each adapter generates its own random key, so a retry
     * must reach the instance that answered; instances behind a load balancer need the same key.
     * The default codec signs the state with HMAC-SHA256, without encrypting it, and binds it to
     * the request's {@link McpRequestBinding#identity identity}: its authenticated user, its
     * arguments and its extension method's name param, so it can't be replayed by another user or
     * for other arguments. It can't be set with {@link #setRequestStateCodec}.
     *
     * @param value The key, copied.
     */
    public synchronized void setRequestStateKey(byte[] value) {
        requireConfigurable();
        if (value == null || value.length < 32) {
            throw new IllegalArgumentException("requestStateKey must have at least 32 bytes");
        }
        if (requestStateCodec != null) {
            throw new IllegalStateException("A requestState codec is set: its key is its own");
        }
        requestStateKey = value.clone();
    }

    /**
     * Sets the codec sealing the {@code requestState} of {@code input_required} results instead of
     * the default HMAC one, such as an {@link McpAeadRequestStateCodec} that also keeps the state
     * confidential. A codec binds the state with {@link McpRequestBinding}, and the SDK context's
     * method and primitive name. It can't be set with {@link #setRequestStateKey}. Experimental.
     *
     * @param value The codec, or null for the default.
     */
    public synchronized void setRequestStateCodec(RequestStateCodec value) {
        requireConfigurable();
        if (value != null && requestStateKey != null) {
            throw new IllegalStateException("A requestState key is set for the default codec");
        }
        requestStateCodec = value;
    }

    public synchronized RequestStateCodec getRequestStateCodec() {
        return requestStateCodec;
    }

    /**
     * Sets which {@code requestState} values a retry carries were sealed by the application itself,
     * such as that of an {@code upload_required} result of the files extension, a result type the
     * application writes: the codec, from {@link #setRequestStateKey} or {@link
     * #setRequestStateCodec}, doesn't open them, and they reach the handler unchanged in {@code
     * params.requestState}, where the application must verify them as its own. The codec still
     * seals the state of {@code input_required} results and opens the states the predicate doesn't
     * claim, so a state neither accepts is refused. The predicate is given the SDK context, as a
     * codec is, so that it can claim states for the methods and primitives that use them only.
     *
     * <p>A claimed state skips the codec: neither its signature nor its expiry, user, arguments or
     * primitive is checked, and a handler can't tell it from a state the codec opened. The
     * application must therefore refuse a claimed state it can't verify as sealed by itself, and
     * the plain state a handler puts in its own {@code input_required} result must never satisfy
     * the predicate, or a client could send that state unsealed and bypass the codec. Experimental.
     *
     * @param value The predicate, or null to have the codec open every state.
     */
    public synchronized void setApplicationRequestStates(
            BiPredicate<io.modelcontextprotocol.modern.server.McpRequestContext, String> value) {
        requireConfigurable();
        applicationRequestStates = value;
    }

    /**
     * Returns which {@code requestState} values the application sealed itself. Experimental.
     *
     * @return The predicate, or null.
     */
    public synchronized BiPredicate<io.modelcontextprotocol.modern.server.McpRequestContext, String>
            getApplicationRequestStates() {
        return applicationRequestStates;
    }

    /** Allowed exact Origin header values. Requests with any other Origin are forbidden. */
    public Set<String> getAllowedOrigins() {
        return allowedOrigins;
    }

    /**
     * Sets the JSON mapper of the MCP messages, so that they share the application's settings, for
     * example a Jackson 3 {@code JsonMapper} wrapped in the SDK's {@code JacksonMcpJsonMapper}. The
     * SDK's default, Jackson 3 based, otherwise.
     *
     * @param value The mapper.
     */
    public synchronized void setJsonMapper(McpJsonMapper value) {
        requireConfigurable();
        jsonMapper = Objects.requireNonNull(value, "jsonMapper");
    }

    public synchronized McpJsonMapper getJsonMapper() {
        return jsonMapper;
    }

    public synchronized void setServerInfo(McpSchema.Implementation value) {
        requireConfigurable();
        serverInfo = Objects.requireNonNull(value, "serverInfo");
    }

    public synchronized McpSchema.Implementation getServerInfo() {
        return serverInfo;
    }

    public synchronized void setInstructions(String value) {
        requireConfigurable();
        instructions = value;
    }

    public synchronized String getInstructions() {
        return instructions;
    }

    /**
     * Sets how long {@code 2026-07-28} clients may reuse the results of a method, and whether a
     * shared cache may keep them: {@code server/discover} or a listing, as {@link
     * McpCacheHint#METHODS} names them. Without a hint, they must not reuse it. {@code tools/list}
     * stays {@link McpSchema.CacheScope#PRIVATE private} while {@link #getToolFilters() tool
     * filters} apply, since what it lists then depends on the request. A public hint on any of
     * these methods, {@code server/discover} included, is only right when no {@link
     * #getInterceptors() interceptor} changes the result per request. A {@code resources/read}
     * result carries the hint its handler builds it with, through {@link
     * McpSchema.ReadResourceResult.Builder#ttlMs(long)} and {@link
     * McpSchema.ReadResourceResult.Builder#cacheScope(McpSchema.CacheScope)}, none by default, and
     * the result of an {@link McpMethod} the hint of {@link McpJsonResult#withCacheHint}. These
     * hinted results answering a retry after {@code input_required} are never reused. Experimental.
     *
     * @param method The method.
     * @param value The hint, or null for none.
     * @throws IllegalArgumentException If the method isn't one of {@link McpCacheHint#METHODS}.
     */
    public synchronized void setCacheHint(String method, McpCacheHint value) {
        requireConfigurable();
        if (method == null || !McpCacheHint.METHODS.contains(method)) {
            throw new IllegalArgumentException("No cache hint for MCP method: " + method);
        }
        if (value == null) {
            cacheHints.remove(method);
        } else {
            cacheHints.put(method, value);
        }
    }

    /**
     * The hint set for the results of a method.
     *
     * @param method The method.
     * @return The hint, or null if none was set.
     */
    public synchronized McpCacheHint getCacheHint(String method) {
        return cacheHints.get(method);
    }

    public synchronized int getMaxMessageBytes() {
        return maxMessageBytes;
    }

    public synchronized void setMaxMessageBytes(int value) {
        requireConfigurable();
        if (value <= 0 || value == Integer.MAX_VALUE) {
            throw new IllegalArgumentException(
                    "maxMessageBytes must be positive and below Integer.MAX_VALUE");
        }
        maxMessageBytes = value;
    }

    public synchronized int getMaxConcurrentCalls() {
        return maxConcurrentCalls;
    }

    public synchronized void setMaxConcurrentCalls(int value) {
        requireConfigurable();
        if (value <= 0) {
            throw new IllegalArgumentException("maxConcurrentCalls must be positive");
        }
        maxConcurrentCalls = value;
    }

    public synchronized Duration getRequestTimeout() {
        return requestTimeout;
    }

    public synchronized void setRequestTimeout(Duration value) {
        requireConfigurable();
        if (value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException("requestTimeout must be positive");
        }
        requestTimeout = Duration.ofNanos(value.toNanos());
    }

    private void requireConfigurable() {
        if (configured) {
            throw new IllegalStateException("MCP server configuration is fixed after start");
        }
    }

    @Override
    public synchronized void start() throws Exception {
        if (isStarted()) {
            return;
        }
        requireConfigurable();
        // Built first: it rejects duplicate tool names before anything needs releasing.
        List<McpMethod> runningMethods = new java.util.ArrayList<>(methods);
        Map<String, Map<String, Object>> runningExtensions = new java.util.HashMap<>(extensions);
        if (taskStore != null) {
            runningMethods.addAll(McpTaskMethods.of(taskStore));
            runningExtensions.putIfAbsent(McpTask.EXTENSION_ID, Map.of());
        }
        List<McpSubscription> runningSubscriptions = new java.util.ArrayList<>(subscriptions);
        if (events != null) {
            runningExtensions.putIfAbsent(McpEvents.EXTENSION_ID, events.settings());
            runningSubscriptions.addAll(events.listenSubscriptions());
        }
        runningSubscriptions = List.copyOf(runningSubscriptions);
        honouredSubscriptions = runningSubscriptions;
        var switches = new McpCapabilitySwitches(resourceSubscriptions, listChanges);
        // The events methods are known before the server is built, and serve once it is.
        if (events != null) {
            runningMethods.addAll(events.start(this, jsonMapper));
        }
        runningMethods = List.copyOf(runningMethods);
        io.modelcontextprotocol.modern.server.McpServer modern;
        try {
            modern =
                    modernServer(
                            runningMethods,
                            Map.copyOf(runningExtensions),
                            switches,
                            runningSubscriptions);
        } catch (RuntimeException e) {
            if (events != null) {
                events.stop();
            }
            throw e;
        }
        runningSwitches = switches;
        runningNameParams = McpExtensionFeatures.nameParams(runningMethods);
        runningScopes = List.copyOf(callScopes);
        workers = new McpWorkers(maxConcurrentCalls, requestTimeout);
        listeners = new McpWorkers(maxListenStreams, null, requestTimeout);
        eventStreams = new McpWorkers(Math.max(1, getEventStreamSlots()), null, requestTimeout);
        stopping = Sinks.one();
        runningMapper = jsonMapper;
        modernServer = modern;
        modernExchange =
                new McpModernExchange(
                        modernServer,
                        jsonMapper,
                        workers,
                        listeners,
                        eventStreams,
                        requestTimeout,
                        maxMessageBytes,
                        runningNameParams,
                        runningScopes,
                        (message, context, terminal) -> invoke(0, message, context, terminal),
                        () -> stopping.asMono(),
                        runningSubscriptions);
        legacyEdge = McpLegacyEdge.server(jsonMapper, this::call, maxMessageBytes, requestTimeout);
        runningInterceptors = List.copyOf(interceptors);
        runningOrigins = Set.copyOf(allowedOrigins);
        configured = true;
        super.start();
        accepting = true;
    }

    /** Builds the SDK's modern server from the registrations. */
    private io.modelcontextprotocol.modern.server.McpServer modernServer(
            List<McpMethod> runningMethods,
            Map<String, Map<String, Object>> runningExtensions,
            McpCapabilitySwitches switches,
            List<McpSubscription> runningSubscriptions) {
        var builder =
                io.modelcontextprotocol.modern.server.McpServer.builder()
                        .serverInfo(serverInfo)
                        .instructions(instructions)
                        .jsonMapper(jsonMapper)
                        .features(
                                McpModernFeatures.of(
                                        new McpModernFeatures.Registrations(
                                                List.copyOf(tools),
                                                List.copyOf(resources),
                                                List.copyOf(resourceTemplates),
                                                List.copyOf(prompts),
                                                List.copyOf(toolFilters),
                                                taskStore != null,
                                                resourceSubscriptions,
                                                Map.copyOf(cacheHints))))
                        .features(McpExtensionFeatures.of(runningMethods, runningExtensions))
                        .features(McpExtensionFeatures.subscriptions(runningSubscriptions))
                        .subscriptions(changes);
        SubscriptionRestriction restriction = switches.restriction(subscriptionRestriction);
        if (restriction != null) {
            builder.restrictSubscriptions(restriction);
        }
        McpCacheHint discover = cacheHints.getOrDefault("server/discover", McpCacheHint.NONE);
        builder.discoverCache(discover.ttlMs(), discover.scope());
        RequestStateCodec codec = requestStateCodec;
        if (codec == null) {
            var hmac =
                    HmacRequestStateCodec.builder()
                            .principalExtractor(McpRequestBinding::identity)
                            .jsonMapper(jsonMapper);
            if (requestStateKey != null) {
                hmac.key(requestStateKey);
            }
            codec = hmac.build();
        }
        if (applicationRequestStates != null) {
            codec = new McpRequestStates(codec, applicationRequestStates);
        }
        return builder.requestStateCodec(codec).build();
    }

    @Override
    public synchronized void stop() throws Exception {
        if (!isStarted()) {
            return;
        }
        accepting = false;
        // Listen and event streams end with their result first; what remains is then cut short.
        modernServer.closeGracefully();
        if (events != null) {
            events.stop();
        }
        Duration drain = requestTimeout.compareTo(LISTEN_DRAIN) < 0 ? requestTimeout : LISTEN_DRAIN;
        try {
            listeners.awaitIdle(drain);
            eventStreams.awaitIdle(drain);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
        stopping.tryEmitValue(Boolean.TRUE);
        try {
            try {
                workers.close();
            } finally {
                try {
                    listeners.close();
                } finally {
                    eventStreams.close();
                }
            }
        } finally {
            super.stop();
        }
    }

    /**
     * Dispatches a {@code 2026-07-28} message through the interceptors to the SDK's modern server,
     * within the call limit and the request timeout, keeping only the final response. A request
     * needs the {@code _meta} the revision requires; another {@code _meta} version is answered with
     * {@code UnsupportedProtocolVersionError} (-32022) listing {@code 2026-07-28} only, since
     * {@code 2025-11-25} is served through {@link #handle} alone. Notifications return
     * Optional.empty.
     *
     * @param message The message.
     * @param context The request context.
     * @return The final response, empty for a notification.
     */
    public Optional<JsonRpc.JSONRPCResponse> dispatch(
            JsonRpc.JSONRPCMessage message, McpRequestContext context) {
        Objects.requireNonNull(message, "message");
        Objects.requireNonNull(context, "context");
        if (!accepting) {
            throw new IllegalStateException("MCP server is not accepting calls");
        }
        var completed =
                admit(
                        context,
                        () ->
                                invoke(0, message, context, this::terminal)
                                        .blockOptional(requestTimeout),
                        () -> {});
        return message instanceof JsonRpc.JSONRPCNotification ? Optional.empty() : completed;
    }

    /**
     * Runs work under one call permit and the request deadline, ending it early when the server
     * stops or the peer disconnects.
     */
    private <T> Optional<T> admit(
            McpRequestContext context, Callable<Optional<T>> work, Runnable cancel) {
        var result = new AtomicReference<Optional<T>>(Optional.empty());
        Mono<T> exchange =
                workers.submit(() -> result.set(work.call()), cancel)
                        .then(Mono.defer(() -> Mono.justOrEmpty(result.get())));
        Mono<T> stopped =
                stopping.asMono()
                        .flatMap(ignored -> Mono.<T>error(new IOException("MCP server stopped")));
        Mono<T> disconnected =
                context.transportRequest()
                        .map(
                                request ->
                                        McpMessages.disconnected(request)
                                                .flatMap(
                                                        cause ->
                                                                Mono.<T>error(
                                                                        new IOException(
                                                                                "MCP peer disconnected",
                                                                                cause))))
                        .orElseGet(Mono::never);
        return Mono.firstWithSignal(stopped, Mono.firstWithSignal(disconnected, exchange))
                .blockOptional(requestTimeout);
    }

    /**
     * Runs a modern request through the interceptors and the modern server, for the legacy edge.
     */
    private Mono<JsonRpc.JSONRPCResponse> call(
            JsonRpc.JSONRPCRequest request, McpRequestContext context) {
        return invoke(0, request, context, this::terminal);
    }

    /**
     * Runs the interceptors from {@code index}, then {@code terminal}, whose {@code
     * server/discover} result is narrowed to what the adapter serves before any interceptor sees
     * it.
     */
    private Mono<JsonRpc.JSONRPCResponse> invoke(
            int index,
            JsonRpc.JSONRPCMessage message,
            McpRequestContext context,
            McpInterceptor.Chain terminal) {
        if (index < runningInterceptors.size()) {
            return runningInterceptors
                    .get(index)
                    .intercept(
                            message,
                            context,
                            (next, nextContext) -> invoke(index + 1, next, nextContext, terminal));
        }
        McpCapabilitySwitches switches = runningSwitches;
        return terminal.proceed(message, context)
                .map(response -> switches.discovered(message, response, runningMapper));
    }

    /**
     * Dispatches a message without headers to the modern server, keeping only the final response of
     * a stream.
     */
    private Mono<JsonRpc.JSONRPCResponse> terminal(
            JsonRpc.JSONRPCMessage message, McpRequestContext context) {
        McpTransportContext sdkContext =
                McpTransportContext.create(
                        Map.of(
                                McpProtocol.CONTEXT_KEY,
                                context,
                                McpHeaders.TRANSPORT_CONTEXT_KEY,
                                McpHeaders.NOT_MIRRORED));
        if (message instanceof JsonRpc.JSONRPCRequest request) {
            return modernServer
                    .handleBlocking(
                            sdkContext
                                    .putAll(McpBindings.of(request, runningNameParams))
                                    .putAll(McpCallScopes.of(runningScopes)),
                            request)
                    .flatMap(
                            reply ->
                                    switch (reply) {
                                        case McpTransportResponse.Result result ->
                                                Mono.just(result.response());
                                        // Through dispatch, only 2026-07-28 is served: the SDK's
                                        // -32022 says so as it is.
                                        case McpTransportResponse.Error failure ->
                                                Mono.just(failure.response());
                                        case McpTransportResponse.Streaming streaming ->
                                                streaming
                                                        .messages()
                                                        .ofType(JsonRpc.JSONRPCResponse.class)
                                                        .last();
                                        default ->
                                                Mono.error(
                                                        new IOException(
                                                                "MCP request got no response"));
                                    });
        }
        if (message instanceof JsonRpc.JSONRPCNotification notification) {
            return modernServer.handleNotification(sdkContext, notification).then(Mono.empty());
        }
        return Mono.error(
                new IllegalArgumentException("Only MCP requests and notifications are accepted"));
    }

    @Override
    public void handle(Request request, Response response) {
        if (!accepting) {
            response.setStatus(Status.SERVER_ERROR_SERVICE_UNAVAILABLE);
            return;
        }
        if (!Method.POST.equals(request.getMethod())) {
            response.setStatus(Status.CLIENT_ERROR_METHOD_NOT_ALLOWED);
            response.getAllowedMethods().add(Method.POST);
            return;
        }
        String version = request.getHeaders().getFirstValue(McpProtocol.VERSION_HEADER, true);
        // A 2026-07-28 request goes to the modern server; it ignores a stale Mcp-Session-Id.
        boolean modern = McpProtocol.MODERN_VERSION.equals(version);
        // Neither era's: answered with the versions served, for the client to pick one.
        boolean unsupported = version != null && !modern && !McpProtocol.VERSION.equals(version);
        Status rejected = headerRejection(request, modern || unsupported);
        if (rejected == null && !acceptsJsonAndEventStream(request)) {
            rejected = Status.CLIENT_ERROR_NOT_ACCEPTABLE;
        }
        if (rejected == null) {
            rejected = entityRejection(request);
        }
        if (rejected != null) {
            response.setStatus(rejected);
            if (Status.CLIENT_ERROR_REQUEST_ENTITY_TOO_LARGE.equals(rejected)) {
                response.setEntity((org.restlet.representation.Representation) null);
            }
            return;
        }
        if (modern) {
            modernExchange.handle(request, response);
            return;
        }
        var context =
                new McpRequestContext(
                        request, response, version == null ? McpProtocol.VERSION : version);
        // The id of the request once decoded, for a failure past the edge to answer.
        var decoded = new AtomicReference<>();
        McpLegacyEdge.Reply reply;
        try {
            reply =
                    admit(
                                    context,
                                    () ->
                                            Optional.of(
                                                    unsupported
                                                            ? unsupportedVersion(request, version)
                                                            : legacyEdge.exchange(
                                                                    request,
                                                                    version,
                                                                    context,
                                                                    decoded::set)),
                                    () -> request.getEntity().release())
                            .orElseThrow(() -> new IllegalStateException("MCP exchange ended"));
        } catch (RuntimeException e) {
            getLogger().log(Level.WARNING, "MCP exchange failed", e);
            reply =
                    new McpLegacyEdge.Reply(
                            Status.SERVER_ERROR_SERVICE_UNAVAILABLE,
                            McpMessages.error(decoded.get(), -32603, "MCP exchange unavailable"));
        }
        response.setStatus(reply.status());
        if (reply.body() != null) {
            write(response, reply.body());
        }
    }

    /**
     * Checks the headers: one Origin and one version at most, an allowed Origin, and for a
     * 2025-11-25 request no session.
     *
     * @param sessionless Whether the request is not a 2025-11-25 one, so a session doesn't matter.
     * @return The status refusing the request, or null.
     */
    private Status headerRejection(Request request, boolean sessionless) {
        if (request.getHeaders().getValuesArray("Origin", true).length > 1
                || request.getHeaders().getValuesArray(McpProtocol.VERSION_HEADER, true).length
                        > 1) {
            return Status.CLIENT_ERROR_BAD_REQUEST;
        }
        String origin = request.getHeaders().getFirstValue("Origin", true);
        if (origin != null && !runningOrigins.contains(origin)) {
            return Status.CLIENT_ERROR_FORBIDDEN;
        }
        if (!sessionless
                && request.getHeaders().getFirstValue(McpProtocol.SESSION_HEADER, true) != null) {
            return Status.CLIENT_ERROR_BAD_REQUEST;
        }
        return null;
    }

    /**
     * Answers a request whose {@code MCP-Protocol-Version} the adapter doesn't serve, newer, older
     * or malformed: {@code UnsupportedProtocolVersionError} (-32022) with the versions it serves
     * and the one requested, as a 2026-07-28 server answers an unsupported version, under the
     * request's id when its body has one.
     */
    private McpLegacyEdge.Reply unsupportedVersion(Request request, String version) {
        Object id = null;
        try (var input = request.getEntity().getStream()) {
            Map<String, Object> envelope =
                    runningMapper.readValue(
                            McpMessages.utf8(McpMessages.read(input, maxMessageBytes)),
                            new TypeRef<Map<String, Object>>() {});
            if (envelope != null
                    && (envelope.get("id") instanceof String
                            || envelope.get("id") instanceof Number)) {
                id = envelope.get("id");
            }
        } catch (McpMessages.MessageLimitException e) {
            return new McpLegacyEdge.Reply(Status.CLIENT_ERROR_REQUEST_ENTITY_TOO_LARGE, null);
        } catch (IOException | RuntimeException e) {
            // Not a JSON-RPC object: still answered, without an id.
            getLogger().log(Level.FINE, "Unreadable MCP request of an unsupported version", e);
        }
        Map<String, Object> reply =
                McpMessages.error(
                        id, McpProtocol.UNSUPPORTED_PROTOCOL_VERSION, McpVersions.MESSAGE);
        reply.put(
                "error",
                Map.of(
                        "code",
                        McpProtocol.UNSUPPORTED_PROTOCOL_VERSION,
                        "message",
                        McpVersions.MESSAGE,
                        "data",
                        Map.of(
                                "supported",
                                McpVersions.SERVED,
                                "requested",
                                McpVersions.requested(version))));
        return new McpLegacyEdge.Reply(Status.CLIENT_ERROR_BAD_REQUEST, reply);
    }

    /** Whether the request accepts both JSON and an event stream, as MCP requires. */
    private static boolean acceptsJsonAndEventStream(Request request) {
        ClientInfo accepted = request.getClientInfo();
        String accept = request.getHeaders().getValues("Accept");
        if (accept != null) {
            accepted = new ClientInfo();
            PreferenceReader.addMediaTypes(accept, accepted);
        }
        return accepts(accepted, MediaType.APPLICATION_JSON)
                && accepts(accepted, MediaType.TEXT_EVENT_STREAM);
    }

    private static boolean accepts(ClientInfo accepted, MediaType type) {
        return accepted.getAcceptedMediaTypes().stream()
                .anyMatch(p -> p.getQuality() > 0 && type.isCompatible(p.getMetadata()));
    }

    /**
     * Checks the request entity: JSON, within the message size.
     *
     * @return The status refusing the request, or null.
     */
    private Status entityRejection(Request request) {
        if (request.getEntity() == null
                || request.getEntity().getMediaType() == null
                || !MediaType.APPLICATION_JSON.isCompatible(request.getEntity().getMediaType())) {
            return Status.CLIENT_ERROR_UNSUPPORTED_MEDIA_TYPE;
        }
        if (request.getEntity().getSize() > maxMessageBytes) {
            return Status.CLIENT_ERROR_REQUEST_ENTITY_TOO_LARGE;
        }
        return null;
    }

    private void write(Response response, Object message) {
        try {
            byte[] bytes = McpMessages.encode(runningMapper, message, maxMessageBytes);
            response.setEntity(new ByteArrayRepresentation(bytes, MediaType.APPLICATION_JSON));
        } catch (IOException e) {
            getLogger().log(Level.WARNING, "Unable to encode MCP response", e);
            response.setStatus(Status.SERVER_ERROR_INTERNAL);
            response.setEntity((org.restlet.representation.Representation) null);
        }
    }
}
