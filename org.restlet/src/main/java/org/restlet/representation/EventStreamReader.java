/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.representation;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.function.Supplier;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.MediaType;
import org.restlet.data.Preference;
import org.restlet.data.ServerSentEvent;
import org.restlet.data.Status;
import org.restlet.util.ReconnectListener;
import org.restlet.util.ReconnectPolicy;
import org.restlet.util.UnexpectedResponseException;

/**
 * A blocking reader of Server-Sent Events. When created with an {@link EventStreamSource}, it
 * reconnects after EOF, honoring the server's {@code retry:} field and passing the latest event ID
 * to the source for use in a {@code Last-Event-ID} request header.
 *
 * <p>Created with a {@link ReconnectPolicy} as well, it also reconnects after a failure to open or
 * read the stream, as the policy says, and tells a {@link ReconnectListener}. {@link
 * EventStreamSource#of(Restlet, Supplier)} opens the stream with a client, checking the response.
 *
 * <p>The size of an event is limited (see {@link #setMaxEventSize(int)}), so that a server can't
 * make the reader buffer an unbounded line or event in memory.
 */
public final class EventStreamReader implements Iterator<ServerSentEvent>, AutoCloseable {

    /** The default maximum size of an event, in characters. */
    public static final int DEFAULT_MAX_EVENT_SIZE = 1024 * 1024;

    private static final long DEFAULT_RETRY_MS = 3000;

    private final EventStreamSource source;

    private final ReconnectPolicy policy;

    private final ReconnectListener listener;

    /** The attempts made since the last event read, with a policy. */
    private int attempts;

    /** Whether the server sent a {@code retry:} field. */
    private volatile boolean retryReceived;

    private final Object reconnectLock = new Object();

    private volatile BufferedReader reader;

    private ServerSentEvent next;

    private volatile String lastEventId = "";

    private volatile long retryDelayMs = DEFAULT_RETRY_MS;

    private volatile int maxEventSize = DEFAULT_MAX_EVENT_SIZE;

    private boolean beginning = true;

    private boolean skipLineFeed;

    private boolean currentEof;

    private boolean sourceStopped;

    private volatile boolean closed;

    /**
     * Creates a one-shot reader.
     *
     * @param inputStream The UTF-8 encoded event stream.
     */
    public EventStreamReader(InputStream inputStream) {
        this(
                new InputStreamReader(
                        Objects.requireNonNull(inputStream, "inputStream"), StandardCharsets.UTF_8),
                null);
    }

    /**
     * Creates a one-shot reader.
     *
     * @param reader The event stream reader.
     */
    public EventStreamReader(Reader reader) {
        this(reader, null);
    }

    /**
     * Creates a reconnecting reader. The source is called initially and after each EOF. It receives
     * the most recently parsed event ID; return null to stop reconnecting.
     *
     * @param source Opens a stream, setting {@code Last-Event-ID} from the supplied value when it
     *     is non-empty.
     * @throws IOException If the initial connection fails.
     */
    public EventStreamReader(EventStreamSource source) throws IOException {
        this.source = Objects.requireNonNull(source, "source");
        this.policy = null;
        this.listener = ReconnectListener.NONE;
        InputStream inputStream = source.open("");
        if (inputStream == null) {
            reader = new BufferedReader(new java.io.StringReader(""));
            sourceStopped = true;
        } else {
            reader = new BufferedReader(new InputStreamReader(inputStream, StandardCharsets.UTF_8));
        }
    }

    /**
     * Creates a reader reconnecting as a policy says: after the end of a stream, waiting as long as
     * the server's {@code retry:} field says if it sent one, else as the policy says; and after a
     * failure to open or read one, if the policy retries it. Attempts are counted from the last
     * event read.
     *
     * @param source Opens a stream, setting {@code Last-Event-ID} from the supplied value when it
     *     is non-empty; returns null to stop.
     * @param policy The reconnection policy.
     * @param listener Told of connections, drops and the end of attempts, or null.
     * @throws IOException If the initial connection fails and the policy gives up.
     */
    public EventStreamReader(
            EventStreamSource source, ReconnectPolicy policy, ReconnectListener listener)
            throws IOException {
        this.source = Objects.requireNonNull(source, "source");
        this.policy = Objects.requireNonNull(policy, "policy");
        this.listener = listener == null ? ReconnectListener.NONE : listener;
        this.reader = new BufferedReader(new java.io.StringReader(""));
        InputStream inputStream;
        try {
            inputStream = source.open("");
        } catch (IOException e) {
            if (!reconnectWithPolicy(e, false)) {
                sourceStopped = true;
            }
            return;
        }
        if (inputStream == null) {
            sourceStopped = true;
        } else {
            install(inputStream);
            this.listener.onConnect(0);
        }
    }

