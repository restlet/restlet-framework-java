/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.McpException;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.restlet.Client;
import reactor.core.publisher.Mono;

/**
 * The MCP Events extension (SEP-3415, {@code io.modelcontextprotocol/events}) of an {@link
 * McpServerAdapter}, from {@link McpServerAdapter#getEvents()}: {@code events/list}, {@code
 * events/poll}, {@code events/stream}, {@code events/subscribe} and {@code events/unsubscribe},
 * advertised in {@code server/discover}. The adapter owns the protocol: the envelope {@code
 * {eventId, name, timestamp, data, cursor}}, parameter checks, the {@code Mcp-Name} header, error
 * codes, stream heartbeats, gaps and termination, webhook endpoint verification and Standard
 * Webhooks signing. The application owns the events, through four SPIs:
 *
 * <ul>
 *   <li>an {@link McpEventSource}, telling what happened since a cursor; by default an {@link
 *       McpEventBuffer} fed by {@link #emit};
 *   <li>an {@link McpEventSubscriptionStore} keeping webhook subscriptions; in memory by default;
 *   <li>an {@link McpWebhookDelivery} scheduling delivery attempts; in-memory retries by default;
 *   <li>an {@link McpEventAuthorizer}, deciding per type, at subscribe time and again at delivery.
 * </ul>
 *
 * <p>A source with new events calls {@link #signal}, which wakes the streams and webhook
 * subscriptions of that type; they also check the source every {@link #setCheckInterval check
 * interval}. An {@code events/stream} is served apart from {@code subscriptions/listen}, which
 * coalesces and drops: it reads the source from its cursor only as fast as its client reads, so a
 * slow client holds it back and loses nothing. It doesn't count against {@link
 * McpServerAdapter#getMaxConcurrentCalls()} or the request timeout, but against {@link
 * #setMaxStreams}; it ends with its credential, through {@link McpRequestContext#setStreamExpiry}
 * and {@link McpRequestContext#setStreamCheck}, as a listen stream does.
 *
 * <p>Webhook subscriptions need an authenticated principal, {@link McpRequestContext#principal()}
 * by default. Callback URLs must be {@code https} and resolve to globally routable addresses,
 * checked when subscribing and again before every POST, unless their origin is in {@link
 * #getAllowedCallbackOrigins()}; redirects are never followed. A new endpoint is verified with a
 * challenge before its first delivery, unless {@link #setTrustedCallbacks} vouches for it.
 * Configure before the adapter starts; event types may change at any time through {@link #put},
 * {@link #replace} and {@link #remove}. Experimental.
 */
public final class McpEvents {
    /** The identifier of the extension. */
    public static final String EXTENSION_ID = "io.modelcontextprotocol/events";

    /**
     * The {@code subscriptions/listen} field asking for {@code notifications/events/list_changed}.
     */
    public static final String LIST_CHANGED_FIELD = "eventsListChanged";

    /** The {@code _meta} key carrying a stream's subscription identifier. */
    public static final String SUBSCRIPTION_ID_META = "io.modelcontextprotocol/subscriptionId";

    /** The header carrying a webhook subscription's identifier on each delivery. */
    public static final String SUBSCRIPTION_ID_HEADER = "X-MCP-Subscription-Id";

    private static final Logger LOGGER = Logger.getLogger(McpEvents.class.getName());

