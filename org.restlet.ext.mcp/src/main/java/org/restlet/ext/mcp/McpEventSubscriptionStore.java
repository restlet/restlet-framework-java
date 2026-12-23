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
import java.util.Objects;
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
     * Saves the delivery position of a subscription and nothing else, so that a refresh stored
     * meanwhile, possibly by another replica, keeps its expiry and secret. Nothing is saved when
     * the subscription is gone. The default reads the subscription and stores it back with the
     * cursor, which is safe within one process only: a store shared by several replicas should
     * update the cursor alone.
     *
     * @param id The identifier.
     * @param cursor The delivery position.
     * @return Completes once stored.
     */
    default Mono<Void> updateCursor(String id, String cursor) {
        return get(id).filter(stored -> !Objects.equals(stored.cursor(), cursor))
                .flatMap(stored -> put(stored.withCursor(cursor)));
    }

    /**
     * Whether this process should deliver a subscription. It is asked before a webhook pump starts,
     * on a subscribe, a refresh or a recovery pass, and on each recovery pass (every minute) for
     * the subscriptions delivered here, even when {@link #get(String)} fails for them, whose pump
     * stops on false: messages already sent go on with their retries, and the replica that claims
     * the subscription next resumes from its saved cursor. A store shared by several replicas takes
     * or renews a delivery lease here, so that one replica delivers each subscription, and should
     * answer false once it can't be sure it still holds the lease, such as after losing its backend
     * for longer than the lease. An empty answer counts as false; an error keeps a running pump and
     * starts none. A new subscription is claimed before it is stored; when that claim says no, the
     * replica that claims it next delivers from its stored cursor, without the {@code maxAgeMs}
     * floor of the subscribe request and possibly telling a gap the subscribe response already
     * told.
     *
     * @param id The identifier.
     * @return True by default.
     */
    default Mono<Boolean> claim(String id) {
        return Mono.just(true);
    }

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
            public Mono<Void> updateCursor(String id, String cursor) {
                return Mono.fromRunnable(
                        () ->
                                subscriptions.computeIfPresent(
                                        id, (key, stored) -> stored.withCursor(cursor)));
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
