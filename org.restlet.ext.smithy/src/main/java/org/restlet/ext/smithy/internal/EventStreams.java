/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.smithy.internal;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import software.amazon.eventstream.Message;
import software.amazon.smithy.java.aws.events.AwsEventDecoderFactory;
import software.amazon.smithy.java.aws.events.AwsEventEncoderFactory;
import software.amazon.smithy.java.aws.events.AwsEventFrame;
import software.amazon.smithy.java.core.error.ModeledException;
import software.amazon.smithy.java.core.schema.ApiOperation;
import software.amazon.smithy.java.core.schema.Schema;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.schema.TraitKey;
import software.amazon.smithy.java.core.serde.Codec;
import software.amazon.smithy.java.core.serde.SpecificShapeSerializer;
import software.amazon.smithy.java.core.serde.event.EventDecoderFactory;
import software.amazon.smithy.java.core.serde.event.EventEncoder;
import software.amazon.smithy.java.core.serde.event.EventEncoderFactory;
import software.amazon.smithy.java.core.serde.event.EventStream;
import software.amazon.smithy.java.core.serde.event.EventStreamingException;
import software.amazon.smithy.java.core.serde.event.FrameEncoder;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.java.server.core.HttpJob;
import software.amazon.smithy.java.server.core.ServerProtocol;
import software.amazon.smithy.model.shapes.ShapeType;

/**
 * The event streams of an operation, framed as AWS event stream messages by the codec classes that
 * smithy-java clients use, with the payload codec of the operation's protocol. The server protocols
 * of smithy-java 1.9.1 set no event codec: these classes read the input and write the output of
 * operations with event streams in their place.
 */
abstract class EventStreams {
    /** The media type of AWS event streams. */
    static final String CONTENT_TYPE = "application/vnd.amazon.eventstream";

    private static final String REST_JSON = "aws.protocols#restJson1";
    private static final String RPC_V2_CBOR = "smithy.protocols#rpcv2Cbor";
    private static final String RPC_V2_JSON = "smithy.protocols#rpcv2Json";

    /** The error event sent when a stream fails with an error that is not modeled. */
    private static final String INTERNAL_ERROR_CODE = "InternalServerException";

    final ApiOperation<?, ?> operation;
    final Codec codec;
    final String payloadMediaType;
    private final boolean emitEmptyPayload;

    EventStreams(
            ApiOperation<?, ?> operation,
            Codec codec,
            String payloadMediaType,
            boolean emitEmptyPayload) {
        this.operation = operation;
        this.codec = codec;
        this.payloadMediaType = payloadMediaType;
        this.emitEmptyPayload = emitEmptyPayload;
    }

    /**
     * Returns the event streams of an operation served by a protocol, or null if the protocol is
     * not one whose event streams are supported.
     *
     * @param operation The operation, with an input or output event stream.
     * @param protocol The protocol that resolved the operation.
     * @return The event streams, or null.
     */
    static EventStreams of(ApiOperation<?, ?> operation, ServerProtocol protocol) {
        // The codecs are configured as the server protocols of smithy-java 1.9.1 configure theirs,
        // which they don't expose.
        return switch (protocol.getProtocolId().toString()) {
            case REST_JSON -> new RestJsonEventStreams(operation);
            case RPC_V2_CBOR -> RpcV2EventStreams.cbor(operation);
            case RPC_V2_JSON -> RpcV2EventStreams.json(operation);
            default -> null;
        };
    }

    boolean hasInputStream() {
        return operation.inputEventBuilderSupplier() != null;
    }

    boolean hasOutputStream() {
        return operation.outputEventBuilderSupplier() != null;
    }

    /**
     * Deserializes the input of a call, whose event stream reads the request body as it arrives.
     *
     * @param job The call.
     * @return The input.
     */
    abstract SerializableStruct readInput(HttpJob job);

    /**
     * Serializes the output of a call into its response, whose body is the output event stream.
     *
     * @param job The call.
     * @param output The output returned by the operation.
     */
    abstract void writeOutput(HttpJob job, SerializableStruct output);

    /** Returns the decoder of the input events, which unwraps signed events. */
    EventDecoderFactory<AwsEventFrame> decoderFactory() {
        return AwsEventDecoderFactory.forInputStream(
                operation, codec, EventStreams::unwrapSignedEvent);
    }

    /**
     * Returns the encoder of the output events, which sends the error members of the event union as
     * modeled error events.
     */
    EventEncoderFactory<AwsEventFrame> encoderFactory() {
        return new ErrorEventEncoderFactory(
                AwsEventEncoderFactory.forOutputStream(
                        operation,
                        codec,
                        payloadMediaType,
                        emitEmptyPayload,
                        EventStreams::errorEvent));
    }

    /**
     * Returns the body of an output event stream, whose writer the output holds.
     *
     * @param output The output.
     * @param pipe The bytes of the events, from the writer.
     * @return The body.
     */
    EventBody body(SerializableStruct output, DataStream pipe) {
        return new EventBody(pipe, outputEvents(output).asWriter());
    }