    private EventStreamReader(Reader reader, EventStreamSource source) {
        this.reader = new BufferedReader(Objects.requireNonNull(reader, "reader"));
        this.source = source;
        this.policy = null;
        this.listener = ReconnectListener.NONE;
    }

    /** Returns the last event ID seen, or the empty string before any ID was read. */
    public String getLastEventId() {
        return lastEventId;
    }

    /** Returns the most recently received reconnection delay in milliseconds. */
    public long getRetryDelayMs() {
        return retryDelayMs;
    }

    /**
     * Returns the maximum size of an event: the number of characters of its lines, without line
     * terminators. Defaults to {@link #DEFAULT_MAX_EVENT_SIZE}.
     *
     * @return The maximum size of an event, in characters.
     */
    public int getMaxEventSize() {
        return maxEventSize;
    }

    /**
     * Sets the maximum size of an event: the number of characters of its lines, without line
     * terminators. When an event exceeds it, {@link #readEvent()} throws an {@link IOException} and
     * the reader is closed.
     *
     * @param maxEventSize The maximum size of an event, in characters.
     * @throws IllegalArgumentException If the size is not positive.
     */
    public void setMaxEventSize(int maxEventSize) {
        if (maxEventSize <= 0) {
            throw new IllegalArgumentException("The maximum event size must be positive");
        }
        this.maxEventSize = maxEventSize;
    }

    /**
     * Reads the next event, blocking as needed.
     *
     * @return The next event, or null at EOF for a one-shot stream or when a source stops.
     * @throws IOException If reading or reconnecting fails.
     */
    public ServerSentEvent readEvent() throws IOException {
        if (closed || sourceStopped) {
            return null;
        }
        while (!closed) {
            ServerSentEvent event;
            try {
                event = readCurrentEvent();
            } catch (IOException e) {
                if (policy == null || closed) {
                    throw e;
                }
                // The connection broke: as the policy says.
                if (!reconnectWithPolicy(e, true)) {
                    return null;
                }
                continue;
            }
            if (event != null) {
                attempts = 0;
                return event;
            }
            if (!currentEof || source == null || sourceStopped) {
                return null;
            }
            if (policy == null ? !reconnect() : !reconnectWithPolicy(null, true)) {
                return null;
            }
        }
        return null;
    }

