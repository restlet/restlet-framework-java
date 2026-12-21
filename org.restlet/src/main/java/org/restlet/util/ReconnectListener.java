/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.util;

/**
 * Told when a long-lived connection reconnected by a {@link ReconnectPolicy} opens, drops, and is
 * given up. Its methods run on the thread that reads the connection, and do nothing by default.
 */
public interface ReconnectListener {

    /** A listener doing nothing. */
    ReconnectListener NONE = new ReconnectListener() {};

    /**
     * The connection opened.
     *
     * @param attempt 0 when the first attempt connected, else the attempt that succeeded, counted
     *     from 1 after the first failure or the last drop.
     */
    default void onConnect(int attempt) {}

    /**
     * An open connection dropped; attempts to open it again may follow. A failed attempt isn't
     * told: the policy's give-up is.
     *
     * @param cause Why, or null when the server ended it normally.
     */
    default void onDisconnect(Throwable cause) {}

    /**
     * No attempt follows: the policy gave up.
     *
     * @param cause The last failure, or null when the last connection ended normally.
     */
    default void onGiveUp(Throwable cause) {}
}
