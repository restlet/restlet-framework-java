/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.engine.netty;

import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.util.ResourceLeakDetector;
import io.netty.util.internal.logging.InternalLoggerFactory;
import io.netty.util.internal.logging.JdkLoggerFactory;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/**
 * Detects the Netty buffers that a test leaks, tracked from their creation at the paranoid level. A
 * trimmed copy of the LeakWatch of the gRPC extension's tests, without the thread checks.
 *
 * <p>Netty reports a leaked buffer once it is garbage-collected, which may be during a later test.
 * The leaks reported before this watch starts are therefore collected first, and ignored.
 */
final class LeakWatch implements AutoCloseable {

    private final ResourceLeakDetector.Level level = ResourceLeakDetector.getLevel();

    private final Logger logger = Logger.getLogger(ResourceLeakDetector.class.getName());

    private final List<String> leaks = new CopyOnWriteArrayList<>();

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

    /** Starts watching. */
    LeakWatch() throws InterruptedException {
        assertTrue(
                InternalLoggerFactory.getDefaultFactory() instanceof JdkLoggerFactory,
                "Netty must report leaks through java.util.logging");
        logger.addHandler(handler);
        // Reported on tracking a new buffer, which only the paranoid level does for each one.
        ResourceLeakDetector.setLevel(ResourceLeakDetector.Level.PARANOID);
        for (int i = 0; i < 5; i++) {
            probe();
            Thread.sleep(20);
        }
        leaks.clear();
    }

    /** Collects garbage, then tracks a new buffer, which reports the collected leaks. */
    private static void probe() {
        System.gc();
        ByteBuf probe = ByteBufAllocator.DEFAULT.buffer(1);
        probe.release();
    }

    /** Asserts that no buffer leaked during the test. */
    void assertNone() throws InterruptedException {
        for (int i = 0; i < 10; i++) {
            probe();
            Thread.sleep(50);
        }
        assertTrue(leaks.isEmpty(), () -> "Leaked buffers: " + leaks);
    }

    @Override
    public void close() {
        ResourceLeakDetector.setLevel(level);
        logger.removeHandler(handler);
    }
}
