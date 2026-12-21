/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.net.ssl.SSLException;
import org.restlet.Client;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.data.Status;
import org.restlet.ext.crypto.StandardWebhooks;
import org.restlet.ext.mcp.internal.McpCallbackAddresses;
import org.restlet.representation.ByteArrayRepresentation;
import org.restlet.representation.Representation;

/**
 * POSTs signed webhook messages of the MCP Events extension: one attempt, its callback address
 * checked first, no redirect followed, its answer reduced to a status or a failure category.
 *
 * <p>TODO(#1877): the address is checked after resolving it here, and the connector resolves it
 * again to connect; once the Netty client filters addresses at connect time, connect through that
 * filter instead, closing the rebinding window between the two.
 */
final class McpWebhookSender {
    /** The most of an answer read, to check a verification challenge. */
    private static final int MAX_ANSWER_BYTES = 64 * 1024;

    /** The answer to one POST. */
    record Answer(int status, String error, String body) {
        static Answer failed(String error) {
            return new Answer(-1, error, null);
        }

        boolean isSuccess() {
            return error == null && status >= 200 && status < 300;
        }
    }

    private final Client client;
    private final Set<String> allowedOrigins;
    private final Duration timeout;
    private final Clock clock;

    McpWebhookSender(Client client, Set<String> allowedOrigins, Duration timeout, Clock clock) {
        this.client = client;
        this.allowedOrigins = allowedOrigins;
        this.timeout = timeout;
        this.clock = clock;
    }

    /**
     * The origin of a URL, as {@link McpEvents#getAllowedCallbackOrigins()} lists them.
     *
     * @param uri The URL.
     * @return {@code scheme://host[:port]}, lower case.
     */
    static String origin(URI uri) {
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        return uri.getScheme().toLowerCase(Locale.ROOT)
                + "://"
                + host
                + (uri.getPort() < 0 ? "" : ":" + uri.getPort());
    }

    /** Whether a URL's origin is allowed whatever its scheme and address. */
    boolean isAllowed(URI uri) {
        return allowedOrigins.contains(origin(uri));
    }

    /**
     * Checks that a callback URL resolves to globally routable addresses only, unless its origin is
     * allowed.
     *
     * @return The failure category, or null when the URL may be called.
     */
    String checkAddress(URI uri) {
        if (isAllowed(uri)) {
            return null;
        }
        if (!"https".equalsIgnoreCase(uri.getScheme())) {
            return "connection_refused";
        }
        try {
            InetAddress[] addresses = InetAddress.getAllByName(uri.getHost());
            for (InetAddress address : addresses) {
                if (!McpCallbackAddresses.isGlobal(address)) {
                    return "connection_refused";
                }
            }
            return addresses.length == 0 ? "connection_refused" : null;
        } catch (UnknownHostException | SecurityException _) {
            return "connection_refused";
        }
    }

    /**
     * POSTs one signed message.
     *
     * @param url The callback URL.
     * @param webhookId The {@code webhook-id}.
     * @param body The raw body.
     * @param secrets The secrets signing it, current first.
     * @param subscriptionId The {@code X-MCP-Subscription-Id}.
     * @param readAnswer Whether to read the answer's body, for a verification.
     * @return The answer.
     */
    Answer post(
            URI url,
            String webhookId,
            byte[] body,
            List<String> secrets,
            String subscriptionId,
            boolean readAnswer) {
        String refused = checkAddress(url);
        if (refused != null) {
            return Answer.failed(refused);
        }
        long timestamp = clock.instant().getEpochSecond();
        Request request =
                new Request(
                        Method.POST,
                        url.toString(),
                        new ByteArrayRepresentation(body, MediaType.APPLICATION_JSON));
        request.getHeaders().set(StandardWebhooks.HEADER_ID, webhookId);
        request.getHeaders().set(StandardWebhooks.HEADER_TIMESTAMP, Long.toString(timestamp));
        // One v1 signature per secret: both the current and the previous one during a rotation.
        request.getHeaders()
                .set(
                        StandardWebhooks.HEADER_SIGNATURE,
                        new StandardWebhooks(secrets).sign(webhookId, timestamp, body));
        request.getHeaders().set(McpEvents.SUBSCRIPTION_ID_HEADER, subscriptionId);
        CompletableFuture<Answer> answer =
                CompletableFuture.supplyAsync(
                        () -> exchange(request, readAnswer),
                        task -> Thread.ofVirtual().name("restlet-mcp-webhook").start(task));
        try {
            return answer.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException _) {
            request.abort();
            answer.cancel(true);
            return Answer.failed("timeout");
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            request.abort();
            return Answer.failed("timeout");
        } catch (ExecutionException e) {
            return Answer.failed(category(e.getCause()));
        }
    }

    private Answer exchange(Request request, boolean readAnswer) {
        Response response = client.handle(request);
        try {
            Status status = response.getStatus();
            if (status.isConnectorError() || status.getCode() >= 1000) {
                return Answer.failed(category(status.getThrowable()));
            }
            String read = null;
            if (readAnswer && status.isSuccess() && response.getEntity() != null) {
                read = read(response.getEntity());
            }
            return new Answer(status.getCode(), null, read);
        } finally {
            if (response.getEntity() != null) {
                response.getEntity().release();
            }
        }
    }

    private static String read(Representation entity) {
        try (InputStream input = entity.getStream()) {
            if (input == null) {
                return null;
            }
            byte[] bytes = input.readNBytes(MAX_ANSWER_BYTES + 1);
            return bytes.length > MAX_ANSWER_BYTES
                    ? null
                    : new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
        } catch (IOException _) {
            return null;
        }
    }

    /** The category of a failure to exchange, never its detail. */
    static String category(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SSLException) {
                return "tls_error";
            }
            if (cause instanceof SocketTimeoutException || cause instanceof TimeoutException) {
                return "timeout";
            }
        }
        return "connection_refused";
    }

    /**
     * The outcome of a delivery answered with a status: delivered on 2xx, final on 410 and 413,
     * retried otherwise.
     */
    static McpWebhookOutcome outcome(Answer answer) {
        if (answer.error() != null) {
            return McpWebhookOutcome.failed(answer.error(), true);
        }
        int status = answer.status();
        if (status >= 200 && status < 300) {
            return McpWebhookOutcome.DELIVERED;
        }
        if (status == 410 || status == 413) {
            return McpWebhookOutcome.failed("http_4xx", false);
        }
        return McpWebhookOutcome.failed(status >= 500 ? "http_5xx" : "http_4xx", true);
    }
}
