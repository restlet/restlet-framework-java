/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.smithy.internal;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.restlet.ext.smithy.generated.streamer.model.Note;
import org.restlet.ext.smithy.generated.streamer.model.Notes;
import org.restlet.ext.smithy.generated.streamer.model.Subscribe;
import software.amazon.smithy.java.aws.events.AwsEventFrame;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.serde.event.EventStream;
import software.amazon.smithy.java.core.serde.event.EventStreamWriter;
import software.amazon.smithy.java.core.serde.event.ProtocolEventStreamWriter;

/** Cancelling an output event stream never blocks, and stops the operation's writes. */
class EventBodyTestCase {
    /**
     * The queue of the writer's pipe is full and its writer blocked: closing the body on an
     * interrupted thread, such as that of a stopping connector, still cancels the stream.
     */
    @Test
    void closeOnAnInterruptedThreadCancelsAFullStream() throws Exception {
        EventStreams events = new RestJsonEventStreams(Subscribe.instance());
        EventStream<Notes> stream = EventStream.newWriter();
        ProtocolEventStreamWriter<Notes, SerializableStruct, AwsEventFrame> protocolWriter =
                ProtocolEventStreamWriter.of(stream);
        protocolWriter.setEventEncoderFactory(events.encoderFactory());
        protocolWriter.activate();
        EventBody body = new EventBody(protocolWriter.toDataStream(), stream.asWriter());
        EventStreamWriter<Notes> writer = stream.asWriter();
        AtomicInteger written = new AtomicInteger();
        CompletableFuture<Throwable> failure = new CompletableFuture<>();
        Thread.ofVirtual()
                .start(
                        () -> {
                            try {
                                while (true) {
                                    writer.write(
                                            Notes.builder()
                                                    .note(Note.builder().seq(0).text("n").build())
                                                    .build());
                                    written.incrementAndGet();
                                }
                            } catch (RuntimeException e) {
                                failure.complete(e);
                            }
                        });
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (written.get() < 16 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        Thread.currentThread().interrupt();
        try {
            body.close();
            assertTrue(Thread.currentThread().isInterrupted(), "The interrupt is kept");
        } finally {
            Thread.interrupted();
        }
        assertInstanceOf(
                IllegalStateException.class, failure.get(10, TimeUnit.SECONDS), "Writes fail");
    }
}