    private final List<McpEventType> types = new CopyOnWriteArrayList<>();
    private final McpEventBuffer buffer = new McpEventBuffer();
    private final Set<String> allowedCallbackOrigins = ConcurrentHashMap.newKeySet();
    private McpEventSource source = buffer;
    private McpEventSubscriptionStore subscriptions = McpEventSubscriptionStore.inMemory();
    private McpWebhookDelivery delivery;
    private McpEventAuthorizer authorizer;
    private Function<McpRequestContext, String> principalResolver =
            context -> context.principal().orElse(null);
    private BiPredicate<String, URI> trustedCallbacks;
    private boolean listChanged;
    private Duration pollInterval = Duration.ofSeconds(30);
    private int defaultPollEvents = 100;
    private int maxPollEvents = 1000;
    private Duration heartbeat = Duration.ofSeconds(30);
    private Duration minHeartbeat = Duration.ofSeconds(1);
    private Duration checkInterval = Duration.ofSeconds(5);
    private int maxStreams = 256;
    private Duration webhookTtl = Duration.ofHours(1);
    private Duration maxWebhookTtl = Duration.ofHours(24);
    private Duration minWebhookTtl = Duration.ofMinutes(1);
    private int maxSubscriptions = 1024;
    private Duration webhookTimeout = Duration.ofSeconds(5);
    private List<Duration> retryDelays =
            List.of(
                    Duration.ofSeconds(1),
                    Duration.ofSeconds(2),
                    Duration.ofSeconds(30),
                    Duration.ofMinutes(5));
    private Duration maxRetryWindow = Duration.ofMinutes(15);
    private Client webhookClient;
    private Clock clock = Clock.systemUTC();
    private volatile McpEventsRuntime runtime;
    private boolean configured;

    McpEvents() {}

    /**
     * The event types, in {@code events/list} order. Modifiable until the adapter starts; after
     * that, a read-only view: change them through {@link #put}, {@link #replace} and {@link
     * #remove}, which tell clients.
     *
     * @return The types.
     */
    public synchronized List<McpEventType> getTypes() {
        return configured ? java.util.Collections.unmodifiableList(types) : types;
    }

    /**
     * The event type of a name.
     *
     * @param name The event name.
     * @return The type, or empty.
     */
    public Optional<McpEventType> getType(String name) {
        for (McpEventType type : types) {
            if (type.name().equals(name)) {
                return Optional.of(type);
            }
        }
        return Optional.empty();
    }

    /**
     * Adds an event type, or changes one additively: new optional fields, a new description, more
     * delivery modes. Existing subscriptions go on; clients listening for list changes are told.
     *
     * @param type The type.
     */
    public void put(McpEventType type) {
        Objects.requireNonNull(type, "type");
        McpEventType previous = swap(type);
        if (previous == null || !previous.sameDescriptor(type)) {
            listChanged();
        }
    }

    /**
     * Changes an event type in place incompatibly, against SEP-3415's advice to publish a breaking
     * change under a new name: its streams and webhook subscriptions end with {@code Unsupported}
     * ({@code schema_changed}), so that clients subscribe again against the new descriptor, and
     * events buffered by {@link #emit} are dropped.
     *
     * @param type The new type, of an existing name.
     * @throws IllegalArgumentException If no type has that name.
     */
    public void replace(McpEventType type) {
        Objects.requireNonNull(type, "type");
        McpEventType previous = getType(type.name()).orElse(null);
        if (previous == null) {
            throw new IllegalArgumentException("No MCP event type " + type.name());
        }
        String feature =
                previous.inputSchema().equals(type.inputSchema()) ? "payloadSchema" : "inputSchema";
        swapReplacing(type, feature);
        buffer.clear(type.name());
        terminate(type.name(), null, McpEventErrors.schemaChanged(feature));
        listChanged();
    }

    /**
     * Removes an event type: its streams and webhook subscriptions end with {@code NotFound}.
     *
     * @param name The event name.
     * @return True if it was there.
     */
    public boolean remove(String name) {
        boolean removed = removeVersioned(name);
        if (removed) {
            buffer.clear(name);
            terminate(name, null, McpEventErrors.eventRemoved());
            listChanged();
        }
        return removed;
    }

    /**
     * A type as read with its generation, which each {@link #replace} or {@link #remove} of its
     * name moves on.
     */
    record Versioned(McpEventType type, long generation) {}

    /** The last replacement or removal of a name, with the error ending what it missed. */
    private record Replacement(long generation, McpException error) {}

    /** The last replacement of each replaced name, guarded by this. */
    private final Map<String, Replacement> replacements = new java.util.HashMap<>();

    /** A type and its generation, read together. */
    synchronized Versioned versioned(String name) {
        Replacement last = replacements.get(name);
        return new Versioned(getType(name).orElse(null), last == null ? 0 : last.generation());
    }