    @Override
    public boolean hasNext() {
        if (next == null && !closed) {
            try {
                next = readEvent();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return next != null;
    }

    @Override
    public ServerSentEvent next() {
        if (!hasNext()) {
            throw new NoSuchElementException();
        }
        ServerSentEvent result = next;
        next = null;
        return result;
    }

    @Override
    public void close() throws IOException {
        closed = true;
        synchronized (reconnectLock) {
            reconnectLock.notifyAll();
        }
        reader.close();
    }

    private ServerSentEvent readCurrentEvent() throws IOException {
        PendingEvent pending = new PendingEvent();
        ServerSentEvent result = null;
        int size = 0;
        while (result == null && !closed) {
            String line = readLine(maxEventSize - size);
            if (line == null) {
                currentEof = true;
                return pending.build();
            }
            size = line.isEmpty() ? 0 : size + line.length();
            result = processLine(line, pending);
        }
        return result;
    }

    /**
     * Reads a line ended by CRLF, LF or CR, like {@link BufferedReader#readLine()}, but no longer
     * than the given number of characters. A line feed following a carriage return is skipped on
     * the next read, so that a CR doesn't block until the next character arrives. The optional byte
     * order mark at the start of the stream is skipped, and not counted in the limit.
     */
    private String readLine(int limit) throws IOException {
        StringBuilder line = new StringBuilder();
        while (true) {
            int c = reader.read();
            if (skipLineFeed) {
                skipLineFeed = false;
                if (c == '\n') {
                    continue;
                }
            }
            if (beginning) {
                beginning = false;
                if (c == '\uFEFF') {
                    continue;
                }
            }
            if (c < 0) {
                return line.isEmpty() ? null : line.toString();
            }
            if (c == '\n') {
                return line.toString();
            }
            if (c == '\r') {
                skipLineFeed = true;
                return line.toString();
            }
            if (line.length() >= limit) {
                IOException failure =
                        new IOException(
                                "The event exceeds the maximum size of "
                                        + maxEventSize
                                        + " characters");
                try {
                    close();
                } catch (IOException e) {
                    failure.addSuppressed(e);
                }
                throw failure;
            }
            line.append((char) c);
        }
    }

    private ServerSentEvent processLine(String line, PendingEvent pending) {
        if (line.isEmpty()) {
            ServerSentEvent event = pending.build();
            if (event == null) {
                pending.resetFields();
            }
            return event;
        }
        if (line.charAt(0) == ':') {
            pending.appendComment(stripLeadingSpace(line.substring(1)));
            return null;
        }

        int separator = line.indexOf(':');
        String field = separator < 0 ? line : line.substring(0, separator);
        String value = separator < 0 ? "" : stripLeadingSpace(line.substring(separator + 1));
        switch (field) {
            case "data" -> pending.appendData(value);
            case "event" -> pending.event = value;
            case "id" -> applyId(value, pending);
            case "retry" -> applyRetry(value, pending);
            default -> {
                // Unknown fields are ignored by the SSE protocol.
            }
        }
        return null;
    }

    private void applyId(String value, PendingEvent pending) {
        if (value.indexOf('\0') < 0) {
            pending.id = value;
            lastEventId = value;
        }
    }

    private void applyRetry(String value, PendingEvent pending) {
        if (!isDigits(value)) {
            return;
        }
        try {
            long retry = Long.parseLong(value);
            pending.retry = retry;
            retryDelayMs = retry;
            retryReceived = true;
        } catch (NumberFormatException _) {
            // An out-of-range retry value is ignored by the SSE parsing rules.
        }
    }

    private static String stripLeadingSpace(String value) {
        return value.startsWith(" ") ? value.substring(1) : value;
    }

    private boolean reconnect() throws IOException {
        if (!awaitDelay(retryDelayMs)) {
            return false;
        }
        InputStream inputStream;
        try {
            inputStream = source.open(lastEventId);
        } catch (IOException e) {
            sourceStopped = true;
            throw e;
        }
        if (inputStream == null) {
            sourceStopped = true;
            return false;
        }
        install(inputStream);
        return true;
    }

    /**
     * Opens the stream again as the policy says, after a drop or a failure.
     *
     * @param cause Why the stream ended, or null at its normal end.
     * @param connected Whether a stream was open, rather than failing to open at first.
     * @return True once open; false when the source or the policy stops, or the reader is closed.
     * @throws IOException The last failure, when the policy gives up after one.
     */
    private boolean reconnectWithPolicy(Throwable cause, boolean connected) throws IOException {
        if (connected) {
            listener.onDisconnect(cause);
        }
        Throwable last = cause;
        boolean first = true;
        while (!closed) {
            attempts++;
            if (!policy.shouldRetry(attempts, last)) {
                sourceStopped = true;
                listener.onGiveUp(last);
                if (last instanceof IOException failure) {
                    throw failure;
                }
                return false;
            }
            // The server's retry: applies after a stream it ended, the policy's delays after that.
            long delay =
                    first && cause == null && retryReceived
                            ? retryDelayMs
                            : policy.delay(attempts).toMillis();
            first = false;
            if (!awaitDelay(delay)) {
                return false;
            }
            InputStream inputStream;
            try {
                inputStream = source.open(lastEventId);
            } catch (IOException e) {
                last = e;
                continue;
            }
            if (inputStream == null) {
                // The source stops, such as on a 204: no attempt follows.
                sourceStopped = true;
                listener.onGiveUp(null);
                return false;
            }
            install(inputStream);
            listener.onConnect(attempts);
            return true;
        }
        return false;
    }

    /** Reads a newly opened stream from its start. */
    private void install(InputStream inputStream) throws IOException {
        reader.close();
        BufferedReader opened =
                new BufferedReader(new InputStreamReader(inputStream, StandardCharsets.UTF_8));
        reader = opened;
        beginning = true;
        skipLineFeed = false;
        currentEof = false;
        if (closed) {
            // Closed while the stream was opening: close() may have missed it.
            opened.close();
        }
    }

    private boolean awaitDelay(long delayMs) throws IOException {
        synchronized (reconnectLock) {
            long deadline = System.nanoTime() + delayMs * 1_000_000L;
            long remainingMs = delayMs;
            while (!closed && remainingMs > 0) {
                try {
                    reconnectLock.wait(remainingMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(
                            "Interrupted while waiting to reconnect to the event stream", e);
                }
                remainingMs = (deadline - System.nanoTime()) / 1_000_000L;
            }
            return !closed;
        }
    }

    private static boolean isDigits(String value) {
        if (value.isEmpty()) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            if (value.charAt(i) < '0' || value.charAt(i) > '9') {
                return false;
            }
        }
        return true;
    }

    /** Accumulates the fields of the event being parsed. */
    private static final class PendingEvent {

        private final StringBuilder data = new StringBuilder();

        private final StringBuilder comment = new StringBuilder();

        private String id;

        private String event;

        private Long retry;

        private boolean hasData;

        private boolean hasComment;

        private void appendData(String value) {
            if (hasData) {
                data.append('\n');
            }
            data.append(value);
            hasData = true;
        }

        private void appendComment(String value) {
            if (hasComment) {
                comment.append('\n');
            }
            comment.append(value);
            hasComment = true;
        }

        private void resetFields() {
            id = null;
            event = null;
            retry = null;
        }

        private ServerSentEvent build() {
            if (!hasData && !hasComment) {
                return null;
            }
            ServerSentEvent.Builder builder = ServerSentEvent.builder();
            if (id != null) {
                builder.id(id);
            }
            if (event != null) {
                builder.event(event);
            }
            if (retry != null) {
                builder.retry(retry);
            }
            if (hasData) {
                builder.data(data.toString());
            }
            if (hasComment) {
                builder.comment(comment.toString());
            }
            return builder.build();
        }
    }

    /** Opens a new stream using the latest event ID. */
    @FunctionalInterface
    public interface EventStreamSource {

        /**
         * Opens an event stream.
         *
         * @param lastEventId The last parsed event ID, or an empty string before any ID was read.
         * @return The next UTF-8 stream, or null to stop reconnecting.
         * @throws IOException If opening the stream fails.
         */
        InputStream open(String lastEventId) throws IOException;

        /**
         * A source opening the stream with a client: each request comes from the supplier, is given
         * a {@code Last-Event-ID} header once an event ID was read, and accepts {@code
         * text/event-stream} unless it accepts something else already. The response is checked: a
         * 204 (No Content) stops reconnecting, as the SSE specification says; another status than
         * 2xx, or another media type than {@code text/event-stream}, fails with an {@link
         * UnexpectedResponseException}; a connector failure with an {@link IOException}.
         *
         * @param client The client, such as a started {@link org.restlet.Client}.
         * @param requests Makes each request, such as a GET of the stream's URI.
         * @return The source.
         */
        static EventStreamSource of(Restlet client, Supplier<Request> requests) {
            Objects.requireNonNull(client, "client");
            Objects.requireNonNull(requests, "requests");
            return lastEventId -> {
                Request request = requests.get();
                if (!lastEventId.isEmpty()) {
                    request.getHeaders().set("Last-Event-ID", lastEventId);
                }
                if (request.getClientInfo().getAcceptedMediaTypes().isEmpty()) {
                    request.getClientInfo()
                            .getAcceptedMediaTypes()
                            .add(new Preference<>(MediaType.TEXT_EVENT_STREAM));
                }
                Response response = client.handle(request);
                Status status = response.getStatus();
                Representation entity = response.getEntity();
                if (status.isConnectorError()) {
                    release(entity);
                    throw new IOException(
                            "Unable to open the event stream: " + status, status.getThrowable());
                }
                if (status.equals(Status.SUCCESS_NO_CONTENT)) {
                    release(entity);
                    return null;
                }
                MediaType type = entity == null ? null : entity.getMediaType();
                if (!status.isSuccess()) {
                    release(entity);
                    throw new UnexpectedResponseException(
                            "The event stream was refused: " + status, status, type);
                }
                if (type == null || !MediaType.TEXT_EVENT_STREAM.equals(type, true)) {
                    release(entity);
                    throw new UnexpectedResponseException(
                            "The response is not an event stream: " + type, status, type);
                }
                return entity.getStream();
            };
        }

        private static void release(Representation entity) {
            if (entity != null) {
                entity.release();
            }
        }
    }
}
