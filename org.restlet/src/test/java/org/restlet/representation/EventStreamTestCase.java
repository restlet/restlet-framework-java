/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.representation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.io.SequenceInputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.data.ServerSentEvent;
import org.restlet.data.Status;
import org.restlet.util.ReconnectListener;
import org.restlet.util.ReconnectPolicy;
import org.restlet.util.UnexpectedResponseException;

class EventStreamTestCase {

    @Test
    void serializesUtf8FieldsAndMultilineValues() throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        EventStreamRepresentation representation =
                new EventStreamRepresentation(
                        sink -> {
                            sink.send(
                                    ServerSentEvent.builder()
                                            .id("42")
                                            .event("message")
                                            .data(" héllo\nworld ")
                                            .retry(250L)
                                            .comment("heartbeat")
                                            .build());
                        });

        representation.write(output);

        assertEquals(MediaType.TEXT_EVENT_STREAM, representation.getMediaType());
        assertEquals(StandardCharsets.UTF_8.name(), representation.getCharacterSet().getName());
        assertEquals(
                """
                id: 42
                event: message
                data:  héllo
                data: world\s
                retry: 250
                : heartbeat

                """,
                output.toString(StandardCharsets.UTF_8));
    }

    @Test
    void emitsConfiguredCommentHeartbeatsWhileTheWriterIsIdle() throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        EventStreamRepresentation representation =
                new EventStreamRepresentation(
                        sink -> {
                            try {
                                // Keeps the writer idle long enough for several heartbeats.
                                boolean released =
                                        new CountDownLatch(1).await(60, TimeUnit.MILLISECONDS);
                                assertFalse(released);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                throw new IOException("Interrupted while awaiting an event", e);
                            }
                            sink.send(ServerSentEvent.builder().data("ready").build());
                        },
                        Duration.ofMillis(10));

        representation.write(output);

        String content = output.toString(StandardCharsets.UTF_8);
        assertTrue(content.contains(":\n\n"), content);
        assertTrue(content.contains("data: ready\n\n"), content);
    }

    @Test
    void readsFieldsCommentsAndReconnectState() throws IOException {
        EventStreamReader reader =
                new EventStreamReader(
                        new StringReader(
                                """
                                \uFEFFid:cursor-1\r
                                event:update\r
                                data:first\r
                                data:second\r
                                retry:5\r
                                \r
                                :keepalive

                                data:

                                """));

        ServerSentEvent event = reader.readEvent();
        assertEquals("cursor-1", event.getId());
        assertEquals("update", event.getEvent());
        assertEquals("first\nsecond", event.getData());
        assertEquals(5L, event.getRetry());
        assertEquals(5L, reader.getRetryDelayMs());
        assertEquals("cursor-1", reader.getLastEventId());

        ServerSentEvent heartbeat = reader.readEvent();
        assertEquals("keepalive", heartbeat.getComment());
        assertNull(heartbeat.getData());

        assertEquals("", reader.readEvent().getData());
        assertNull(reader.readEvent());
        reader.close();
    }

    @Test
    void reconnectsAfterRetryAndPassesTheLastEventId() throws IOException {
        List<String> ids = new ArrayList<>();
        int[] attempts = {0};
        EventStreamReader reader =
                new EventStreamReader(
                        lastEventId -> {
                            ids.add(lastEventId);
                            return switch (attempts[0]++) {
                                case 0 -> stream("id:next\nretry:0\ndata:first\n\n");
                                case 1 -> stream("data:second\n\n");
                                default -> null;
                            };
                        });

        assertEquals("first", reader.readEvent().getData());
        assertEquals("second", reader.readEvent().getData());
        assertNull(reader.readEvent());
        assertNull(reader.readEvent());
        assertEquals(List.of("", "next", "next"), ids);
        reader.close();
    }

    @Test
    void readsCarriageReturnLineEndingsWithoutWaitingForMoreInput() throws IOException {
        // Fails instead of blocking when asked for more than the event, as a live stream would
        Reader input =
                new StringReader("data:a\rdata:b\r\r") {
                    @Override
                    public int read(char[] buffer, int offset, int length) throws IOException {
                        int count = super.read(buffer, offset, length);
                        if (count < 0) {
                            throw new AssertionError("Read past the available input");
                        }
                        return count;
                    }
                };
        EventStreamReader reader = new EventStreamReader(input);

        assertEquals("a\nb", reader.readEvent().getData());
        reader.close();
    }

    @Test
    void acceptsEventsUpToTheMaximumSize() throws IOException {
        EventStreamReader reader =
                new EventStreamReader(new StringReader("data:1\nid:5\n\ndata:12345\n\n"));
        reader.setMaxEventSize(10);

        assertEquals(10, reader.getMaxEventSize());
        assertEquals("1", reader.readEvent().getData());
        assertEquals("12345", reader.readEvent().getData());
        assertNull(reader.readEvent());
        reader.close();
    }

    @Test
    void rejectsAnOversizedLineAndStopsReading() throws IOException {
        EventStreamReader reader =
                new EventStreamReader(new StringReader("data:12345678901\n\ndata:next\n\n"));
        reader.setMaxEventSize(10);

        IOException failure = assertThrows(IOException.class, reader::readEvent);

        assertTrue(failure.getMessage().contains("10 characters"));
        assertNull(reader.readEvent());
        assertFalse(reader.hasNext());
    }

    @Test
    void rejectsAnOversizedEventSpreadOverLines() throws IOException {
        EventStreamReader reader = new EventStreamReader(new StringReader(":12345\n:12345\n\n"));
        reader.setMaxEventSize(10);

        assertThrows(IOException.class, reader::readEvent);
    }

    @Test
    void doesNotCountTheByteOrderMarkInTheEventSize() throws IOException {
        EventStreamReader reader = new EventStreamReader(new StringReader("\uFEFFdata:12345\n\n"));
        reader.setMaxEventSize(10);

        assertEquals("12345", reader.readEvent().getData());
        reader.close();
    }

    @Test
    void keepsTheSizeFailureWhenClosingFails() {
        IOException closeFailure = new IOException("Close failed");
        EventStreamReader reader =
                new EventStreamReader(
                        new FilterReader(new StringReader("data:12345678901\n\n")) {
                            @Override
                            public void close() throws IOException {
                                throw closeFailure;
                            }
                        });
        reader.setMaxEventSize(10);

        IOException failure = assertThrows(IOException.class, reader::readEvent);

        assertTrue(failure.getMessage().contains("10 characters"));
        assertSame(closeFailure, failure.getSuppressed()[0]);
    }

    @Test
    void validatesTheMaximumEventSize() throws IOException {
        try (EventStreamReader reader = new EventStreamReader(new StringReader(""))) {
            assertEquals(EventStreamReader.DEFAULT_MAX_EVENT_SIZE, reader.getMaxEventSize());
            assertThrows(IllegalArgumentException.class, () -> reader.setMaxEventSize(0));
        }
    }

    @Test
    void validatesEventFields() {
        ServerSentEvent.Builder builder = ServerSentEvent.builder();
        assertThrows(IllegalArgumentException.class, () -> builder.id("bad\nid"));
        assertThrows(IllegalArgumentException.class, () -> builder.event("bad\nevent"));
        assertThrows(IllegalArgumentException.class, () -> builder.retry(-1L));
    }

    private static final ReconnectPolicy AT_ONCE =
            ReconnectPolicy.DEFAULT.withInitialDelay(Duration.ZERO).withJitter(0);

    @Test
    void aPolicyReconnectsAfterAReadFailureWithTheLastEventId() throws IOException {
        List<String> ids = new ArrayList<>();
        List<String> told = new ArrayList<>();
        int[] attempts = {0};
        EventStreamReader reader =
                new EventStreamReader(
                        lastEventId -> {
                            ids.add(lastEventId);
                            return switch (attempts[0]++) {
                                case 0 -> broken("id:1\ndata:a\n\n");
                                case 1 -> stream("data:b\n\n");
                                default -> null;
                            };
                        },
                        AT_ONCE,
                        recorder(told));

        assertEquals("a", reader.readEvent().getData());
        assertEquals("b", reader.readEvent().getData());
        assertNull(reader.readEvent());
        assertEquals(List.of("", "1", "1"), ids);
        assertEquals(
                List.of(
                        "connect 0",
                        "disconnect IOException",
                        "connect 1",
                        "disconnect null",
                        "give up null"),
                told);
        reader.close();
    }

    @Test
    void aPolicyGivesUpOnAClientError() {
        List<String> told = new ArrayList<>();
        int[] attempts = {0};
        UnexpectedResponseException refused =
                assertThrows(
                        UnexpectedResponseException.class,
                        () ->
                                new EventStreamReader(
                                        _ -> {
                                            attempts[0]++;
                                            throw new UnexpectedResponseException(
                                                    "refused",
                                                    Status.CLIENT_ERROR_UNAUTHORIZED,
                                                    null);
                                        },
                                        AT_ONCE,
                                        recorder(told)));
        assertEquals(Status.CLIENT_ERROR_UNAUTHORIZED, refused.getStatus());
        assertEquals(1, attempts[0]);
        assertEquals(List.of("give up UnexpectedResponseException"), told);
    }

    @Test
    void aPolicyStopsAfterItsMaximumAttempts() throws IOException {
        List<String> told = new ArrayList<>();
        int[] attempts = {0};
        EventStreamReader reader =
                new EventStreamReader(
                        _ -> {
                            if (attempts[0]++ == 0) {
                                return stream("data:a\n\n");
                            }
                            throw new IOException("down");
                        },
                        AT_ONCE.withMaxAttempts(2),
                        recorder(told));

        assertEquals("a", reader.readEvent().getData());
        IOException down = assertThrows(IOException.class, reader::readEvent);
        assertEquals("down", down.getMessage());
        assertEquals(3, attempts[0]);
        assertEquals(List.of("connect 0", "disconnect null", "give up IOException"), told);
        reader.close();
    }

    @Test
    void aPolicyHonoursTheServerRetryAfterANormalEnd() throws IOException {
        int[] attempts = {0};
        EventStreamReader reader =
                new EventStreamReader(
                        _ ->
                                switch (attempts[0]++) {
                                    case 0 -> stream("retry:0\ndata:a\n\n");
                                    case 1 -> stream("data:b\n\n");
                                    default -> null;
                                },
                        ReconnectPolicy.DEFAULT.withInitialDelay(Duration.ofMinutes(10)),
                        null);
        long start = System.nanoTime();
        assertEquals("a", reader.readEvent().getData());
        assertEquals("b", reader.readEvent().getData());
        assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(30));
        reader.close();
    }

    @Test
    void aClientSourceSendsTheLastEventIdAndStopsOnNoContent() throws IOException {
        List<Request> requests = new ArrayList<>();
        Restlet client =
                new Restlet() {
                    @Override
                    public void handle(Request request, Response response) {
                        requests.add(request);
                        if (requests.size() == 1) {
                            response.setEntity(
                                    new StringRepresentation(
                                            "id:7\nretry:0\ndata:x\n\n",
                                            MediaType.TEXT_EVENT_STREAM));
                        } else {
                            response.setStatus(Status.SUCCESS_NO_CONTENT);
                        }
                    }
                };
        EventStreamReader reader =
                new EventStreamReader(
                        EventStreamReader.EventStreamSource.of(
                                client, () -> new Request(Method.GET, "http://localhost/events")),
                        AT_ONCE,
                        null);

        assertEquals("x", reader.readEvent().getData());
        assertNull(reader.readEvent());
        assertEquals(2, requests.size());
        assertNull(requests.get(0).getHeaders().getFirstValue("Last-Event-ID", true));
        assertEquals("7", requests.get(1).getHeaders().getFirstValue("Last-Event-ID", true));
        assertEquals(
                MediaType.TEXT_EVENT_STREAM,
                requests.get(0).getClientInfo().getAcceptedMediaTypes().get(0).getMetadata());
        reader.close();
    }

    @Test
    void aClientSourceChecksTheResponse() {
        assertEquals(
                Status.CLIENT_ERROR_FORBIDDEN,
                assertThrows(
                                UnexpectedResponseException.class,
                                () -> open(Status.CLIENT_ERROR_FORBIDDEN, MediaType.TEXT_HTML))
                        .getStatus());
        UnexpectedResponseException html =
                assertThrows(
                        UnexpectedResponseException.class,
                        () -> open(Status.SUCCESS_OK, MediaType.TEXT_HTML));
        assertEquals(MediaType.TEXT_HTML, html.getMediaType());
        IOException down =
                assertThrows(
                        IOException.class,
                        () -> open(Status.CONNECTOR_ERROR_CONNECTION, MediaType.TEXT_HTML));
        assertFalse(down instanceof UnexpectedResponseException);
    }

    private static InputStream open(Status status, MediaType type) throws IOException {
        Restlet client =
                new Restlet() {
                    @Override
                    public void handle(Request request, Response response) {
                        response.setStatus(status);
                        response.setEntity(new StringRepresentation("x", type));
                    }
                };
        return EventStreamReader.EventStreamSource.of(
                        client, () -> new Request(Method.GET, "http://localhost/events"))
                .open("");
    }

    private static ReconnectListener recorder(List<String> told) {
        return new ReconnectListener() {
            @Override
            public void onConnect(int attempt) {
                told.add("connect " + attempt);
            }

            @Override
            public void onDisconnect(Throwable cause) {
                told.add("disconnect " + name(cause));
            }

            @Override
            public void onGiveUp(Throwable cause) {
                told.add("give up " + name(cause));
            }
        };
    }

    private static String name(Throwable cause) {
        return cause == null ? "null" : cause.getClass().getSimpleName();
    }

    /** A stream failing after its content, as a dropped connection does. */
    private static InputStream broken(String content) {
        return new SequenceInputStream(
                stream(content),
                new InputStream() {
                    @Override
                    public int read() throws IOException {
                        throw new IOException("reset");
                    }
                });
    }

    private static InputStream stream(String content) {
        return new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8));
    }
}
