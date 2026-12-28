/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.engine.ssl;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Gives the cipher suites or protocols among which {@link DefaultSslContextFactory} selects those
 * of an SSL engine or socket (#1948).
 */
final class SslSelection {

    private SslSelection() {}

    /**
     * Returns the names among which to select: the supported ones when the factory has an enabled
     * list, otherwise the ones enabled by default, so that disabling some never enables one that
     * the JVM leaves disabled.
     *
     * @param factoryEnabled The enabled names of the factory, or null.
     * @param supported Supplies the supported names of the engine or socket.
     * @param enabledByDefault Supplies the names that the engine or socket enables by default.
     * @return The names among which to select.
     */
    static String[] candidates(
            String[] factoryEnabled,
            Supplier<String[]> supported,
            Supplier<String[]> enabledByDefault) {
        return (factoryEnabled == null) ? enabledByDefault.get() : supported.get();
    }

    /**
     * Returns the names that are also among the other ones, in their order.
     *
     * @param names The names to filter, or null.
     * @param others The names to keep, or null to keep them all.
     * @return The names that are also among the other ones.
     */
    static String[] retain(String[] names, String[] others) {
        if ((names == null) || (others == null)) {
            return names;
        }

        Set<String> kept = new HashSet<>(Arrays.asList(others));
        return Arrays.stream(names).filter(kept::contains).toArray(String[]::new);
    }
}