    /**
     * The error ending a subscription made at a generation of its type, if the type was replaced
     * since.
     *
     * @return The {@code schema_changed} error, or null.
     */
    synchronized McpException replacedSince(String name, long generation) {
        Replacement last = replacements.get(name);
        return last != null && last.generation() != generation ? last.error() : null;
    }

    private synchronized void swapReplacing(McpEventType type, String feature) {
        swap(type);
        nextGeneration(type.name(), McpEventErrors.schemaChanged(feature));
    }

    private synchronized boolean removeVersioned(String name) {
        boolean removed = types.removeIf(type -> type.name().equals(name));
        if (removed) {
            nextGeneration(name, McpEventErrors.eventRemoved());
        }
        return removed;
    }

    private void nextGeneration(String name, McpException error) {
        Replacement last = replacements.get(name);
        replacements.put(name, new Replacement(last == null ? 1 : last.generation() + 1, error));
    }

    private synchronized McpEventType swap(McpEventType type) {
        for (int i = 0; i < types.size(); i++) {
            if (types.get(i).name().equals(type.name())) {
                return types.set(i, type);
            }
        }
        types.add(type);
        return null;
    }

    private void listChanged() {
        McpEventsRuntime current = runtime;
        if (current != null && listChanged) {
            current.listChanged();
        }
    }

    /**
     * Publishes an event to the default {@link McpEventBuffer}, and wakes the readers of its type.
     *
     * @param name The event name.
     * @param event The event; given a random identifier when its own is null, and the current time
     *     when its timestamp is null.
     * @return The event as stored, with its cursor.
     * @throws IllegalStateException If the application set its own source.
     * @throws IllegalArgumentException If no type has that name.
     */
    public McpEvent emit(String name, McpEvent event) {
        McpEventBuffer target = emitBuffer(name);
        McpEvent stored = target.append(name, event);
        signal(name);
        return stored;
    }

    /**
     * Publishes an event made of its payload, with a random identifier and the current time.
     *
     * @param name The event name.
     * @param data The payload.
     * @return The event as stored.
     * @see #emit(String, McpEvent)
     */
    public McpEvent emit(String name, Map<String, ?> data) {
        McpEventBuffer target = emitBuffer(name);
        McpEvent stored = target.append(name, data);
        signal(name);
        return stored;
    }

    private McpEventBuffer emitBuffer(String name) {
        if (source != buffer) {
            throw new IllegalStateException(
                    "The MCP events come from the application's source; signal it instead");
        }
        if (getType(name).isEmpty()) {
            throw new IllegalArgumentException("No MCP event type " + name);
        }
        return buffer;
    }

    /**
     * Tells the readers of an event type that its source has new events: its open streams and
     * webhook subscriptions check the source at once, rather than at their next check interval.
     * Cheap, and safe to call from any thread at any time.
     *
     * @param name The event name.
     */
    public void signal(String name) {
        McpEventsRuntime current = runtime;
        if (current != null) {
            current.signal(name);
        }
    }

    /**
     * Ends the streams and webhook subscriptions of an event type, with a {@code terminated}
     * signal, such as when a principal's access is revoked. A poll gets the error from the source
     * or the authorizer instead.
     *
     * @param name The event name.
     * @param principal Only this principal's, or null for all.
     * @param error Why, typically {@link McpEventErrors#forbidden}.
     */
    public void terminate(String name, String principal, McpException error) {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(error, "error");
        McpEventsRuntime current = runtime;
        if (current != null) {
            current.terminate(name, principal, error);
        }
    }

    /**
     * Makes one attempt to deliver a webhook message: signs it with the subscription's secrets,
     * checks the callback address again, POSTs it without following redirects, and classifies the
     * answer. For an {@link McpWebhookDelivery} of the application.
     *
     * @param message The message.
     * @return The outcome; not retryable when the subscription is gone.
     * @throws IllegalStateException If the adapter isn't started.
     */
    public Mono<McpWebhookOutcome> attempt(McpWebhookMessage message) {
        return running().attempt(message);
    }

    /**
     * Reports that a webhook message is settled, delivered or given up, so that the subscription's
     * safe cursor moves past it. For an {@link McpWebhookDelivery} of the application.
     *
     * @param message The message.
     * @param outcome The last outcome.
     */
    public void settle(McpWebhookMessage message, McpWebhookOutcome outcome) {
        McpEventsRuntime current = runtime;
        if (current != null) {
            current.settle(message, outcome);
        }
    }

