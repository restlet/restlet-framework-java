/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Where the webhook subscriptions of the MCP Events extension are kept, for {@link
 * McpEvents#setSubscriptions}. The default keeps them in memory, so that they are lost on restart
 * and clients subscribe again on their next refresh; a durable store keeps them across restarts,
 * which a subscription granted no expiry requires. Experimental.
 */
public interface McpEventSubscriptionStore {

    /**
     * A subscription by identifier, expired or not.
     *
     * @param id The identifier.
     * @return The subscription, or empty.
     */
    Mono<McpEventSubscription> get(String id);

    /**
     * Creates or replaces a subscription.
     *
     * @param subscription The subscription.
     * @return Completes once stored.
     */
    Mono<Void> put(McpEventSubscription subscription);

    /**
     * Removes a subscription.
     *
     * @param id The identifier.
     * @return True if it was there.
     */
    Mono<Boolean> delete(String id);

    /**
     * The subscriptions to an event, expired or not.
     *
     * @param name The event name.
     * @return The subscriptions.
     */
    Flux<McpEventSubscription> list(String name);

    /**
     * Whether the store keeps subscriptions across restarts, so that a client asking for a
     * subscription without expiry ({@code ttlMs: null}) may be granted one.
     *
     * @return False by default.
     */
    default boolean isDurable() {
        return false;
    }

    /**
     * A store keeping subscriptions in memory.
     *
     * @return The store.
     */
    static McpEventSubscriptionStore inMemory() {
        Map<String, McpEventSubscription> subscriptions = new ConcurrentHashMap<>();
        return new McpEventSubscriptionStore() {
            @Override
            public Mono<McpEventSubscription> get(String id) {
                return Mono.justOrEmpty(subscriptions.get(id));
            }

            @Override
            public Mono<Void> put(McpEventSubscription subscription) {
                return Mono.fromRunnable(() -> subscriptions.put(subscription.id(), subscription));
            }

            @Override
            public Mono<Boolean> delete(String id) {
                return Mono.fromSupplier(() -> subscriptions.remove(id) != null);
            }

            @Override
            public Flux<McpEventSubscription> list(String name) {
                return Flux.defer(
                        () ->
                                Flux.fromStream(
                                        subscriptions.values().stream()
                                                .filter(each -> each.name().equals(name))
                                                .toList()
                                                .stream()));
            }
        };
    }
}
