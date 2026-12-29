/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.engine.netty;

import io.netty.resolver.AddressResolver;
import io.netty.resolver.AddressResolverGroup;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.Promise;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import org.restlet.engine.connector.AddressFilters;
import org.restlet.engine.connector.AddressRefusedException;

/**
 * Resolves addresses with another resolver group, then fails the resolution of an address that an
 * address filter refuses, so that the connection is not opened. As the connection is made to the
 * address checked, a host name resolving to another address later (DNS rebinding) can't get around
 * the filter.
 *
 * <p>The resolvers are not cached: each one wraps the cached resolver of the other group for the
 * same executor, and closing it doesn't close that one, so that a group can be made per connection
 * without leaking resolvers.
 *
 * <p>It is public so that the other Netty clients of the framework, such as the WebSocket client of
 * the WebSocket extension, apply the same filter; it is not meant for applications.
 *
 * @param <T> The type of the resolved addresses.
 */
@SuppressWarnings("exports")
public final class FilteringResolverGroup<T extends SocketAddress> extends AddressResolverGroup<T> {

    /** The resolver group resolving the addresses. */
    private final AddressResolverGroup<T> delegate;

    /** The address filter. */
    private final Predicate<InetSocketAddress> filter;

    /**
     * Indicates whether an address left unresolved by the other group passes, such as a host name
     * that an overlay network route resolves itself.
     */
    private final boolean allowUnresolved;

    /**
     * Constructor.
     *
     * @param delegate The resolver group resolving the addresses.
     * @param filter The address filter.
     * @param allowUnresolved Whether an address left unresolved passes.
     */
    FilteringResolverGroup(
            AddressResolverGroup<T> delegate,
            Predicate<InetSocketAddress> filter,
            boolean allowUnresolved) {
        this.delegate = delegate;
        this.filter = filter;
        this.allowUnresolved = allowUnresolved;
    }

    /**
     * Wraps a resolver group whose address type is unknown.
     *
     * @param delegate The resolver group.
     * @param filter The address filter.
     * @param allowUnresolved Whether an address left unresolved passes.
     * @return The filtering resolver group.
     */
    public static <T extends SocketAddress> FilteringResolverGroup<T> wrap(
            AddressResolverGroup<T> delegate,
            Predicate<InetSocketAddress> filter,
            boolean allowUnresolved) {
        return new FilteringResolverGroup<>(delegate, filter, allowUnresolved);
    }

    @Override
    public AddressResolver<T> getResolver(EventExecutor executor) {
        return new FilteringResolver(executor, delegate.getResolver(executor));
    }

    @Override
    protected AddressResolver<T> newResolver(EventExecutor executor) {
        return getResolver(executor);
    }

    @Override
    public void close() {
        // The other group belongs to its owner.
    }

    /**
     * Checks a resolved address.
     *
     * @param requested The requested address.
     * @param resolved The resolved address.
     * @return Null if it passes, otherwise the failure.
     */
    private AddressRefusedException check(SocketAddress requested, SocketAddress resolved) {
        if (!(resolved instanceof InetSocketAddress address)) {
            // Not an IP address, such as an overlay network address: nothing to check.
            return null;
        }
        if (address.isUnresolved() ? allowUnresolved : AddressFilters.test(filter, address)) {
            return null;
        }
        String host =
                (requested instanceof InetSocketAddress r)
                        ? r.getHostString()
                        : String.valueOf(requested);
        return new AddressRefusedException(host, address);
    }

    /** A resolver checking the addresses resolved by another one. */
    private final class FilteringResolver implements AddressResolver<T> {

        private final EventExecutor executor;

        private final AddressResolver<T> resolver;

        FilteringResolver(EventExecutor executor, AddressResolver<T> resolver) {
            this.executor = executor;
            this.resolver = resolver;
        }

        @Override
        public boolean isSupported(SocketAddress address) {
            return resolver.isSupported(address);
        }

        @Override
        public boolean isResolved(SocketAddress address) {
            // A resolved IP address is still resolved here, so that it is checked.
            return !(address instanceof InetSocketAddress) && resolver.isResolved(address);
        }

        @Override
        public Future<T> resolve(SocketAddress address) {
            return resolve(address, executor.newPromise());
        }

        @Override
        public Future<T> resolve(SocketAddress address, Promise<T> promise) {
            resolver.resolve(address)
                    .addListener(
                            (Future<T> f) -> {
                                if (!f.isSuccess()) {
                                    promise.tryFailure(f.cause());
                                    return;
                                }
                                AddressRefusedException refused = check(address, f.getNow());
                                if (refused == null) {
                                    promise.trySuccess(f.getNow());
                                } else {
                                    promise.tryFailure(refused);
                                }
                            });
            return promise;
        }

        @Override
        public Future<List<T>> resolveAll(SocketAddress address) {
            return resolveAll(address, executor.newPromise());
        }

        @Override
        public Future<List<T>> resolveAll(SocketAddress address, Promise<List<T>> promise) {
            resolver.resolveAll(address)
                    .addListener(
                            (Future<List<T>> f) -> {
                                if (!f.isSuccess()) {
                                    promise.tryFailure(f.cause());
                                    return;
                                }
                                // Only the addresses that pass are kept.
                                List<T> passed = new ArrayList<>();
                                AddressRefusedException refused = null;
                                for (T resolved : f.getNow()) {
                                    AddressRefusedException failure = check(address, resolved);
                                    if (failure == null) {
                                        passed.add(resolved);
                                    } else if (refused == null) {
                                        refused = failure;
                                    }
                                }
                                if (passed.isEmpty() && (refused != null)) {
                                    promise.tryFailure(refused);
                                } else {
                                    promise.trySuccess(passed);
                                }
                            });
            return promise;
        }

        @Override
        public void close() {
            // The other resolver belongs to its group.
        }
    }
}
