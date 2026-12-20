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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import software.amazon.smithy.java.core.schema.ApiOperation;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.schema.TraitKey;
import software.amazon.smithy.java.core.serde.event.EventEncoderFactory;
import software.amazon.smithy.java.core.serde.event.Frame;
import software.amazon.smithy.java.http.api.HttpRequest;
import software.amazon.smithy.java.http.api.HttpResponse;
import software.amazon.smithy.java.http.binding.HttpBinding;
import software.amazon.smithy.java.io.uri.URLEncoding;
import software.amazon.smithy.java.json.JsonCodec;
import software.amazon.smithy.java.server.core.HttpJob;
import software.amazon.smithy.model.pattern.SmithyPattern;

/**
 * The event streams of restJson1 operations, bound to the HTTP payload: the other members of the
 * input and output are bound to the request and the response as usual.
 */
final class RestJsonEventStreams extends EventStreams {
    private static final String PAYLOAD_MEDIA_TYPE = "application/json";

    /** The codec of smithy-java's restJson1 server protocol. */
    private static final JsonCodec JSON_CODEC =
            JsonCodec.builder().useJsonName(true).useTimestampFormat(true).build();

    private static final HttpBinding HTTP_BINDING = new HttpBinding();

    RestJsonEventStreams(ApiOperation<?, ?> operation) {
        super(operation, JSON_CODEC, PAYLOAD_MEDIA_TYPE, false);
    }

    @Override
    SerializableStruct readInput(HttpJob job) {
        var request = job.request();
        var builder = operation.inputBuilder();
        HTTP_BINDING
                .requestDeserializer()
                .inputShapeBuilder(builder)
                .pathLabelValues(labels(request.uri().getRawPath()))
                .request(
                        HttpRequest.create()
                                .setHeaders(request.headers())
                                .setUri(request.uri())
                                .setMethod(request.method())
                                .setBody(request.getDataStream()))
                .payloadCodec(codec)
                .payloadMediaType(PAYLOAD_MEDIA_TYPE)
                .eventDecoderFactory(decoderFactory())
                .deserialize();
        return builder.build();
    }

    @Override
    @SuppressWarnings({"unchecked", "rawtypes"})
    void writeOutput(HttpJob job, SerializableStruct output) {
        // Without an event stream, the SDK's serializer would write an empty body instead.
        outputEvents(output);
        HttpResponse response =
                HTTP_BINDING
                        .responseSerializer()
                        .operation(operation)
                        .payloadCodec(codec)
                        .payloadMediaType(PAYLOAD_MEDIA_TYPE)
                        .shapeValue(output)
                        .eventEncoderFactory(
                                (EventEncoderFactory<Frame<?>>)
                                        (EventEncoderFactory) encoderFactory())
                        .serializeResponse();
        job.response().setSerializedValue(body(output, response.body()));
        job.response().setStatusCode(response.statusCode());
        job.response().headers().addHeaders(response.headers());
    }

    /**
     * Returns the values of the path labels of the operation's URI pattern, which matched the path
     * when the operation was resolved: a greedy label takes the segments that the literal segments
     * after it leave.
     */
    Map<String, String> labels(String rawPath) {
        List<SmithyPattern.Segment> pattern =
                operation.schema().expectTrait(TraitKey.HTTP_TRAIT).getUri().getSegments();
        List<String> path = new ArrayList<>(List.of(rawPath.split("/", -1)));
        if (!path.isEmpty() && path.get(0).isEmpty()) {
            path.remove(0);
        }
        Map<String, String> labels = new HashMap<>();
        for (int i = 0; i < pattern.size(); i++) {
            SmithyPattern.Segment segment = pattern.get(i);
            if (segment.isGreedyLabel()) {
                int after = pattern.size() - i - 1;
                int end = Math.max(i, path.size() - after);
                labels.put(segment.getContent(), decode(String.join("/", path.subList(i, end))));
                for (int j = i + 1; j < pattern.size(); j++) {
                    SmithyPattern.Segment tail = pattern.get(j);
                    int index = end + (j - i - 1);
                    if (tail.isLabel() && index < path.size()) {
                        labels.put(tail.getContent(), decode(path.get(index)));
                    }
                }
                return labels;
            } else if (segment.isLabel() && i < path.size()) {
                labels.put(segment.getContent(), decode(path.get(i)));
            }
        }
        return labels;
    }

    private static String decode(String value) {
        return URLEncoding.urlDecode(value);
    }
}
