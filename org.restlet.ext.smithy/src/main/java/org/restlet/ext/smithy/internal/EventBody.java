/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.smithy.internal;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import software.amazon.smithy.java.core.serde.event.EventStreamWriter;
import software.amazon.smithy.java.core.serde.event.EventStreamingException;
import software.amazon.smithy.java.io.datastream.DataStream;

/**
 * The response body of an output event stream: the bytes of the events that the operation writes,
 * read from the writer's pipe.
 *
 * <p>Closing the pipe of smithy-java 1.9.1 while its queue is full blocks for good, as does closing
 * its writer, until the queue is read. Cancelling the stream then closes the writer with an error
 * on another thread, which also fails the operation's next write, and reads the queue until that
 * error, before closing the pipe.
 */
final class EventBody implements DataStream {
    private final DataStream pipe;
    private final EventStreamWriter<?> writer;

    /** Whether the pipe was read to its end, normal or failed. */
    private volatile boolean ended;

    EventBody(DataStream pipe, EventStreamWriter<?> writer) {
        this.pipe = pipe;
        this.writer = writer;
    }

    /**
     * Writes the events to the end of the stream, flushing each one.
     *
     * @param out The output stream.
     * @throws IOException If the operation closed the writer with an error, then the cause of the
     *     exception, or if writing failed.
     */
    @Override
    public void writeTo(OutputStream out) throws IOException {
        pipe.writeTo(out);
        ended = true;
    }

    /** Records that the stream was read to its end, failed by the operation. */
    void failed() {
        ended = true;
    }

    /**
     * Ends the stream with an error message, sent once the events already written are, such as when
     * the server stops. Doesn't wait for the stream to be read.
     *
     * @param error The error.
     */
    void abort(EventStreamingException error) {
        Thread.ofVirtual().name("restlet-smithy-event-abort").start(() -> closeWriter(error));
    }

    /**
     * Cancels the stream, unless it was read to its end, and releases it. The pipe's waits fail at
     * once on an interrupted thread, such as that of a stopping connector: its interrupt is set
     * aside meanwhile.
     */
    @Override
    public void close() {
        boolean interrupted = Thread.interrupted();
        try {
            if (!ended) {
                ended = true;
                abort(new EventStreamingException("Cancelled", "The event stream was cancelled"));
                // Reads the queue, which lets the writer close, until the end that its closing
                // puts. TODO(smithy-java): EventPipeStream.close() blocks on a full queue, which
                // this drain works around; an operation interrupted while closing its writer on a
                // full queue never puts that end, and the drain then waits for the connection.
                try (InputStream in = pipe.asInputStream()) {
                    byte[] buffer = new byte[8192];
                    while (in.read(buffer) >= 0) {
                        // Discards the events not sent.
                    }
                } catch (IOException | RuntimeException _) {
                    // The end of a stream closed with an error.
                }
            }
            pipe.close();
        } catch (RuntimeException _) {
            // Already closed.
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void closeWriter(Exception error) {
        try {
            writer.closeWithError(error);
        } catch (RuntimeException _) {
            // Already closed.
        }
    }

    @Override
    public long contentLength() {
        return -1;
    }

    @Override
    public String contentType() {
        return EventStreams.CONTENT_TYPE;
    }

    @Override
    public boolean isReplayable() {
        return false;
    }

    @Override
    public boolean isAvailable() {
        return !ended && pipe.isAvailable();
    }

    @Override
    public InputStream asInputStream() {
        return pipe.asInputStream();
    }
}