    /** The runtime while the adapter runs, or null. */
    McpEventsRuntime runtime() {
        return runtime;
    }

    private McpEventsRuntime running() {
        McpEventsRuntime current = runtime;
        if (current == null) {
            throw new IllegalStateException("The MCP server isn't started");
        }
        return current;
    }

    /**
     * Sets where events come from, instead of the default {@link McpEventBuffer}, which {@link
     * #emit} then can't feed.
     *
     * @param value The source.
     */
    public synchronized void setSource(McpEventSource value) {
        requireConfigurable();
        source = Objects.requireNonNull(value, "source");
    }

    public synchronized McpEventSource getSource() {
        return source;
    }

    /**
     * The default source, which {@link #emit} feeds.
     *
     * @return The buffer.
     */
    public McpEventBuffer getBuffer() {
        return buffer;
    }

    /**
     * Sets where webhook subscriptions are kept, instead of memory.
     *
     * @param value The store.
     */
    public synchronized void setSubscriptions(McpEventSubscriptionStore value) {
        requireConfigurable();
        subscriptions = Objects.requireNonNull(value, "subscriptions");
    }

    public synchronized McpEventSubscriptionStore getSubscriptions() {
        return subscriptions;
    }

    /**
     * Sets what schedules webhook delivery attempts, instead of the in-memory retries.
     *
     * @param value The delivery, or null for the default.
     */
    public synchronized void setDelivery(McpWebhookDelivery value) {
        requireConfigurable();
        delivery = value;
    }

    public synchronized McpWebhookDelivery getDelivery() {
        return delivery;
    }

    /**
     * Sets who may receive which events; everyone, by default.
     *
     * @param value The authorizer, or null.
     */
    public synchronized void setAuthorizer(McpEventAuthorizer value) {
        requireConfigurable();
        authorizer = value;
    }

    public synchronized McpEventAuthorizer getAuthorizer() {
        return authorizer;
    }

    /**
     * Sets how a request's principal is found, {@link McpRequestContext#principal()} by default:
     * the subject webhook subscriptions are keyed by and require.
     *
     * @param value The resolver, answering null for an unauthenticated request.
     */
    public synchronized void setPrincipalResolver(Function<McpRequestContext, String> value) {
        requireConfigurable();
        principalResolver = Objects.requireNonNull(value, "principalResolver");
    }

    public synchronized Function<McpRequestContext, String> getPrincipalResolver() {
        return principalResolver;
    }

    /**
     * The origins, such as {@code http://127.0.0.1:8080}, whose callback URLs need neither {@code
     * https} nor a globally routable address: for a local or test receiver. Modifiable until the
     * adapter starts.
     *
     * @return The origins, as {@code scheme://host[:port]}.
     */
    public Set<String> getAllowedCallbackOrigins() {
        return allowedCallbackOrigins;
    }

    /**
     * Sets which callback URLs are verified already, by an allowlist or out of band, so that no
     * challenge is sent to them before their first delivery.
     *
     * @param value Given the principal and the URL, true when verified; or null.
     */
    public synchronized void setTrustedCallbacks(BiPredicate<String, URI> value) {
        requireConfigurable();
        trustedCallbacks = value;
    }

    public synchronized BiPredicate<String, URI> getTrustedCallbacks() {
        return trustedCallbacks;
    }

    /**
     * Sets whether {@code notifications/events/list_changed} is sent on {@code
     * subscriptions/listen} streams asking for it with {@code eventsListChanged}, when {@link
     * #put}, {@link #replace} or {@link #remove} change the types; advertised as {@code
     * listChanged}. False by default.
     *
     * @param value True to send them.
     */
    public synchronized void setListChanged(boolean value) {
        requireConfigurable();
        listChanged = value;
    }

    public synchronized boolean isListChanged() {
        return listChanged;
    }

    /**
     * Sets how long a polling client is told to wait between polls, unless the source says
     * otherwise; 30 seconds by default.
     *
     * @param value The interval, not negative.
     */
    public synchronized void setPollInterval(Duration value) {
        requireConfigurable();
        pollInterval = nonNegative(value, "pollInterval");
    }