    /**
     * Returns the output event stream that an operation returned.
     *
     * @param output The output.
     * @return The event stream.
     * @throws IllegalStateException If the output has no event stream.
     */
    EventStream<SerializableStruct> outputEvents(SerializableStruct output) {
        EventStream<SerializableStruct> events =
                output.getMemberValue(operation.outputStreamMember());
        if (events == null) {
            throw new IllegalStateException("The output event stream is missing");
        }
        return events;
    }

    /**
     * Writes the body of an output event stream, flushing the response head first, then each event.
     * A stream closed with an error ends with an error event: a modeled error event for an error
     * member of the event union, an error message otherwise, as when the server stops.
     *
     * @param body The body.
     * @param out The response's output stream.
     * @throws IOException If the response can't be written.
     */
    void writeEvents(EventBody body, OutputStream out) throws IOException {
        var sink = new SinkOutputStream(out);
        // Sends the response head before the first event, so that a duplex client gets its output.
        sink.flush();
        Throwable failure = null;
        try {
            body.writeTo(sink);
        } catch (IOException e) {
            if (sink.failed || e.getCause() instanceof InterruptedException) {
                // The client left, or the connector stops: nothing more can be sent.
                throw e;
            }
            body.failed();
            failure = e.getCause() == null ? e : e.getCause();
        }
        if (failure != null) {
            EventEncoderFactory<AwsEventFrame> factory = encoderFactory();
            AwsEventFrame frame = factory.newEventEncoder().encodeFailure(failure);
            ByteBuffer bytes = factory.newFrameEncoder().encode(frame);
            byte[] array = new byte[bytes.remaining()];
            bytes.get(array);
            sink.write(array);
            sink.flush();
        }
    }

    /**
     * Unwraps an event signed by the client, such as with SigV4, dropping the empty event that ends
     * a signed stream. Like the smithy-java server, which has no authentication, the adapter
     * doesn't verify the signatures.
     */
    static AwsEventFrame unwrapSignedEvent(AwsEventFrame frame) {
        Message message = frame.unwrap();
        if (!message.getHeaders().containsKey(":chunk-signature")) {
            return frame;
        }
        byte[] payload = message.getPayload();
        return payload.length == 0
                ? null
                : new AwsEventFrame(Message.decode(ByteBuffer.wrap(payload)));
    }

    /** Maps a failure that is not modeled to an error message. */
    private static EventStreamingException errorEvent(Throwable failure) {
        return failure instanceof EventStreamingException error
                ? error
                : new EventStreamingException(INTERNAL_ERROR_CODE, "Internal Server Error");
    }

    /** Returns the modeled error that an event of a union carries, or null. */
    static ModeledException modeledError(SerializableStruct event) {
        if (event.schema().type() != ShapeType.UNION) {
            return null;
        }
        var found = new ModeledException[1];
        event.serializeMembers(
                new SpecificShapeSerializer() {
                    @Override
                    public void writeStruct(Schema schema, SerializableStruct value) {
                        if (schema.hasTrait(TraitKey.ERROR_TRAIT)
                                && value instanceof ModeledException error) {
                            found[0] = error;
                        }
                    }
                });
        return found[0];
    }

    /**
     * Encodes the error members of the event union as modeled error events ({@code :message-type}
     * {@code exception}), as Smithy defines them, rather than as plain events.
     */
    private record ErrorEventEncoderFactory(EventEncoderFactory<AwsEventFrame> delegate)
            implements EventEncoderFactory<AwsEventFrame> {
        @Override
        public EventEncoder<AwsEventFrame> newEventEncoder() {
            EventEncoder<AwsEventFrame> encoder = delegate.newEventEncoder();
            return new EventEncoder<>() {
                @Override
                public AwsEventFrame encode(SerializableStruct item) {
                    ModeledException error = modeledError(item);
                    return error == null ? encoder.encode(item) : encoder.encodeFailure(error);
                }

                @Override
                public AwsEventFrame encodeFailure(Throwable exception) {
                    return encoder.encodeFailure(exception);
                }

                @Override
                public AwsEventFrame closingFrame() {
                    return encoder.closingFrame();
                }
            };
        }

        @Override
        public FrameEncoder<AwsEventFrame> newFrameEncoder() {
            return delegate.newFrameEncoder();
        }

        @Override
        public String contentType() {
            return delegate.contentType();
        }
    }

    /** The response's output stream, recording whether writing to it failed. */
    private static final class SinkOutputStream extends FilterOutputStream {
        private boolean failed;

        private SinkOutputStream(OutputStream out) {
            super(out);
        }

        @Override
        public void write(int b) throws IOException {
            try {
                out.write(b);
            } catch (IOException e) {
                failed = true;
                throw e;
            }
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            try {
                out.write(b, off, len);
            } catch (IOException e) {
                failed = true;
                throw e;
            }
        }

        @Override
        public void flush() throws IOException {
            try {
                out.flush();
            } catch (IOException e) {
                failed = true;
                throw e;
            }
        }
    }
}
