/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp.internal;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The backlog of an {@code events/stream}, which the SDK can't tell: its notifications are queued
 * without bound, so a stream only learns that its client keeps up where its events are written. The
 * exchange puts the credit in the Reactor context of the stream it reads and counts each event
 * written; the stream takes a slot before each notification, and waits while too many are on their
 * way, reading no more events from its source meanwhile. A slow client thus holds the stream back
 * through TCP, and nothing is dropped. Internal to the MCP extension.
 */
public final class McpStreamCredit {
    /** The Reactor context key of a stream's credit. */
    public static final Object KEY = McpStreamCredit.class;

    /** The notifications a stream may have on their way to the client before it waits. */
    public static final int MAX_IN_FLIGHT = 16;

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition room = lock.newCondition();
    private int inFlight;

    /**
     * Takes a slot for one more notification, waiting for room at most a given time.
     *
     * @param timeoutMillis The most to wait.
     * @return True once taken, false if the wait timed out.
     * @throws InterruptedException If interrupted while waiting.
     */
    public boolean acquire(long timeoutMillis) throws InterruptedException {
        long nanos = TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        lock.lock();
        try {
            while (inFlight >= MAX_IN_FLIGHT) {
                if (nanos <= 0) {
                    return false;
                }
                nanos = room.awaitNanos(nanos);
            }
            inFlight++;
            return true;
        } finally {
            lock.unlock();
        }
    }

    /** Records that one of the stream's messages was written to the client. */
    public void written() {
        lock.lock();
        try {
            if (inFlight > 0) {
                inFlight--;
            }
            room.signalAll();
        } finally {
            lock.unlock();
        }
    }
}
