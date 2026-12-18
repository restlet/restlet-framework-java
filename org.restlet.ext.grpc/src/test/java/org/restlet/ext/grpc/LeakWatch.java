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

import com.sun.management.HotSpotDiagnosticMXBean;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.util.ResourceLeakDetector;
import io.netty.util.internal.logging.InternalLoggerFactory;
import io.netty.util.internal.logging.JdkLoggerFactory;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Detects what a test leaks: the Netty buffers of the Restlet connectors that were never released,
 * tracked from its creation at the paranoid level, and the threads, virtual ones included, started
 * meanwhile under a name prefix that are still alive once the test ends.
 *
 * <p>Netty reports a leaked buffer once it is garbage-collected, which may be during a later test.
 * The leaks reported before this watch starts are therefore collected first, and reported apart as
 * leaked before the test.
 */
final class LeakWatch implements AutoCloseable {
    /** A thread of a JSON thread dump: its identifier, then its name. */
    private static final Pattern DUMPED_THREAD =
            Pattern.compile("\"tid\": \"(\\d+)\",[^{}\\[]*?\"name\": \"((?:[^\"\\\\]|\\\\.)*)\"");

    private final ResourceLeakDetector.Level level = ResourceLeakDetector.getLevel();
    private final Logger logger = Logger.getLogger(ResourceLeakDetector.class.getName());
    private final List<String> leaks = new CopyOnWriteArrayList<>();
    private final List<String> earlierLeaks;
    private final Set<String> threads;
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
        // Reported on tracking a new buffer, which only the paranoid level does for each one.
        ResourceLeakDetector.setLevel(ResourceLeakDetector.Level.PARANOID);
        try {
            collectLeaks(5);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        earlierLeaks = List.copyOf(leaks);
        leaks.clear();
    }

    /** Has the leaks of the garbage-collected buffers reported, in a few rounds. */
    private static void collectLeaks(int rounds) throws InterruptedException {
        for (int i = 0; i < rounds; i++) {
            probe();
            Thread.sleep(20);
        }
    }

    /** Collects garbage, then tracks a new buffer, which reports the collected leaks. */
    private static void probe() {
        System.gc();
        ByteBuf probe = ByteBufAllocator.DEFAULT.buffer(1);
        probe.release();
    }

    /**
     * Returns the live threads whose name has the prefix, virtual ones included, which {@link
     * Thread#getAllStackTraces()} leaves out, as identifier and name.
     */
    private Set<String> threads() {
        Set<String> result = new HashSet<>();
        try {
            Path directory = Files.createTempDirectory("leak-watch");
            Path dump = directory.resolve("threads.json");
            try {
                ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class)
                        .dumpThreads(
                                dump.toString(), HotSpotDiagnosticMXBean.ThreadDumpFormat.JSON);
                Matcher matcher = DUMPED_THREAD.matcher(Files.readString(dump));
                while (matcher.find()) {
                    if (matcher.group(2).startsWith(prefix)) {
                        result.add(matcher.group(1) + " " + matcher.group(2));
                    }
                }
            } finally {
                Files.deleteIfExists(dump);
                Files.delete(directory);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return result;
    }

    /**
     * Asserts that no buffer leaked, before or during the test, and that the new threads ended
     * within a few seconds.
     */
    void assertNone() throws InterruptedException {
        assertTrue(
                earlierLeaks.isEmpty(),
                () -> "Buffers leaked before this test, by an earlier one: " + earlierLeaks);
        Set<String> remaining = threads();
        for (int i = 0; i < 50; i++) {
            // Collected buffers are reported when the detector tracks a new one.
            probe();
            remaining = threads();
            remaining.removeAll(threads);
            if (remaining.isEmpty() && i >= 4) {
                break;
            }
            Thread.sleep(100);
        }
        assertTrue(leaks.isEmpty(), () -> "Leaked buffers: " + leaks);
        Set<String> leaked = remaining;
        assertTrue(leaked.isEmpty(), () -> "Leaked threads: " + leaked);
    }

    @Override
    public void close() {
        ResourceLeakDetector.setLevel(level);
        logger.removeHandler(handler);
    }
}
