/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.smithy.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import software.amazon.smithy.java.core.error.ModeledException;
import software.amazon.smithy.java.core.schema.Schema;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.schema.TraitKey;
import software.amazon.smithy.java.core.schema.ValidationError;
import software.amazon.smithy.java.core.schema.Validator;
import software.amazon.smithy.java.core.serde.SerializationException;
import software.amazon.smithy.java.framework.model.ValidationException;
import software.amazon.smithy.java.server.core.Handler;
import software.amazon.smithy.java.server.core.Job;

/**
 * Takes the place of the SDK's protocol and validation handlers, first in the handler chain of a
 * call to an operation with event streams: reads and validates the input, writes the output, with
 * their event streams, and lets the protocol do the rest, such as serializing errors.
 */
final class EventStreamHandler implements Handler {
    private static final Validator VALIDATOR = Validator.builder().build();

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
            return job.chosenProtocol()
                    .deserializeInput(job)
                    .thenCompose(ignored -> validate(job.request().getDeserializedValue()));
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
        return validate(input);
    }

    /**
     * Validates an input as the SDK's validation handler does, but accepting its set event stream:
     * the validator of smithy-java 1.9.1 reports a required streaming member as missing.
     *
     * <p>TODO(smithy-java#1440): once smithy-lang/smithy-java#1443 is released, keep the SDK's
     * validation handler in the chain instead.
     */
    static CompletableFuture<Void> validate(SerializableStruct input) {
        List<ValidationError> errors = new ArrayList<>();
        for (ValidationError error : VALIDATOR.validate(input)) {
            if (!(error instanceof ValidationError.RequiredValidationFailure missing
                    && isSetStream(input, missing))) {
                errors.add(error);
            }
        }
        if (errors.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        StringBuilder message =
                new StringBuilder().append(errors.size()).append(" validation error(s) detected. ");
        for (ValidationError error : errors) {
            message.append(error.message()).append(" at ").append(error.path()).append(';');
        }
        return CompletableFuture.failedFuture(
                ValidationException.builder()
                        .withoutStackTrace()
                        .message(message.toString())
                        .build());
    }

    /** Indicates whether a missing member reported at the input's root is a set stream. */
    private static boolean isSetStream(
            SerializableStruct input, ValidationError.RequiredValidationFailure missing) {
        Schema member = input.schema().member(missing.missingMember());
        return "/".equals(missing.path())
                && member != null
                && member.memberTarget().hasTrait(TraitKey.STREAMING_TRAIT)
                && input.getMemberValue(member) != null;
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
