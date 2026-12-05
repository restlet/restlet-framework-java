/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp.internal;

import io.modelcontextprotocol.modern.server.McpRequestContext;
import io.modelcontextprotocol.modern.server.RequestStateCodec;
import java.util.Objects;
import java.util.function.BiPredicate;
import org.jspecify.annotations.Nullable;

/**
 * The adapter's codec, except for the {@code requestState} values the application sealed itself,
 * such as that of a result type it writes: those its predicate claims aren't opened, and reach the
 * handler as they came, without the codec's checks of signature, expiry and binding, which the
 * application then makes itself. The codec seals as before and opens the other states, so that a
 * state neither claims nor opens is still refused.
 *
 * @param codec The codec sealing the {@code input_required} states.
 * @param application Whether a state the client sent back is the application's.
 */
public record McpRequestStates(
        RequestStateCodec codec, BiPredicate<McpRequestContext, String> application)
        implements RequestStateCodec {

    public McpRequestStates {
        Objects.requireNonNull(codec, "codec");
        Objects.requireNonNull(application, "application");
    }

    @Override
    public String seal(McpRequestContext ctx, String state) {
        return codec.seal(ctx, state);
    }

    @Override
    public @Nullable String open(McpRequestContext ctx, String sealed) {
        return application.test(ctx, sealed) ? sealed : codec.open(ctx, sealed);
    }
}
