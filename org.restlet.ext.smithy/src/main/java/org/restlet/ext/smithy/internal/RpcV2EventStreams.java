/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.smithy.internal;

import software.amazon.smithy.java.aws.events.AwsEventFrame;
import software.amazon.smithy.java.cbor.Rpcv2CborCodec;
import software.amazon.smithy.java.core.schema.ApiOperation;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.serde.Codec;
import software.amazon.smithy.java.core.serde.event.ProtocolEventStreamReader;
import software.amazon.smithy.java.core.serde.event.ProtocolEventStreamWriter;
import software.amazon.smithy.java.framework.model.MalformedRequestException;
import software.amazon.smithy.java.json.JsonCodec;
import software.amazon.smithy.java.server.core.HttpJob;

/**
 * The event streams of RPCv2 operations: the other members of the input and output travel in the
 * stream's initial event ({@code initial-request} and {@code initial-response}).
 */
final class RpcV2EventStreams extends EventStreams {
    private final String smithyProtocol;

    private RpcV2EventStreams(ApiOperation<?, ?> operation, Codec codec, String payloadMediaType) {
        super(operation, codec, payloadMediaType, true);
        this.smithyProtocol = "rpc-v2-" + payloadMediaType.substring("application/".length());
    }

    /** Returns the event streams of an RPCv2 CBOR operation. */
    static RpcV2EventStreams cbor(ApiOperation<?, ?> operation) {
        return new RpcV2EventStreams(operation, Cbor.CODEC, "application/cbor");
    }

    /** Returns the event streams of an RPCv2 JSON operation. */
    static RpcV2EventStreams json(ApiOperation<?, ?> operation) {
        return new RpcV2EventStreams(operation, Json.CODEC, "application/json");
    }

    @Override
    SerializableStruct readInput(HttpJob job) {
        var body = job.request().getDataStream();
        String contentType = job.request().headers().contentType();
        if (contentType == null || !CONTENT_TYPE.equals(mediaType(contentType))) {
            throw MalformedRequestException.builder()
                    .message("Invalid content type for an input event stream")
                    .build();
        }
        ProtocolEventStreamReader<SerializableStruct, SerializableStruct> reader =
                ProtocolEventStreamReader
                        .<SerializableStruct, SerializableStruct, AwsEventFrame>newReader(
                                body, decoderFactory(), true);
        return reader.readInitialEvent();
    }

    @Override
    void writeOutput(HttpJob job, SerializableStruct output) {
        ProtocolEventStreamWriter<SerializableStruct, SerializableStruct, AwsEventFrame> writer =
                ProtocolEventStreamWriter.of(outputEvents(output));
        writer.setEventEncoderFactory(encoderFactory());
        writer.setInitialEvent(output);
        writer.activate();
        job.response().setSerializedValue(body(output, writer.toDataStream()));
        job.response().setStatusCode(200);
        job.response().headers().setHeader("smithy-protocol", smithyProtocol);
        job.response().headers().setHeader("content-type", CONTENT_TYPE);
    }

    /** Returns a media type without its parameters. */
    private static String mediaType(String contentType) {
        int semicolon = contentType.indexOf(';');
        return (semicolon < 0 ? contentType : contentType.substring(0, semicolon)).trim();
    }

    /** The codec of smithy-java's RPCv2 CBOR server protocol, loaded with that protocol only. */
    private static final class Cbor {
        static final Codec CODEC = Rpcv2CborCodec.builder().build();
    }

    /** The codec of smithy-java's RPCv2 JSON server protocol, loaded with that protocol only. */
    private static final class Json {
        static final Codec CODEC = JsonCodec.builder().useStringForArbitraryPrecision(true).build();
    }
}