    public synchronized Duration getPollInterval() {
        return pollInterval;
    }

    /**
     * Sets how many events a poll returns at most, by default and whatever the client asks: 100 and
     * 1,000 by default.
     *
     * @param defaultValue The default, positive.
     * @param maxValue The maximum, at least the default.
     */
    public synchronized void setPollEvents(int defaultValue, int maxValue) {
        requireConfigurable();
        if (defaultValue <= 0 || maxValue < defaultValue) {
            throw new IllegalArgumentException("Poll event counts must be positive and ordered");
        }
        defaultPollEvents = defaultValue;
        maxPollEvents = maxValue;
    }

    public synchronized int getDefaultPollEvents() {
        return defaultPollEvents;
    }

    public synchronized int getMaxPollEvents() {
        return maxPollEvents;
    }

    /**
     * Sets the heartbeat interval of streams: the longest granted, and the one granted when the
     * client suggests none, 30 seconds by default; and the shortest granted, 1 second by default.
     *
     * @param value The longest and default interval.
     * @param min The shortest interval, positive, at most the longest.
     */
    public synchronized void setHeartbeat(Duration value, Duration min) {
        requireConfigurable();
        if (min.isZero() || min.isNegative() || value.compareTo(min) < 0) {
            throw new IllegalArgumentException("Heartbeat intervals must be positive and ordered");
        }
        heartbeat = value;
        minHeartbeat = min;
    }

    public synchronized Duration getHeartbeat() {
        return heartbeat;
    }

    public synchronized Duration getMinHeartbeat() {
        return minHeartbeat;
    }

    /**
     * Sets how often streams and webhook subscriptions check the source without a {@link #signal},
     * 5 seconds by default.
     *
     * @param value The interval, positive.
     */
    public synchronized void setCheckInterval(Duration value) {
        requireConfigurable();
        checkInterval = positive(value, "checkInterval");
    }

    public synchronized Duration getCheckInterval() {
        return checkInterval;
    }

    /**
     * Sets how many {@code events/stream} may be open at once, 256 by default; past it, one more is
     * refused with {@code ResourceExhausted}.
     *
     * @param value The number, positive.
     */
    public synchronized void setMaxStreams(int value) {
        requireConfigurable();
        if (value <= 0) {
            throw new IllegalArgumentException("maxStreams must be positive");
        }
        maxStreams = value;
    }

    public synchronized int getMaxStreams() {
        return maxStreams;
    }

    /**
     * Sets the lifetimes granted to webhook subscriptions: the default when the client suggests
     * none, 1 hour; the longest, 24 hours; and the shortest, 1 minute, which a shorter suggestion
     * is clamped up to. No expiry is granted only on a {@link McpEventSubscriptionStore#isDurable()
     * durable} store, to a client asking for it.
     *
     * @param value The default.
     * @param min The shortest, positive.
     * @param max The longest, at least the default.
     */
    public synchronized void setWebhookTtl(Duration value, Duration min, Duration max) {
        requireConfigurable();
        positive(min, "min");
        if (value.compareTo(min) < 0 || max.compareTo(value) < 0) {
            throw new IllegalArgumentException("Webhook lifetimes must be ordered");
        }
        webhookTtl = value;
        minWebhookTtl = min;
        maxWebhookTtl = max;
    }

    public synchronized Duration getWebhookTtl() {
        return webhookTtl;
    }

    public synchronized Duration getMinWebhookTtl() {
        return minWebhookTtl;
    }

    public synchronized Duration getMaxWebhookTtl() {
        return maxWebhookTtl;
    }

    /**
     * Sets how many webhook subscriptions this adapter delivers at once, 1,024 by default; past it,
     * a new one is refused with {@code ResourceExhausted}.
     *
     * @param value The number, positive.
     */
    public synchronized void setMaxSubscriptions(int value) {
        requireConfigurable();
        if (value <= 0) {
            throw new IllegalArgumentException("maxSubscriptions must be positive");
        }
        maxSubscriptions = value;
    }

    public synchronized int getMaxSubscriptions() {
        return maxSubscriptions;
    }

