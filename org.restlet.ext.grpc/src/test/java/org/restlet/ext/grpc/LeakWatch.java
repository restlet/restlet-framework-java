/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.grpc;

import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.util.ResourceLeakDetector;
import io.netty.util.internal.logging.InternalLoggerFactory;
import io.netty.util.internal.logging.JdkLoggerFactory;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Collectors;

/**
 * Detects what a test leaks: the Netty buffers of the Restlet connectors that were never released,
 * tracked from its creation at the paranoid level, and the threads started meanwhile under a name
 * prefix that are still alive once the test ends.
 */
final class LeakWatch implements AutoCloseable {
    private final ResourceLeakDetector.Level level = ResourceLeakDetector.getLevel();
    private final Logger logger = Logger.getLogger(ResourceLeakDetector.class.getName());
    private final List<String> leaks = new CopyOnWriteArrayList<>();
    private final Set<Thread> threads;
    private final String prefix;
    private final Handler handler =
            new Handler() {
                @Override
                public void publish(LogRecord entry) {
                    if (entry.getMessage() != null && entry.getMessage().contains("LEAK")) {
                        leaks.add(entry.getMessage());
                    }
                }

                @Override
                public void flush() {}

                @Override
                public void close() {}
            };

    /**
     * Starts watching.
     *
     * @param prefix The name prefix of the threads that must not outlive the test.
     */
    LeakWatch(String prefix) {
        this.prefix = prefix;
        assertTrue(
                InternalLoggerFactory.getDefaultFactory() instanceof JdkLoggerFactory,
                "Netty must report leaks through java.util.logging");
        threads = threads();
        logger.addHandler(handler);
        ResourceLeakDetector.setLevel(ResourceLeakDetector.Level.PARANOID);
    }

    private Set<Thread> threads() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(thread -> thread.getName().startsWith(prefix))
                .collect(Collectors.toSet());
    }

    /** Asserts that no buffer leaked, and that the new threads ended within a few seconds. */
    void assertNone() throws InterruptedException {
        Set<Thread> remaining = threads();
        for (int i = 0; i < 50; i++) {
            // Collected buffers are reported when the detector tracks a new one.
            System.gc();
            ByteBuf probe = ByteBufAllocator.DEFAULT.buffer(1);
            probe.release();
            remaining = threads();
            remaining.removeAll(threads);
            if (remaining.isEmpty() && i >= 4) {
                break;
            }
            Thread.sleep(100);
        }
        assertTrue(leaks.isEmpty(), () -> "Leaked buffers: " + leaks);
        Set<Thread> leaked = remaining;
        assertTrue(leaked.isEmpty(), () -> "Leaked threads: " + leaked);
    }

    @Override
    public void close() {
        ResourceLeakDetector.setLevel(level);
        logger.removeHandler(handler);
    }
}
