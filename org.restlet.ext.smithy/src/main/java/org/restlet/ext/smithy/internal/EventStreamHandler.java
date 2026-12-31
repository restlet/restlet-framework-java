/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.smithy.internal;

import java.util.concurrent.CompletableFuture;
import software.amazon.smithy.java.core.error.ModeledException;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.serde.SerializationException;
import software.amazon.smithy.java.server.core.Handler;
import software.amazon.smithy.java.server.core.Job;

/**
 * Takes the place of the SDK's protocol handler, first in the handler chain of a call to an
 * operation with event streams: reads the input, writes the output, with their event streams, and
 * lets the protocol do the rest, such as serializing errors.
 */
final class EventStreamHandler implements Handler {
    private final EventStreams events;

    /** Whether the response body is the output event stream. */
    private volatile boolean streaming;

    EventStreamHandler(EventStreams events) {
        this.events = events;
    }

    boolean isStreaming() {
        return streaming;
    }

    @Override
    public CompletableFuture<Void> before(Job job) {
        if (!events.hasInputStream()) {
            return job.chosenProtocol().deserializeInput(job);
        }
        SerializableStruct input;
        try {
            input = events.readInput(job.asHttpJob());
        } catch (ModeledException | SerializationException e) {
            return CompletableFuture.failedFuture(e);
        } catch (RuntimeException e) {
            // Such as a missing or malformed initial event: the protocol answers with a 400.
            return CompletableFuture.failedFuture(new SerializationException(e));
        }
        job.request().setDeserializedValue(input);
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletableFuture<Void> after(Job job) {
        if (job.isFailure()) {
            return job.chosenProtocol().serializeError(job, job.getFailure());
        }
        if (!events.hasOutputStream()) {
            return job.chosenProtocol().serializeOutput(job, job.response().getValue());
        }
        try {
            events.writeOutput(job.asHttpJob(), job.response().getValue());
            streaming = true;
            return CompletableFuture.completedFuture(null);
        } catch (RuntimeException e) {
            return job.chosenProtocol().serializeError(job, e);
        }
    }
}