    /**
     * Sets how long a webhook POST, a delivery or a verification, may take before it fails as a
     * {@code timeout}; 5 seconds by default.
     *
     * @param value The time, positive.
     */
    public synchronized void setWebhookTimeout(Duration value) {
        requireConfigurable();
        webhookTimeout = positive(value, "webhookTimeout");
    }

    public synchronized Duration getWebhookTimeout() {
        return webhookTimeout;
    }

    /**
     * Sets the retries of the default delivery: the delay before each retry, and the window after
     * which a message is given up; 1, 2, 30 and 300 seconds, so 5 attempts, within 15 minutes, by
     * default.
     *
     * @param delays The delays, possibly none for a single attempt.
     * @param window The longest time from the first attempt to the last, positive.
     */
    public synchronized void setRetries(List<Duration> delays, Duration window) {
        requireConfigurable();
        for (Duration delay : delays) {
            positive(delay, "delay");
        }
        retryDelays = List.copyOf(delays);
        maxRetryWindow = positive(window, "window");
    }

    public synchronized List<Duration> getRetryDelays() {
        return retryDelays;
    }

    public synchronized Duration getMaxRetryWindow() {
        return maxRetryWindow;
    }

    /**
     * Sets the client connector POSTing webhooks, for HTTP and HTTPS, instead of one the adapter
     * starts. It must not follow redirects.
     *
     * @param value The client, or null.
     */
    public synchronized void setWebhookClient(Client value) {
        requireConfigurable();
        webhookClient = value;
    }

    public synchronized Client getWebhookClient() {
        return webhookClient;
    }

    synchronized void setClock(Clock value) {
        clock = value;
    }

    private void requireConfigurable() {
        if (configured) {
            throw new IllegalStateException("MCP events configuration is fixed after start");
        }
    }

    private static Duration positive(Duration value, String name) {
        if (value == null || value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        return value;
    }

    private static Duration nonNegative(Duration value, String name) {
        if (value == null || value.isNegative()) {
            throw new IllegalArgumentException(name + " must not be negative");
        }
        return value;
    }

    /** How many event streams the transports must make room for: the limit, and a margin. */
    synchronized int streamSlots() {
        return maxStreams + 16;
    }

    /** The extension settings advertised. */
    synchronized Map<String, Object> settings() {
        return listChanged ? Map.of("listChanged", true) : Map.of();
    }

    /** The subscription honoured on {@code subscriptions/listen}, or none. */
    synchronized List<McpSubscription> listenSubscriptions() {
        return listChanged ? List.of(McpSubscription.of(LIST_CHANGED_FIELD)) : List.of();
    }

    /** Fixes the configuration and starts serving, for the adapter starting. */
    synchronized List<McpMethod> start(McpServerAdapter adapter, McpJsonMapper mapper) {
        configured = true;
        McpEventsRuntime started =
                new McpEventsRuntime(
                        this,
                        adapter,
                        mapper,
                        new McpEventsRuntime.Settings(
                                source,
                                subscriptions,
                                delivery,
                                authorizer,
                                principalResolver,
                                Set.copyOf(allowedCallbackOrigins),
                                trustedCallbacks,
                                pollInterval,
                                defaultPollEvents,
                                maxPollEvents,
                                heartbeat,
                                minHeartbeat,
                                checkInterval,
                                maxStreams,
                                webhookTtl,
                                minWebhookTtl,
                                maxWebhookTtl,
                                maxSubscriptions,
                                webhookTimeout,
                                retryDelays,
                                maxRetryWindow,
                                webhookClient,
                                clock));
        started.start();
        runtime = started;
        return started.methods();
    }

    /** Ends the streams with their result and stops delivering, for the adapter stopping. */
    void stop() {
        McpEventsRuntime current;
        synchronized (this) {
            current = runtime;
            runtime = null;
        }
        if (current != null) {
            try {
                current.stop();
            } catch (RuntimeException e) {
                LOGGER.log(Level.WARNING, "Unable to stop the MCP events", e);
            }
        }
    }

    /** The types, as a snapshot. */
    List<McpEventType> snapshot() {
        return new ArrayList<>(types);
    }
}
