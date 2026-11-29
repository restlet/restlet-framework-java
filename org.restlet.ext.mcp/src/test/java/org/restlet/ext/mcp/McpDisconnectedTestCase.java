/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.restlet.Request;
import org.restlet.data.Method;
import org.restlet.ext.mcp.internal.McpMessages;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;

/** The disconnect signal of a request as a {@link Mono}, which a race may cancel. */
class McpDisconnectedTestCase {
    private static Request request() {
        return new Request(Method.POST, "http://localhost/mcp");
    }

    /** The cause is emitted once the request disconnects, and also to a late subscriber. */
    @Test
    void emitsTheCauseOfTheDisconnectEvenToALateSubscriber() throws Exception {
        Request request = request();
        Mono<Throwable> signal = McpMessages.disconnected(request);
        CompletableFuture<Throwable> early = signal.toFuture();
        assertFalse(early.isDone(), "emitted before the disconnect");

        IOException cause = new IOException("gone");
        request.notifyDisconnect(cause);

        assertSame(cause, early.get(5, TimeUnit.SECONDS));
        assertSame(cause, signal.block(Duration.ofSeconds(5)));
    }

    /** Cancelling it, as a race does, throws nothing and leaves the request's signal as it was. */
    @Test
    void cancellingItNeverCompletesTheSignalOfTheRequest() {
        Request request = request();
        Disposable subscription = McpMessages.disconnected(request).subscribe();

        subscription.dispose();

        assertTrue(subscription.isDisposed());
        assertFalse(
                request.getDisconnectSignal().toCompletableFuture().isDone(),
                "the request's own signal was completed");
    }
}
